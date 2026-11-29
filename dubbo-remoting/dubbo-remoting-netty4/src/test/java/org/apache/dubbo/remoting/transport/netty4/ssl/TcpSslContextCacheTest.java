/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.dubbo.remoting.transport.netty4.ssl;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.ssl.AuthPolicy;
import org.apache.dubbo.common.ssl.Cert;
import org.apache.dubbo.common.ssl.ProviderCert;
import org.apache.dubbo.common.utils.IOUtils;
import org.apache.dubbo.config.SslConfig;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import io.netty.handler.ssl.SslContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Checks TCP context reuse and rotation with PEM material.
 *
 * @date 2026/11/29
 */
class TcpSslContextCacheTest {

    @Test
    void proactivelyPublishesRotatedFileBackedContexts(@TempDir Path directory) throws IOException {
        Path identity = Files.write(directory.resolve("identity.pem"), pem("server.pem"));
        Path key = Files.write(directory.resolve("key.pem"), pem("server.key"));
        Path trust = Files.write(directory.resolve("trust.pem"), pem("ca.pem"));
        FrameworkModel framework = new FrameworkModel();
        try {
            ApplicationModel application = framework.newApplication();
            application
                    .modelEnvironment()
                    .setAppConfigMap(Collections.singletonMap("dubbo.ssl.refresh-interval-ms", "25"));
            SslConfig ssl = new SslConfig();
            ssl.setServerKeyCertChainPath(identity.toString());
            ssl.setServerPrivateKeyPath(key.toString());
            ssl.setServerTrustCertCollectionPath(trust.toString());
            ssl.setClientKeyCertChainPath(identity.toString());
            ssl.setClientPrivateKeyPath(key.toString());
            ssl.setClientTrustCertCollectionPath(trust.toString());
            application.getApplicationConfigManager().setSsl(ssl);

            URL url = URL.valueOf("tri://127.0.0.1:50051").setScopeModel(application.getDefaultModule());
            InetSocketAddress peer = new InetSocketAddress("127.0.0.1", 50052);
            SslContexts.prepareServerRefresh(url);
            Supplier<SslContext> client = SslContexts.clientSslContexts(url);
            Supplier<SslContext> server =
                    () -> SslContexts.buildServerSslContext(url, SslContexts.getServerCertificate(url, peer));
            SslContext firstClient = client.get();
            SslContext firstServer = server.get();

            Files.write(identity, new byte[] {1, 2, 3});
            await().pollInterval(25, TimeUnit.MILLISECONDS)
                    .during(150, TimeUnit.MILLISECONDS)
                    .atMost(3, TimeUnit.SECONDS)
                    .until(() -> firstClient == client.get() && firstServer == server.get());
            Files.write(key, pem("client.key"));
            Files.write(identity, pem("server.pem"));
            await().pollInterval(25, TimeUnit.MILLISECONDS)
                    .during(150, TimeUnit.MILLISECONDS)
                    .atMost(3, TimeUnit.SECONDS)
                    .until(() -> firstClient == client.get() && firstServer == server.get());
            Files.write(key, pem("server.key"));
            Files.write(identity, pem("wrong-host.pem"));
            await().atMost(5, TimeUnit.SECONDS).until(() -> firstClient != client.get() && firstServer != server.get());
            SslContext rotatedClient = client.get();
            SslContext rotatedServer = server.get();
            assertSame(rotatedClient, client.get());
            assertSame(rotatedServer, server.get());
        } finally {
            framework.destroy();
        }
    }

    @Test
    void serverContextChangesWhenCertificateOrClientAuthChanges() throws IOException {
        FrameworkModel framework = new FrameworkModel();
        try {
            URL url = URL.valueOf("tri://127.0.0.1:50051").setScopeModel(framework.newApplication());
            ProviderCert original = serverMaterial("server.pem", AuthPolicy.CLIENT_AUTH);
            SslContext first = SslContexts.buildServerSslContext(url, original);
            assertSame(
                    first,
                    SslContexts.buildServerSslContext(url, serverMaterial("server.pem", AuthPolicy.CLIENT_AUTH)));

            ProviderCert rotated = serverMaterial("wrong-host.pem", AuthPolicy.CLIENT_AUTH);
            SslContext second = SslContexts.buildServerSslContext(url, rotated);
            assertNotSame(first, second);
            assertSame(second, SslContexts.buildServerSslContext(url, rotated));

            ProviderCert optional = serverMaterial("wrong-host.pem", AuthPolicy.NONE);
            assertNotSame(second, SslContexts.buildServerSslContext(url, optional));
        } finally {
            framework.destroy();
        }
    }

    @Test
    void serverContextsAreApplicationScopedAndCustomProvidersKeepTheirOwnPolicy() throws IOException {
        FrameworkModel framework = new FrameworkModel();
        try {
            URL first = URL.valueOf("tri://127.0.0.1:50051").setScopeModel(framework.newApplication());
            URL second = URL.valueOf("tri://127.0.0.1:50052").setScopeModel(framework.newApplication());
            ProviderCert material = serverMaterial("server.pem", AuthPolicy.CLIENT_AUTH);
            assertNotSame(
                    SslContexts.buildServerSslContext(first, material),
                    SslContexts.buildServerSslContext(second, material));
            ProviderCert custom = new ProviderCert(
                    material.getKeyCertChain(),
                    material.getPrivateKey(),
                    material.getTrustCert(),
                    AuthPolicy.CLIENT_AUTH) {};
            assertNotSame(
                    SslContexts.buildServerSslContext(first, custom), SslContexts.buildServerSslContext(first, custom));
        } finally {
            framework.destroy();
        }
    }

    @Test
    void reusesClientContextWithExplicitTrustMaterial() throws IOException {
        TcpSslContextCache cache = new TcpSslContextCache();
        Cert client = new Cert(pem("client.pem"), pem("client.key"), pem("ca.pem"));
        SslContext context = cache.getClient(client);
        assertSame(context, cache.getClient(new Cert(pem("client.pem"), pem("client.key"), pem("ca.pem"))));
        cache.destroy();
        assertNotSame(context, cache.getClient(client));
    }

    private static ProviderCert serverMaterial(String certificate, AuthPolicy policy) throws IOException {
        return new ProviderCert(pem(certificate), pem("server.key"), pem("ca.pem"), policy);
    }

    private static byte[] pem(String name) throws IOException {
        try (InputStream input = TcpSslContextCacheTest.class.getResourceAsStream("/tls-hostname/" + name)) {
            assertNotNull(input);
            return IOUtils.toByteArray(input);
        }
    }
}

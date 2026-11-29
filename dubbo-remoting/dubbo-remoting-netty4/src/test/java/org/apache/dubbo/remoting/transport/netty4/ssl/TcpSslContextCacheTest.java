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
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.io.IOException;
import java.io.InputStream;

import io.netty.handler.ssl.SslContext;
import org.junit.jupiter.api.Test;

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

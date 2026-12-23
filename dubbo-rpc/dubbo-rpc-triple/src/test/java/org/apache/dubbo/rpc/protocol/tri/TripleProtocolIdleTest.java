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
package org.apache.dubbo.rpc.protocol.tri;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.extension.ExtensionLoader;
import org.apache.dubbo.common.utils.ClassUtils;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.rpc.Exporter;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.ProxyFactory;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ConsumerModel;
import org.apache.dubbo.rpc.model.ModuleServiceRepository;
import org.apache.dubbo.rpc.model.ProviderModel;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.apache.dubbo.rpc.model.ServiceMetadata;
import org.apache.dubbo.rpc.protocol.tri.support.IGreeter;
import org.apache.dubbo.rpc.protocol.tri.support.IGreeterImpl;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Calls that take longer than the idle timeout of the server, on a connection that carries no other traffic.
 */
class TripleProtocolIdleTest {

    // the server checks connections that have been idle for close.timeout, 3 heartbeats: 600 ms
    private static final int HEARTBEAT = 200;

    private static final long CALL_MS = 1500;

    private static class SlowGreeter extends IGreeterImpl {
        @Override
        public String echo(String request) {
            try {
                Thread.sleep(CALL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return request;
        }
    }

    private int port;

    private Protocol protocol;

    private ProxyFactory proxy;

    private ModuleServiceRepository serviceRepository;

    private ServiceDescriptor serviceDescriptor;

    private Exporter<IGreeter> export;

    @BeforeEach
    void setUp() {
        SlowGreeter serviceImpl = new SlowGreeter();
        port = NetUtils.getAvailablePort();
        ApplicationModel applicationModel = ApplicationModel.defaultModel();

        URL providerUrl =
                URL.valueOf("tri://127.0.0.1:" + port + "/" + IGreeter.class.getName() + "?heartbeat=" + HEARTBEAT);
        serviceRepository = applicationModel.getDefaultModule().getServiceRepository();
        serviceDescriptor = serviceRepository.registerService(IGreeter.class);
        ProviderModel providerModel = new ProviderModel(
                providerUrl.getServiceKey(),
                serviceImpl,
                serviceDescriptor,
                new ServiceMetadata(),
                ClassUtils.getClassLoader(IGreeter.class));
        serviceRepository.registerProvider(providerModel);
        providerUrl = providerUrl.setServiceModel(providerModel);

        protocol = ExtensionLoader.getExtensionLoader(Protocol.class).getExtension("tri");
        proxy = applicationModel.getExtensionLoader(ProxyFactory.class).getAdaptiveExtension();
        export = protocol.export(proxy.getInvoker(serviceImpl, IGreeter.class, providerUrl));
    }

    @AfterEach
    void tearDown() {
        export.unexport();
        protocol.destroy();
        serviceRepository.destroy();
    }

    @Test
    void testSlowHttp2CallsCompleteOnIdleConnection() throws Exception {
        URL consumerUrl = URL.valueOf("tri://127.0.0.1:" + port + "/" + IGreeter.class.getName() + "?timeout=10000");
        ConsumerModel consumerModel =
                new ConsumerModel(consumerUrl.getServiceKey(), null, serviceDescriptor, null, null, null);
        consumerUrl = consumerUrl.setServiceModel(consumerModel);
        IGreeter greeter = proxy.getProxy(protocol.refer(IGreeter.class, consumerUrl));

        // two slow calls at the same time on the consumer's connection
        CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> greeter.echo("first"));
        CompletableFuture<String> second = CompletableFuture.supplyAsync(() -> greeter.echo("second"));
        assertEquals("first", first.get(10, TimeUnit.SECONDS));
        assertEquals("second", second.get(10, TimeUnit.SECONDS));
    }

    @Test
    void testSlowHttp1CallCompletesOnIdleConnection() throws Exception {
        assertEquals("\"hello\"", post(port, "/" + IGreeter.class.getName() + "/echo", "\"hello\""));
    }

    private static String post(int port, String path, String json) throws Exception {
        HttpURLConnection connection =
                (HttpURLConnection) new java.net.URL("http://127.0.0.1:" + port + path).openConnection();
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Accept", "application/json");
        connection.setDoOutput(true);
        connection.setReadTimeout(10_000);
        try (OutputStream out = connection.getOutputStream()) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        }
        assertEquals(200, connection.getResponseCode());
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[256];
            int n;
            while ((n = in.read(buffer)) != -1) {
                body.write(buffer, 0, n);
            }
            return new String(body.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            connection.disconnect();
        }
    }
}

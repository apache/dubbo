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
package org.apache.dubbo.mcp.transport;

import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;
import org.apache.dubbo.mcp.core.McpStreamableService;
import org.apache.dubbo.mcp.core.McpStreamableServiceImpl;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.io.IOException;
import java.net.Proxy;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpServer;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.apache.dubbo.mcp.transport.DubboMcpStreamableTransportProvider.SESSION_ID_HEADER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DubboMcpAcknowledgementTest {
    private final FrameworkModel framework = new FrameworkModel();
    private final DubboMcpStreamableTransportProvider transport =
            new DubboMcpStreamableTransportProvider(new ObjectMapper());
    private final McpAsyncServer server = McpServer.async(transport).build();
    private final OkHttpClient client = new OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .protocols(List.of(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(false)
            .callTimeout(10, TimeUnit.SECONDS)
            .build();
    private final int port = NetUtils.getAvailablePort();

    @BeforeAll
    void startServer() {
        DubboBootstrap bootstrap = DubboBootstrap.newInstance(framework);
        ApplicationModel application = bootstrap.getApplicationModel();
        ServiceConfig<McpStreamableService> service = new ServiceConfig<>(application.getDefaultModule());
        service.setInterface(McpStreamableService.class);
        service.setRef(new McpStreamableServiceImpl() {
            @Override
            public DubboMcpStreamableTransportProvider getTransportProvider() {
                return transport;
            }
        });
        ProtocolConfig protocol = new ProtocolConfig(application, "tri", port);
        protocol.setHost("127.0.0.1");
        bootstrap
                .application(new ApplicationConfig(application, "mcp-ack-test"))
                .registry(new RegistryConfig(application, "N/A"))
                .protocol(protocol)
                .service(service)
                .start();
    }

    @AfterAll
    void stopServer() {
        client.connectionPool().evictAll();
        client.dispatcher().executorService().shutdown();
        try {
            server.close();
        } finally {
            framework.destroy();
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Protocol.class,
            names = {"HTTP_1_1", "H2_PRIOR_KNOWLEDGE"})
    void initializedNotificationReturnsEmptyAcceptedResponse(Protocol protocol) throws IOException {
        // Use HTTP/1.1 to create the session so only the acknowledgement varies by protocol.
        Request initialize =
                post("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26",
                "capabilities":{},"clientInfo":{"name":"test","version":"1"}}}
                """)
                        .build();
        String sessionId;
        try (Response response = client.newCall(initialize).execute()) {
            assertEquals(200, response.code());
            sessionId = response.header(SESSION_ID_HEADER);
            assertNotNull(sessionId);
        }

        Request notification =
                post("""
                {"jsonrpc":"2.0","method":"notifications/initialized","params":{}}
                """)
                        .header(SESSION_ID_HEADER, sessionId)
                        .build();
        OkHttpClient sender = client.newBuilder().protocols(List.of(protocol)).build();
        try (Response response = sender.newCall(notification).execute()) {
            assertEquals(protocol, response.protocol());
            assertEquals(202, response.code());
            assertNull(response.header("Content-Type"));
            assertEquals(0, response.body().bytes().length);
        }
    }

    private Request.Builder post(String json) {
        return new Request.Builder()
                .url("http://127.0.0.1:" + port + "/mcp/streamable/message")
                .header("Accept", "application/json, text/event-stream")
                .post(RequestBody.create(json, MediaType.get("application/json")));
    }
}

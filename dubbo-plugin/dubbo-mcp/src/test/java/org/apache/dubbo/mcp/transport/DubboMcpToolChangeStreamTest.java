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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import reactor.core.publisher.Mono;

import static org.apache.dubbo.mcp.transport.DubboMcpStreamableTransportProvider.SESSION_ID_HEADER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that Triple keeps the MCP GET stream open across tool changes and separate POST requests.
 *
 * @date 2026-12-22
 */
class DubboMcpToolChangeStreamTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final ObjectMapper mapper = new ObjectMapper();
    private final FrameworkModel framework = new FrameworkModel();
    private final DubboMcpStreamableTransportProvider transport = new DubboMcpStreamableTransportProvider(mapper);
    private final McpAsyncServer server = McpServer.async(transport)
            .capabilities(new McpSchema.ServerCapabilities(
                    null, null, null, null, null, new McpSchema.ServerCapabilities.ToolCapabilities(true)))
            .build();
    private final OkHttpClient client = new OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .protocols(List.of(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(false)
            .readTimeout(10, TimeUnit.SECONDS)
            .build();
    private final int port = NetUtils.getAvailablePort();

    @BeforeEach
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
                .application(new ApplicationConfig(application, "mcp-listener-test"))
                .registry(new RegistryConfig(application, "N/A"))
                .protocol(protocol)
                .service(service)
                .start();
        add("lookup");
    }

    @AfterEach
    void stopServer() {
        client.connectionPool().evictAll();
        client.dispatcher().executorService().shutdown();
        try {
            server.close();
        } finally {
            framework.destroy();
        }
    }

    @Test
    void rejectsUnknownAndMissingSessions() throws IOException {
        try (Response response =
                client.newCall(session("unknown").get().build()).execute()) {
            assertEquals(404, response.code());
        }
        try (Response response = client.newCall(
                        endpoint().header("Accept", "text/event-stream").get().build())
                .execute()) {
            assertEquals(400, response.code());
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Protocol.class,
            names = {"HTTP_1_1", "H2_PRIOR_KNOWLEDGE"})
    void changesReachEachListenerAndDeleteEndsOnlyItsOwnStream(Protocol protocol) throws Exception {
        OkHttpClient http = client.newBuilder().protocols(List.of(protocol)).build();
        String first = initialize(http, protocol);
        String second = initialize(http, protocol);
        assertEquals(List.of("lookup"), names(http, first));
        try (Response a = listen(http, first, protocol);
                Response b = listen(http, second, protocol)) {
            int cycles = Integer.getInteger("mcp.notify.cycles", 1);
            for (int i = 0; i < cycles; i++) {
                add("refund");
                changed(a);
                changed(b);
                assertEquals(List.of("lookup", "refund"), names(http, first));
                assertEquals(List.of("lookup", "refund"), names(http, second));
                remove("refund");
                changed(a);
                changed(b);
                assertEquals(List.of("lookup"), names(http, first));
                assertEquals(List.of("lookup"), names(http, second));
            }
            delete(http, first);
            assertTrue(a.body().source().exhausted(), "unexpected extra notification");
            add("export");
            changed(b);
            assertEquals(List.of("export", "lookup"), names(http, second));
            remove("export");
            changed(b);
            assertEquals(List.of("lookup"), names(http, second));
            delete(http, second);
            assertTrue(b.body().source().exhausted(), "unexpected extra notification");
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Protocol.class,
            names = {"HTTP_1_1", "H2_PRIOR_KNOWLEDGE"})
    void aFreshGetOnTheSameSessionResumesLiveChanges(Protocol protocol) throws Exception {
        OkHttpClient http = client.newBuilder().protocols(List.of(protocol)).build();
        String id = initialize(http, protocol);
        try (Response old = listen(http, id, protocol)) {
            add("pending");
            changed(old);
            assertEquals(List.of("lookup", "pending"), names(http, id));
        }
        try (Response current = listen(http, id, protocol)) {
            remove("pending");
            changed(current);
            assertEquals(List.of("lookup"), names(http, id));
            delete(http, id);
            assertTrue(current.body().source().exhausted());
        }
    }

    private void add(String name) {
        McpSchema.Tool tool = McpSchema.Tool.builder()
                .name(name)
                .description(name)
                .inputSchema("{\"type\":\"object\"}")
                .build();
        server.addTool(McpServerFeatures.AsyncToolSpecification.builder()
                        .tool(tool)
                        .callHandler((exchange, request) -> Mono.just(new McpSchema.CallToolResult("ok", false)))
                        .build())
                .block(TIMEOUT);
    }

    private void remove(String name) {
        server.removeTool(name).block(TIMEOUT);
    }

    private String initialize(OkHttpClient http, Protocol protocol) throws IOException {
        Request init =
                post("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26",
                "capabilities":{},"clientInfo":{"name":"catalog","version":"1"}}}
                """)
                        .build();
        String id;
        try (Response response = http.newCall(init).execute()) {
            assertEquals(protocol, response.protocol());
            assertEquals(200, response.code());
            id = response.header(SESSION_ID_HEADER);
            assertNotNull(id);
            assertTrue(message(response)
                    .at("/result/capabilities/tools/listChanged")
                    .asBoolean());
        }
        Request ready =
                post("""
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                """)
                        .header(SESSION_ID_HEADER, id)
                        .build();
        try (Response response = http.newCall(ready).execute()) {
            // The separate acknowledgement fix (#16748) changes the existing 200 to an empty 202.
            assertTrue(response.code() == 200 || response.code() == 202);
        }
        return id;
    }

    private Response listen(OkHttpClient http, String id, Protocol protocol) throws IOException {
        Request request = session(id).get().build();
        Response response = http.newCall(request).execute();
        try {
            assertEquals(protocol, response.protocol());
            assertEquals(200, response.code());
            assertTrue(response.header("Content-Type", "").startsWith("text/event-stream"));
            assertEquals("no-cache", response.header("Cache-Control"));
            // A comment flushes headers without dispatching a synthetic JSON-RPC message.
            assertTrue(response.body().source().readUtf8LineStrict().startsWith(":"));
            assertEquals("", response.body().source().readUtf8LineStrict());
            return response;
        } catch (IOException | RuntimeException | AssertionError e) {
            response.close();
            throw e;
        }
    }

    private void changed(Response stream) throws IOException {
        JsonNode event = message(stream);
        assertEquals("2.0", event.path("jsonrpc").asText());
        assertEquals("notifications/tools/list_changed", event.path("method").asText());
        assertFalse(event.has("id"));
    }

    private List<String> names(OkHttpClient http, String id) throws IOException {
        Request list =
                post("""
                {"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}
                """)
                        .header(SESSION_ID_HEADER, id)
                        .build();
        try (Response response = http.newCall(list).execute()) {
            assertEquals(200, response.code());
            JsonNode result = message(response);
            assertEquals(2, result.path("id").asInt());
            List<String> names = new ArrayList<>();
            result.at("/result/tools").forEach(t -> names.add(t.path("name").asText()));
            return names.stream().sorted().toList();
        }
    }

    private JsonNode message(Response response) throws IOException {
        var source = response.body().source();
        if (source.request(1) && source.getBuffer().getByte(0) == '{') {
            return mapper.readTree(response.body().string());
        }
        StringBuilder data = new StringBuilder();
        String event = "message";
        while (true) {
            String line = source.readUtf8LineStrict();
            if (line.isEmpty() && data.length() > 0) {
                assertEquals("message", event);
                return mapper.readTree(data.toString());
            }
            if (line.startsWith("event:")) {
                event = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
                data.append(line.substring(5)).append('\n');
            }
        }
    }

    private void delete(OkHttpClient http, String id) throws IOException {
        try (Response response = http.newCall(session(id).delete().build()).execute()) {
            assertEquals(200, response.code());
        }
    }

    private Request.Builder endpoint() {
        return new Request.Builder().url("http://127.0.0.1:" + port + "/mcp/streamable/message");
    }

    private Request.Builder session(String id) {
        return endpoint().header("Accept", "text/event-stream").header(SESSION_ID_HEADER, id);
    }

    private Request.Builder post(String json) {
        return endpoint()
                .header("Accept", "application/json, text/event-stream")
                .post(RequestBody.create(json, MediaType.get("application/json")));
    }
}

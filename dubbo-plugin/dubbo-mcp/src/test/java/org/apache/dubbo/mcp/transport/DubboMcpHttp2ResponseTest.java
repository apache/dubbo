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

import org.apache.dubbo.common.stream.StreamObserver;
import org.apache.dubbo.remoting.http12.HttpRequest;
import org.apache.dubbo.remoting.http12.HttpResponse;
import org.apache.dubbo.remoting.http12.message.DefaultHttpResponse;
import org.apache.dubbo.remoting.http12.message.ServerSentEvent;
import org.apache.dubbo.rpc.CancellationContext;
import org.apache.dubbo.rpc.RpcContext;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DubboMcpHttp2ResponseTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final DubboMcpStreamableTransportProvider transport = new DubboMcpStreamableTransportProvider(mapper);
    private final AtomicInteger calls = new AtomicInteger();
    private McpAsyncServer server;

    @Mock
    private StreamObserver<ServerSentEvent<byte[]>> observer;

    @Captor
    private ArgumentCaptor<ServerSentEvent<byte[]>> event;

    @BeforeEach
    void startServer() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
                .name("count")
                .description("Count calls")
                .inputSchema("{\"type\":\"object\"}")
                .build();
        server = McpServer.async(transport)
                .toolCall(
                        tool,
                        (exchange, request) ->
                                Mono.just(new McpSchema.CallToolResult("call-" + calls.incrementAndGet(), false)))
                .build();
    }

    @AfterEach
    void stopServer() {
        server.close();
    }

    @Test
    void liveGetReceivesServerNotificationsWithoutAPendingPost() throws Exception {
        String id = initialize().header(DubboMcpStreamableTransportProvider.SESSION_ID_HEADER);
        CancellationContext get = listen(id, observer);
        assertListChanged();
        server.closeGracefully().block(Duration.ofSeconds(5));
        verify(observer).onCompleted();
        get.cancel(null);
        verify(observer).onCompleted();
    }

    @Test
    void cancellingAnOlderGetDoesNotDetachItsReplacement(@Mock StreamObserver<ServerSentEvent<byte[]>> previous)
            throws Exception {
        String id = initialize().header(DubboMcpStreamableTransportProvider.SESSION_ID_HEADER);
        CancellationContext old = listen(id, previous);
        CancellationContext current = listen(id, observer);

        old.cancel(null);
        verify(previous).onCompleted();
        assertListChanged();

        current.cancel(null);
        verify(observer).onCompleted();
        server.closeGracefully().block(Duration.ofSeconds(5));
        verify(observer).onCompleted();
    }

    private CancellationContext listen(String id, StreamObserver<ServerSentEvent<byte[]>> listener) {
        CancellationContext cancellation = new CancellationContext();
        RpcContext.restoreCancellationContext(cancellation);
        HttpRequest get = mock(HttpRequest.class);
        when(get.method()).thenReturn("GET");
        when(get.accept()).thenReturn("text/event-stream");
        when(get.header(DubboMcpStreamableTransportProvider.SESSION_ID_HEADER)).thenReturn(id);
        RpcContext.getServiceContext().setRequest(get);
        RpcContext.getServiceContext().setResponse(new DefaultHttpResponse());
        try {
            transport.handleRequest(listener);
            return cancellation;
        } finally {
            RpcContext.removeServiceContext();
            RpcContext.removeCancellationContext();
        }
    }

    private void assertListChanged() throws Exception {
        server.notifyToolsListChanged().block(Duration.ofSeconds(5));
        verify(observer, atLeastOnce()).onNext(event.capture());
        var messages =
                event.getAllValues().stream().filter(e -> e.getData() != null).toList();
        assertEquals(1, messages.size());
        JsonNode notification = mapper.readTree(messages.get(0).getData());
        assertEquals(
                "notifications/tools/list_changed", notification.path("method").asText());
        assertFalse(notification.has("id"));
    }

    @Test
    void initializationReturnsHttp2CompatibleSessionHeaders() {
        HttpResponse response = initialize();
        assertEquals(200, response.status());
        assertEquals("application/json", response.header("content-type"));
        assertNotNull(response.header(DubboMcpStreamableTransportProvider.SESSION_ID_HEADER));
        assertHttp2Headers(response);
    }

    @Test
    void listToolsPreservesStreamHeaders() throws Exception {
        HttpResponse response = request("tools/list", "{}");
        assertEquals("count", result().at("/tools/0/name").asText());
        assertStreamHeaders(response);
    }

    @Test
    void completedToolCallReturnsItsResultWithHttp2CompatibleHeaders() throws Exception {
        HttpResponse response = request("tools/call", "{\"name\":\"count\",\"arguments\":{}}");
        assertEquals(1, calls.get());
        JsonNode result = result();
        assertEquals("call-1", result.at("/content/0/text").asText());
        assertFalse(result.path("isError").asBoolean());
        assertStreamHeaders(response);
    }

    private static void assertStreamHeaders(HttpResponse response) {
        assertEquals("text/event-stream", response.header("content-type"));
        assertEquals("no-cache", response.header("cache-control"));
        assertEquals("*", response.header("access-control-allow-origin"));
        assertHttp2Headers(response);
    }

    private static void assertHttp2Headers(HttpResponse response) {
        for (String name : response.headerNames()) {
            assertEquals(name.toLowerCase(Locale.ROOT), name);
            assertFalse("connection".equalsIgnoreCase(name), "HTTP/2 forbids the Connection header");
        }
    }

    private JsonNode result() throws Exception {
        verify(observer).onNext(event.capture());
        return mapper.readTree(event.getValue().getData()).get("result");
    }

    private HttpResponse initialize() {
        return post(
                """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26",
                "capabilities":{},"clientInfo":{"name":"test","version":"1"}}}
                """,
                null);
    }

    private HttpResponse request(String method, String params) {
        String sessionId = initialize().header(DubboMcpStreamableTransportProvider.SESSION_ID_HEADER);
        return post(
                """
                {"jsonrpc":"2.0","id":2,"method":"%s","params":%s}
                """
                        .formatted(method, params),
                sessionId);
    }

    private HttpResponse post(String body, String sessionId) {
        HttpRequest request = mock(HttpRequest.class);
        when(request.method()).thenReturn("POST");
        when(request.accept()).thenReturn("application/json, text/event-stream");
        when(request.inputStream()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        if (sessionId != null) {
            when(request.header(DubboMcpStreamableTransportProvider.SESSION_ID_HEADER))
                    .thenReturn(sessionId);
        }
        HttpResponse response = new DefaultHttpResponse();
        RpcContext.getServiceContext().setRequest(request);
        RpcContext.getServiceContext().setResponse(response);
        try {
            transport.handleRequest(sessionId == null ? null : observer);
            return response;
        } finally {
            RpcContext.removeServiceContext();
        }
    }
}

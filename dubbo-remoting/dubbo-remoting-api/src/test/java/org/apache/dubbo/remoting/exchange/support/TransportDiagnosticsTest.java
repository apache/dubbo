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
package org.apache.dubbo.remoting.exchange.support;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.diagnostics.DiagnosticSpan;
import org.apache.dubbo.common.serialize.ObjectOutput;
import org.apache.dubbo.common.threadpool.ThreadlessExecutor;
import org.apache.dubbo.remoting.Channel;
import org.apache.dubbo.remoting.TimeoutException;
import org.apache.dubbo.remoting.buffer.ChannelBuffers;
import org.apache.dubbo.remoting.exchange.Request;
import org.apache.dubbo.remoting.exchange.Response;
import org.apache.dubbo.remoting.exchange.codec.ExchangeCodec;
import org.apache.dubbo.remoting.handler.MockedChannel;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransportDiagnosticsTest {
    @AfterEach
    void cleanup() {
        DefaultFuture.destroy();
    }

    @Test
    void timeoutSeparatesSendFromClientObservedResponseWaitAndCorrelatesLateResponse() {
        Channel channel = new MockedChannel();
        Request request = new Request();
        Observer observer = new Observer();
        request.setDiagnosticSpan(observer);
        DefaultFuture future = DefaultFuture.newFuture(channel, request, 60000, null);
        DefaultFuture.sent(channel, request);
        Response timeout = new Response(request.getId());
        timeout.setStatus(Response.SERVER_TIMEOUT);
        DefaultFuture.received(channel, timeout, true);
        assertTrue(future.isCompletedExceptionally());
        Map<?, ?> evidence = observer.event("transport.timeout");
        assertEquals("RESPONSE_WAIT_TIMEOUT", evidence.get("reason"));
        assertEquals(false, evidence.get("serverExecutionObserved"));
        assertNotNull(evidence.get("responseWaitMillis"));
        assertEquals(observer, DefaultFuture.findDiagnosticSpan(request.getId()));
        Response late = new Response(request.getId());
        late.setStatus(Response.OK);
        DefaultFuture.received(channel, late);
        assertEquals("LATE_RESPONSE", observer.event("transport.lateResponse").get("reason"));
        assertNotNull(observer.event("transport.lateResponse").get("afterTimeoutMillis"));
        assertEquals(null, DefaultFuture.findDiagnosticSpan(request.getId()));
    }

    @Test
    void timeoutCorrelatesLateResponseWhenThreadlessExecutorShutsDownDuringSubmission() {
        Channel channel = new MockedChannel();
        Request request = new Request();
        Observer observer = new Observer();
        request.setDiagnosticSpan(observer);
        ThreadlessExecutor executor = new ThreadlessExecutor() {
            @Override
            public void execute(Runnable task) {
                DefaultFuture.sent(channel, request);
                shutdown();
                super.execute(task);
            }
        };
        DefaultFuture future = DefaultFuture.newFuture(channel, request, 10, executor);

        ExecutionException failure = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
        assertTrue(assertInstanceOf(TimeoutException.class, failure.getCause()).isServerSide());
        assertNull(DefaultFuture.getFuture(request.getId()));
        await().atMost(5, TimeUnit.SECONDS).until(() -> !DefaultFuture.hasFuture(channel));
        assertEquals(observer, DefaultFuture.findDiagnosticSpan(request.getId()));
        assertEquals(
                "RESPONSE_WAIT_TIMEOUT", observer.event("transport.timeout").get("reason"));

        Response late = new Response(request.getId());
        late.setStatus(Response.OK);
        DefaultFuture.received(channel, late);
        Map<String, Object> evidence = observer.event("transport.lateResponse");
        assertEquals(request.getId(), evidence.get("requestId"));
        assertEquals("LATE_RESPONSE", evidence.get("reason"));
        assertNotNull(evidence.get("afterTimeoutMillis"));
        assertNull(DefaultFuture.findDiagnosticSpan(request.getId()));
    }

    @Test
    void cancellationClearsTheFutureAndCanRaceWithACompletedResponseWithoutThrowing() {
        Channel channel = new MockedChannel();
        Request request = new Request();
        Observer observer = new Observer();
        request.setDiagnosticSpan(observer);
        DefaultFuture future = DefaultFuture.newFuture(channel, request, 60000, null);
        assertTrue(future.cancel(true));
        assertEquals(null, DefaultFuture.getFuture(request.getId()));
        assertFalse(future.cancel(true));
        assertEquals("CANCELLED", observer.event("transport.cancel").get("reason"));
        assertFalse(observer.events.stream().anyMatch(event -> "REMOTE_ERROR".equals(event.get("reason"))));
        Response late = new Response(request.getId());
        late.setStatus(Response.OK);
        DefaultFuture.received(channel, late);
        assertTrue(future.isCompletedExceptionally());
    }

    @Test
    void failingObserverDoesNotChangeTransportCompletion() throws Exception {
        Channel channel = new MockedChannel();
        Request request = new Request();
        request.setDiagnosticSpan(new Observer() {
            @Override
            public void stage(String stage, String outcome, String reason, Map<String, ?> details) {
                throw new IllegalStateException("observer failed");
            }
        });
        DefaultFuture future = DefaultFuture.newFuture(channel, request, 60000, null);
        Response response = new Response(request.getId());
        response.setStatus(Response.OK);
        response.setResult("ok");
        DefaultFuture.received(channel, response);
        assertEquals("ok", future.get(1, TimeUnit.SECONDS));
    }

    @Test
    void encodingFailureIsMarkedAsClientEncodeAndKeepsTheOriginalIOException() {
        Observer observer = new Observer();
        Request request = new Request();
        request.setDiagnosticSpan(observer);
        request.setData("not retained by observer");
        ExchangeCodec codec = new ExchangeCodec() {
            @Override
            protected void encodeRequestData(Channel channel, ObjectOutput output, Object data, String version)
                    throws IOException {
                throw new IOException("broken serializer");
            }
        };
        IOException failure = assertThrows(
                IOException.class,
                () -> codec.encode(
                        new MockedChannel() {
                            @Override
                            public URL getUrl() {
                                return URL.valueOf("dubbo://localhost:20880?serialization=fastjson2");
                            }
                        },
                        ChannelBuffers.dynamicBuffer(),
                        request));
        assertEquals("broken serializer", failure.getMessage());
        assertEquals("SERIALIZATION", observer.event("codec.client.encode").get("reason"));
    }

    private static class Observer implements DiagnosticSpan {
        private final List<Map<String, Object>> events = new ArrayList<>();

        @Override
        public String getId() {
            return "attempt-test";
        }

        @Override
        public void stage(String stage, String outcome, String reason, Map<String, ?> fields) {
            Map<String, Object> event = new LinkedHashMap<>(fields);
            event.put("stage", stage);
            event.put("outcome", outcome);
            event.put("reason", reason);
            events.add(event);
        }

        private Map<String, Object> event(String stage) {
            return events.stream()
                    .filter(event -> event.get("stage").equals(stage))
                    .findFirst()
                    .orElseThrow(AssertionError::new);
        }
    }
}

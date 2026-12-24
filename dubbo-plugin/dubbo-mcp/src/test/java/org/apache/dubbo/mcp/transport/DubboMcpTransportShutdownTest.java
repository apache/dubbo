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

import org.apache.dubbo.cache.support.expiring.ExpiringMap;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpServerSession;
import io.modelcontextprotocol.spec.McpServerTransportProviderBase;
import io.modelcontextprotocol.spec.McpSession;
import io.modelcontextprotocol.spec.McpStreamableServerSession;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Checks the lifetime of each transport's session expiry thread during shutdown.
 *
 * @date 2026-12-22
 */
class DubboMcpTransportShutdownTest {
    private static final Duration LIMIT = Duration.ofSeconds(5);

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void repeatedShutdownStopsOnlyTheOwnedThread(boolean streamable) throws Exception {
        try (Fixture other = new Fixture(streamable)) {
            for (int i = 0; i < Integer.getInteger("mcp.shutdown.cycles", 2); i++) {
                try (Fixture target = new Fixture(streamable)) {
                    target.provider.close();
                    target.assertStopped();
                    target.provider.closeGracefully().block(LIMIT);
                    assertTrue(other.worker.isAlive());
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closesSessionsAtSubscriptionAndReleasesThem(boolean streamable) throws Exception {
        try (Fixture target = new Fixture(streamable)) {
            Mono<Void> shutdown = target.provider.closeGracefully();
            McpSession session = target.add("first", Mono.empty());
            assertTrue(target.sessions.getExpireThread().isRunning());
            shutdown.block(LIMIT);
            verify(session).closeGracefully();
            target.provider.closeGracefully().block(LIMIT);
            verify(session).closeGracefully();
            target.assertStopped();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void oneFailureDoesNotSkipOtherSessionsOrHideTheCause(boolean streamable) throws Exception {
        try (Fixture target = new Fixture(streamable)) {
            IllegalStateException failure = new IllegalStateException("close failed");
            target.add("a", Mono.error(failure));
            McpSession sibling = target.add("b", Mono.empty());
            assertSame(failure, assertThrows(IllegalStateException.class, () -> target.provider
                    .closeGracefully()
                    .block(LIMIT)));
            verify(sibling).closeGracefully();
            target.assertStopped();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellationReleasesTheWorker(boolean streamable) throws Exception {
        try (Fixture target = new Fixture(streamable)) {
            AtomicBoolean cancelled = new AtomicBoolean();
            target.add("pending", Mono.<Void>never().doOnCancel(() -> cancelled.set(true)));
            Disposable shutdown = target.provider.closeGracefully().subscribe();
            shutdown.dispose();
            assertTrue(cancelled.get());
            target.assertStopped();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final McpServerTransportProviderBase provider;
        final ExpiringMap<String, McpSession> sessions;
        final Thread worker;
        final boolean streamable;

        @SuppressWarnings("unchecked")
        Fixture(boolean streamable) throws Exception {
            this.streamable = streamable;
            provider = streamable
                    ? new DubboMcpStreamableTransportProvider(new ObjectMapper())
                    : new DubboMcpSseTransportProvider(new ObjectMapper());
            // Track this provider's worker, independent of concurrent tests in the same JVM.
            Field cache = provider.getClass().getDeclaredField("sessions");
            cache.setAccessible(true);
            sessions = (ExpiringMap<String, McpSession>) cache.get(provider);
            var expirer = sessions.getExpireThread();
            Field thread = expirer.getClass().getDeclaredField("expirerThread");
            thread.setAccessible(true);
            worker = (Thread) thread.get(expirer);
            assertTrue(worker.isAlive());
        }

        McpSession add(String id, Mono<Void> result) {
            McpSession session = streamable ? mock(McpStreamableServerSession.class) : mock(McpServerSession.class);
            when(session.closeGracefully()).thenReturn(result);
            sessions.put(id, session);
            return session;
        }

        void assertStopped() throws InterruptedException {
            worker.join(LIMIT.toMillis());
            assertFalse(worker.isAlive(), "Session expiry thread is still running");
            assertFalse(sessions.getExpireThread().isRunning());
            assertTrue(sessions.isEmpty());
        }

        @Override
        public void close() throws InterruptedException {
            sessions.clear();
            worker.join(LIMIT.toMillis());
        }
    }
}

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
package org.apache.dubbo.remoting.transport.netty4;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.remoting.api.pu.AbstractPortUnificationServer;
import org.apache.dubbo.remoting.api.pu.DefaultPuHandler;
import org.apache.dubbo.remoting.api.pu.PortUnificationTransporter;
import org.apache.dubbo.remoting.exchange.PortUnificationExchanger;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PortUnificationExchangerTest {

    private FrameworkModel frameworkA;
    private FrameworkModel frameworkB;
    private ApplicationModel applicationA;
    private ApplicationModel applicationB;

    @BeforeEach
    void init() {
        frameworkA = new FrameworkModel();
        frameworkB = new FrameworkModel();
        applicationA = frameworkA.newApplication();
        applicationB = frameworkB.newApplication();
        applicationA.getApplicationConfigManager().setApplication(new ApplicationConfig("provider-a"));
        applicationB.getApplicationConfigManager().setApplication(new ApplicationConfig("provider-b"));
    }

    @AfterEach
    void cleanup() {
        PortUnificationExchanger.close(frameworkA);
        PortUnificationExchanger.close(frameworkB);
        assertFalse(PortUnificationExchanger.getServers().values().stream()
                .anyMatch(server -> server.getUrl().getOrDefaultFrameworkModel() == frameworkA
                        || server.getUrl().getOrDefaultFrameworkModel() == frameworkB));
        frameworkA.destroy();
        frameworkB.destroy();
    }

    @Test
    void test() {
        URL url = url(applicationA, NetUtils.getAvailablePort());
        AbstractPortUnificationServer server =
                (AbstractPortUnificationServer) PortUnificationExchanger.bind(url, new DefaultPuHandler());
        assertSame(server, PortUnificationExchanger.bind(url, new DefaultPuHandler()));
        PortUnificationExchanger.close(frameworkA);
        assertTrue(server.isClosed());
        assertFalse(server.isClosing());
        assertFalse(server.isBound());
        assertFalse(PortUnificationExchanger.getServers().containsKey(url.getAddress()));
        AbstractPortUnificationServer rebound =
                (AbstractPortUnificationServer) PortUnificationExchanger.bind(url, new DefaultPuHandler());
        assertNotSame(server, rebound);
        assertTrue(rebound.isBound());
    }

    @Test
    void testConnection() {
        URL url = url(applicationA, NetUtils.getAvailablePort());
        PortUnificationExchanger.bind(url, new DefaultPuHandler());
        AbstractConnectionClient first = PortUnificationExchanger.connect(url, new DefaultPuHandler());
        AbstractConnectionClient second = PortUnificationExchanger.connect(url, new DefaultPuHandler());
        try {
            assertTrue(first.isAvailable());
            assertTrue(second.isAvailable());
        } finally {
            first.close();
            second.close();
        }
    }

    @Test
    void closesOnlyOwningFrameworkWithRealSockets() throws Exception {
        URL urlA = url(applicationA, NetUtils.getAvailablePort());
        PortUnificationExchanger.bind(urlA, new DefaultPuHandler());
        URL urlB = url(applicationB, NetUtils.getAvailablePort());
        NettyPortUnificationServer serverB =
                (NettyPortUnificationServer) PortUnificationExchanger.bind(urlB, new DefaultPuHandler());
        assertSocketOpen(urlA);
        assertSocketOpen(urlB);

        PortUnificationExchanger.close(frameworkA);

        assertThrows(IOException.class, () -> assertSocketOpen(urlA));
        assertSocketOpen(urlB);
        assertTrue(serverB.isBound());
        assertSame(serverB, PortUnificationExchanger.getServers().get(urlB.getAddress()));
        URL reboundUrl = urlA.setScopeModel(applicationB.getDefaultModule());
        AbstractPortUnificationServer rebound =
                (AbstractPortUnificationServer) PortUnificationExchanger.bind(reboundUrl, new DefaultPuHandler());
        assertSame(frameworkB, rebound.getUrl().getOrDefaultFrameworkModel());
        assertTrue(rebound.isBound());
        assertSocketOpen(reboundUrl);
        PortUnificationExchanger.close(frameworkA);
        assertSocketOpen(reboundUrl);
        assertSocketOpen(urlB);
    }

    @Test
    void rejectsCrossFrameworkProtocolRegistrationWithRealSocket() throws Exception {
        URL urlA = url(applicationA, NetUtils.getAvailablePort());
        NettyPortUnificationServer server =
                (NettyPortUnificationServer) PortUnificationExchanger.bind(urlA, new DefaultPuHandler());
        HashMap<String, ?> originalHandlers = new HashMap<>(server.getSupportedHandlers());
        URL urlB = urlA.setScopeModel(applicationB.getDefaultModule());

        assertThrows(IllegalStateException.class, () -> PortUnificationExchanger.bind(urlB, new DefaultPuHandler()));
        assertEquals(originalHandlers, server.getSupportedHandlers());
        assertSame(frameworkA, server.getUrl().getOrDefaultFrameworkModel());
        PortUnificationExchanger.close(frameworkB);
        assertSocketOpen(urlA);
        assertTrue(server.isBound());
    }

    @Test
    void confirmedCloseRemovesOnlyOwnerAndLegacyCloseStillClosesAll() {
        URL urlA = url(applicationA, 31001);
        URL urlB = url(applicationB, 31002);
        AbstractPortUnificationServer serverA = server(urlA);
        AbstractPortUnificationServer serverB = server(urlB);

        PortUnificationExchanger.close(frameworkA);
        assertFalse(PortUnificationExchanger.getServers().containsKey(urlA.getAddress()));
        assertSame(serverB, PortUnificationExchanger.getServers().get(urlB.getAddress()));
        verify(serverA).close();
        verify(serverB, never()).close();
        PortUnificationExchanger.close();
        assertFalse(PortUnificationExchanger.getServers().containsKey(urlB.getAddress()));
        verify(serverB).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedCloseRetainsOwnershipAndCanBeRetried(boolean reportsClosedAfterFailure) {
        URL urlA = url(applicationA, 31001);
        AbstractPortUnificationServer serverA = server(urlA);
        URL anotherA = url(applicationA, 31003);
        AbstractPortUnificationServer anotherServerA = server(anotherA);
        URL urlB = url(applicationB, 31002);
        AbstractPortUnificationServer serverB = server(urlB);
        doThrow(new IllegalStateException("close failed"))
                .doNothing()
                .when(serverA)
                .close();
        when(serverA.isClosed()).thenReturn(reportsClosedAfterFailure);

        PortUnificationExchanger.close(frameworkA);
        assertSame(serverA, PortUnificationExchanger.getServers().get(urlA.getAddress()));
        verify(anotherServerA).close();
        assertFalse(PortUnificationExchanger.getServers().containsKey(anotherA.getAddress()));
        verify(serverB, never()).close();
        if (!reportsClosedAfterFailure) {
            // Only a server that has not confirmed closure keeps blocking the address.
            // A confirmed-closed stale entry is replaced on bind (covered with real servers in DubboProtocolTest).
            assertThrows(
                    IllegalStateException.class,
                    () -> PortUnificationExchanger.bind(
                            urlA.setScopeModel(applicationB.getDefaultModule()), new DefaultPuHandler()));
            assertThrows(
                    IllegalStateException.class, () -> PortUnificationExchanger.bind(urlA, new DefaultPuHandler()));
        }
        verify(serverA, never()).addSupportedProtocol(any(), any());

        when(serverA.isClosed()).thenReturn(true);
        PortUnificationExchanger.close(frameworkA);
        verify(serverA, times(2)).close();
        assertFalse(PortUnificationExchanger.getServers().containsKey(urlA.getAddress()));
        assertSame(serverB, PortUnificationExchanger.getServers().get(urlB.getAddress()));
    }

    @Test
    void incompleteCloseRetainsOwnershipUntilConfirmed() {
        URL urlA = url(applicationA, 31001);
        AbstractPortUnificationServer serverA = server(urlA);
        when(serverA.isClosed()).thenReturn(false);
        PortUnificationExchanger.close(frameworkA);
        assertSame(serverA, PortUnificationExchanger.getServers().get(urlA.getAddress()));
        assertThrows(
                IllegalStateException.class,
                () -> PortUnificationExchanger.bind(
                        urlA.setScopeModel(applicationB.getDefaultModule()), new DefaultPuHandler()));
        when(serverA.isClosed()).thenReturn(true);
        PortUnificationExchanger.close(frameworkA);
        verify(serverA, times(2)).close();
        assertFalse(PortUnificationExchanger.getServers().containsKey(urlA.getAddress()));
    }

    @Test
    void closeUsesActualServerUrlAndDefaultFramework() {
        URL unscoped = URL.valueOf("empty://127.0.0.1:31004");
        FrameworkModel defaultFramework = unscoped.getOrDefaultFrameworkModel();
        AbstractPortUnificationServer server = server(unscoped);
        try {
            PortUnificationExchanger.close(frameworkB);
            verify(server, never()).close();
            PortUnificationExchanger.close(defaultFramework);
            verify(server).close();
            assertFalse(PortUnificationExchanger.getServers().containsKey(unscoped.getAddress()));
        } finally {
            PortUnificationExchanger.getServers().remove(unscoped.getAddress(), server);
        }
        assertThrows(NullPointerException.class, () -> PortUnificationExchanger.close(null));
    }

    @Test
    void protocolRegistrationFailureDoesNotOrphanBoundServer() throws Exception {
        URL urlA = url(applicationA, 31001);
        AbstractPortUnificationServer serverA = server(urlA);
        PortUnificationExchanger.getServers().remove(urlA.getAddress());
        PortUnificationTransporter transporter = mock(PortUnificationTransporter.class);
        when(transporter.bind(any(), any())).thenReturn(serverA);
        doThrow(new IllegalStateException("registration failed")).when(serverA).addSupportedProtocol(any(), any());
        try (MockedStatic<PortUnificationExchanger> exchanger =
                mockStatic(PortUnificationExchanger.class, CALLS_REAL_METHODS)) {
            exchanger.when(() -> PortUnificationExchanger.getTransporter(urlA)).thenReturn(transporter);
            assertThrows(
                    IllegalStateException.class, () -> PortUnificationExchanger.bind(urlA, new DefaultPuHandler()));
            assertSame(serverA, PortUnificationExchanger.getServers().get(urlA.getAddress()));
        }
        PortUnificationExchanger.close(frameworkA);
        verify(serverA).close();
    }

    @Test
    void concurrentBindCannotReuseServerDuringIncompleteClose() throws Exception {
        URL urlA = url(applicationA, 31001);
        AbstractPortUnificationServer serverA = server(urlA);
        when(serverA.isClosed()).thenReturn(false);
        CountDownLatch closing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch binding = new CountDownLatch(1);
        doAnswer(invocation -> {
                    closing.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                    return null;
                })
                .when(serverA)
                .close();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> close = executor.submit(() -> PortUnificationExchanger.close(frameworkA));
            assertTrue(closing.await(5, TimeUnit.SECONDS));
            Future<?> bind = executor.submit(() -> {
                binding.countDown();
                return PortUnificationExchanger.bind(
                        urlA.setScopeModel(applicationB.getDefaultModule()), new DefaultPuHandler());
            });
            assertTrue(binding.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> bind.get(100, TimeUnit.MILLISECONDS));
            assertSame(serverA, PortUnificationExchanger.getServers().get(urlA.getAddress()));
            release.countDown();
            close.get(5, TimeUnit.SECONDS);
            ExecutionException failure = assertThrows(ExecutionException.class, () -> bind.get(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            verify(serverA, never()).addSupportedProtocol(any(), any());
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            when(serverA.isClosed()).thenReturn(true);
        }
    }

    private URL url(ApplicationModel applicationModel, int port) {
        return URL.valueOf("empty://127.0.0.1:" + port + "?iothreads=1")
                .setScopeModel(applicationModel.getDefaultModule());
    }

    private AbstractPortUnificationServer server(URL url) {
        AbstractPortUnificationServer server = mock(AbstractPortUnificationServer.class);
        AtomicBoolean closed = new AtomicBoolean();
        AtomicBoolean closing = new AtomicBoolean();
        when(server.getUrl()).thenReturn(url);
        when(server.isClosed()).thenAnswer(invocation -> closed.get());
        when(server.isClosing()).thenAnswer(invocation -> closing.get());
        doAnswer(invocation -> {
                    closing.set(true);
                    return null;
                })
                .when(server)
                .startClose();
        doAnswer(invocation -> {
                    closed.set(true);
                    return null;
                })
                .when(server)
                .close();
        PortUnificationExchanger.getServers().put(url.getAddress(), server);
        return server;
    }

    private void assertSocketOpen(URL url) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(url.getHost(), url.getPort()), 1000);
            assertTrue(socket.isConnected());
        }
    }
}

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
import org.apache.dubbo.remoting.Channel;
import org.apache.dubbo.remoting.RemotingServer;
import org.apache.dubbo.remoting.transport.ChannelHandlerAdapter;
import org.apache.dubbo.remoting.transport.netty4.NettyHttp3Server;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedConstruction;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Http3ExchangerTest {

    private FrameworkModel frameworkA;
    private FrameworkModel frameworkB;
    private ConcurrentMap<String, RemotingServer> servers;
    private final List<RealUdpServer> realServers = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void init() throws Exception {
        frameworkA = new FrameworkModel();
        frameworkB = new FrameworkModel();
        Field field = Http3Exchanger.class.getDeclaredField("SERVERS");
        field.setAccessible(true);
        servers = (ConcurrentMap<String, RemotingServer>) field.get(null);
    }

    @AfterEach
    void cleanup() throws Exception {
        // Release injected close gates even when an assertion fails before the normal retry.
        for (RealUdpServer server : realServers) server.dispose();
        Http3Exchanger.close(frameworkA);
        Http3Exchanger.close(frameworkB);
        servers.entrySet().removeIf(entry -> {
            FrameworkModel owner = entry.getValue().getUrl().getOrDefaultFrameworkModel();
            return owner == frameworkA || owner == frameworkB;
        });
        frameworkA.destroy();
        frameworkB.destroy();
    }

    @Test
    void closesOnlyOwningFrameworkAndLegacyCloseStillClosesAll() {
        URL urlA = url(frameworkA, 32001);
        URL urlB = url(frameworkB, 32002);
        NettyHttp3Server serverA = server(urlA);
        NettyHttp3Server serverB = server(urlB);
        Http3Exchanger.close(frameworkA);
        assertFalse(servers.containsKey(urlA.getAddress()));
        assertSame(serverB, servers.get(urlB.getAddress()));
        verify(serverA).close();
        verify(serverB, never()).close();
        Http3Exchanger.close();
        verify(serverB).close();
        assertFalse(servers.containsKey(urlB.getAddress()));
    }

    @Test
    void bindReusesSameOwnerAndRejectsCrossFrameworkBeforeCreatingAnotherServer() {
        URL urlA = url(frameworkA, 32001);
        URL urlB = url(frameworkB, 32001);
        try (MockedConstruction<NettyHttp3Server> construction =
                mockConstruction(NettyHttp3Server.class, (server, context) -> {
                    configureServer(server, (URL) context.arguments().get(0));
                })) {
            RemotingServer serverA = Http3Exchanger.bind(urlA);
            assertSame(serverA, Http3Exchanger.bind(urlA));
            assertThrows(IllegalStateException.class, () -> Http3Exchanger.bind(urlB));
            assertEquals(1, construction.constructed().size());
            assertSame(frameworkA, serverA.getUrl().getOrDefaultFrameworkModel());
            Http3Exchanger.close(frameworkB);
            verify(serverA, never()).close();
            assertSame(serverA, servers.get(urlA.getAddress()));
            Http3Exchanger.close(frameworkA);
            verify(serverA).close();
            assertFalse(servers.containsKey(urlA.getAddress()));
            RemotingServer serverB = Http3Exchanger.bind(urlB);
            assertSame(frameworkB, serverB.getUrl().getOrDefaultFrameworkModel());
            assertEquals(2, construction.constructed().size());
            Http3Exchanger.close(frameworkB);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedCloseRetainsOwnershipAndRetryDoesNotAffectAnotherFramework(boolean reportsClosedAfterFailure) {
        URL urlA = url(frameworkA, 32001);
        NettyHttp3Server serverA = server(urlA);
        URL anotherA = url(frameworkA, 32003);
        NettyHttp3Server anotherServerA = server(anotherA);
        URL urlB = url(frameworkB, 32002);
        NettyHttp3Server serverB = server(urlB);
        doThrow(new IllegalStateException("close failed"))
                .doNothing()
                .when(serverA)
                .close();
        when(serverA.isClosed()).thenReturn(reportsClosedAfterFailure);

        Http3Exchanger.close(frameworkA);
        assertSame(serverA, servers.get(urlA.getAddress()));
        verify(anotherServerA).close();
        assertFalse(servers.containsKey(anotherA.getAddress()));
        verify(serverB, never()).close();
        assertThrows(IllegalStateException.class, () -> Http3Exchanger.bind(url(frameworkB, 32001)));
        assertThrows(IllegalStateException.class, () -> Http3Exchanger.bind(urlA));
        when(serverA.isClosed()).thenReturn(true);
        Http3Exchanger.close(frameworkA);
        verify(serverA, times(2)).close();
        assertFalse(servers.containsKey(urlA.getAddress()));
        assertSame(serverB, servers.get(urlB.getAddress()));
    }

    @Test
    void incompleteCloseDoesNotReleaseAddress() {
        URL urlA = url(frameworkA, 32001);
        NettyHttp3Server serverA = server(urlA);
        when(serverA.isClosed()).thenReturn(false);
        Http3Exchanger.close(frameworkA);
        assertSame(serverA, servers.get(urlA.getAddress()));
        assertThrows(IllegalStateException.class, () -> Http3Exchanger.bind(url(frameworkB, 32001)));
        when(serverA.isClosed()).thenReturn(true);
        Http3Exchanger.close(frameworkA);
        verify(serverA, times(2)).close();
        assertFalse(servers.containsKey(urlA.getAddress()));
    }

    @Test
    void closeUsesActualServerUrlNotRequestedFramework() {
        URL requested = url(frameworkB, 32001);
        URL actual = url(frameworkA, 32001);
        try (MockedConstruction<NettyHttp3Server> construction =
                mockConstruction(NettyHttp3Server.class, (server, context) -> configureServer(server, actual))) {
            RemotingServer server = Http3Exchanger.bind(requested);
            assertEquals(1, construction.constructed().size());
            Http3Exchanger.close(frameworkB);
            verify(server, never()).close();
            assertSame(server, servers.get(actual.getAddress()));
            assertThrows(IllegalStateException.class, () -> Http3Exchanger.bind(requested));
            Http3Exchanger.close(frameworkA);
            verify(server).close();
            assertFalse(servers.containsKey(actual.getAddress()));
        }
        assertThrows(NullPointerException.class, () -> Http3Exchanger.close(null));
    }

    @Test
    void closeResolvesUnscopedUrlToDefaultFramework() {
        URL url = URL.valueOf("tri://127.0.0.1:32004?http3=true");
        NettyHttp3Server server = server(url);
        try {
            Http3Exchanger.close(frameworkB);
            verify(server, never()).close();
            Http3Exchanger.close(url.getOrDefaultFrameworkModel());
            verify(server).close();
            assertFalse(servers.containsKey(url.getAddress()));
        } finally {
            servers.remove(url.getAddress(), server);
        }
    }

    @Test
    void concurrentBindCannotReuseServerDuringIncompleteClose() throws Exception {
        URL urlA = url(frameworkA, 32001);
        NettyHttp3Server serverA = server(urlA);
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
            Future<?> close = executor.submit(() -> Http3Exchanger.close(frameworkA));
            assertTrue(closing.await(5, TimeUnit.SECONDS));
            Future<?> bind = executor.submit(() -> {
                binding.countDown();
                return Http3Exchanger.bind(url(frameworkB, 32001));
            });
            assertTrue(binding.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> bind.get(100, TimeUnit.MILLISECONDS));
            assertSame(serverA, servers.get(urlA.getAddress()));
            release.countDown();
            close.get(5, TimeUnit.SECONDS);
            ExecutionException failure = assertThrows(ExecutionException.class, () -> bind.get(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            when(serverA.isClosed()).thenReturn(true);
        }
    }

    @Test
    void realUdpFalseSuccessRetainsOwnershipAndRetryActuallyReleasesAddress() throws Exception {
        try (RealUdpServer real = realServer()) {
            CloseGate gate = new CloseGate(false);
            real.udp.pipeline().addLast(gate);
            URL address = real.getUrl();
            servers.put(address.getAddress(), real);
            NettyHttp3Server other = server(url(frameworkB, 32002));
            Http3Exchanger.close(frameworkA);
            assertTrue(real.udp.isOpen());
            assertTrue(real.isBound());
            assertFalse(real.isClosed());
            assertSame(real, servers.get(address.getAddress()));
            assertFalse(real.group.isShuttingDown());
            assertThrows(IllegalStateException.class, () -> Http3Exchanger.bind(url(frameworkB, address.getPort())));
            verify(other, never()).close();
            real.udp.pipeline().remove(gate);
            Http3Exchanger.close(frameworkA);
            await().atMost(3, TimeUnit.SECONDS).until(real::isClosed);
            Http3Exchanger.close(frameworkA);
            assertFalse(real.udp.isOpen());
            assertTrue(real.group.isTerminated());
            assertFalse(servers.containsKey(address.getAddress()));
            verify(other, never()).close();
        }
    }

    @Test
    void realUdpGroupFailureRetainsOwnershipUntilRetryConfirmsTermination() throws Exception {
        try (RealUdpServer real = realServer()) {
            AtomicInteger shutdowns = new AtomicInteger();
            EventLoopGroup injected = (EventLoopGroup) Proxy.newProxyInstance(
                    EventLoopGroup.class.getClassLoader(),
                    new Class<?>[] {EventLoopGroup.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("shutdownGracefully") && shutdowns.getAndIncrement() == 0) {
                            return ImmediateEventExecutor.INSTANCE.newFailedFuture(
                                    new IllegalStateException("injected"));
                        }
                        try {
                            return method.invoke(real.group, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            RealUdpServer.field(real, "bossGroup", injected);
            String address = real.getUrl().getAddress();
            servers.put(address, real);
            Http3Exchanger.close(frameworkA);
            assertFalse(real.udp.isOpen());
            assertFalse(real.isClosed());
            assertSame(real, servers.get(address));
            assertFalse(real.group.isTerminated());
            Http3Exchanger.close(frameworkA);
            await().atMost(3, TimeUnit.SECONDS).until(real::isClosed);
            Http3Exchanger.close(frameworkA);
            assertTrue(real.group.isTerminated());
            assertFalse(servers.containsKey(address));
            assertEquals(2, shutdowns.get());
        }
    }

    @Test
    void realUdpOwnEventLoopCloseRetainsOwnershipThroughAsyncCompletion() throws Exception {
        try (RealUdpServer real = realServer()) {
            CloseGate gate = new CloseGate(true);
            real.udp.pipeline().addLast(gate);
            String address = real.getUrl().getAddress();
            servers.put(address, real);
            real.udp.eventLoop().submit(() -> Http3Exchanger.close(frameworkA)).get(1, TimeUnit.SECONDS);
            assertTrue(gate.entered.await(1, TimeUnit.SECONDS));
            assertTrue(real.udp.isOpen());
            assertFalse(real.isClosed());
            assertSame(real, servers.get(address));
            assertThrows(
                    IllegalStateException.class,
                    () -> Http3Exchanger.bind(url(frameworkB, real.getUrl().getPort())));
            // Finish the actual close without another close request; the transport confirms asynchronously.
            gate.context.executor().execute(() -> gate.context.close(gate.pending));
            await().atMost(3, TimeUnit.SECONDS).until(real::isClosed);
            assertFalse(real.udp.isOpen());
            assertTrue(real.group.isTerminated());
            // Exchanger removes ownership on its next close pass, not merely when a request is submitted.
            assertSame(real, servers.get(address));
            Http3Exchanger.close(frameworkA);
            assertFalse(servers.containsKey(address));
        }
    }

    private RealUdpServer realServer() throws Exception {
        // Real dispatcher/executor initialization requires an application/module, not just a framework.
        RealUdpServer server = new RealUdpServer(
                url(frameworkA, 0).setScopeModel(frameworkA.newApplication().getDefaultModule()));
        realServers.add(server);
        return server;
    }

    // Only doOpen is substituted; close/isClosed are never mocked and always operate on an actual UDP socket.
    private static class RealUdpServer extends NettyHttp3Server implements AutoCloseable {
        final io.netty.channel.Channel udp;
        final EventLoopGroup group;

        RealUdpServer(URL url) throws Exception {
            super(url, new ChannelHandlerAdapter());
            Field channelField = NettyHttp3Server.class.getDeclaredField("channel");
            channelField.setAccessible(true);
            udp = (io.netty.channel.Channel) channelField.get(this);
            group = udp.eventLoop().parent();
            setUrl(url.setPort(((InetSocketAddress) udp.localAddress()).getPort()));
        }

        @Override
        protected void doOpen() throws Exception {
            EventLoopGroup loops = new NioEventLoopGroup(1);
            field(this, "bossGroup", loops);
            field(this, "channels", new ConcurrentHashMap<String, Channel>());
            field(this, "serverShutdownTimeoutMills", 200);
            field(
                    this,
                    "channel",
                    new Bootstrap()
                            .group(loops)
                            .channel(NioDatagramChannel.class)
                            .handler(new ChannelOutboundHandlerAdapter())
                            .bind(new InetSocketAddress("127.0.0.1", 0))
                            .sync()
                            .channel());
        }

        static void field(Object server, String name, Object value) throws Exception {
            Field field = NettyHttp3Server.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(server, value);
        }

        @Override
        public void close() {
            // Normal close remains the production entry point. Cleanup uses dispose() separately below.
            super.close();
        }

        void dispose() throws Exception {
            if (udp.isOpen()) {
                udp.eventLoop()
                        .submit(() -> {
                            if (udp.pipeline().get(CloseGate.class) != null) {
                                udp.pipeline().remove(CloseGate.class);
                            }
                            udp.close();
                        })
                        .get(3, TimeUnit.SECONDS);
            }
            assertTrue(
                    group.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).awaitUninterruptibly(3, TimeUnit.SECONDS));
        }
    }

    private static class CloseGate extends ChannelOutboundHandlerAdapter {
        final boolean hold;
        final CountDownLatch entered = new CountDownLatch(1);
        volatile ChannelHandlerContext context;
        volatile ChannelPromise pending;

        CloseGate(boolean hold) {
            this.hold = hold;
        }

        @Override
        public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
            context = ctx;
            pending = promise;
            if (!hold) {
                promise.setSuccess();
            }
            entered.countDown();
        }
    }

    private URL url(FrameworkModel framework, int port) {
        return URL.valueOf("tri://127.0.0.1:" + port + "?http3=true").setScopeModel(framework);
    }

    private NettyHttp3Server server(URL url) {
        NettyHttp3Server server = mock(NettyHttp3Server.class);
        configureServer(server, url);
        servers.put(url.getAddress(), server);
        return server;
    }

    private void configureServer(NettyHttp3Server server, URL url) {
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
    }
}

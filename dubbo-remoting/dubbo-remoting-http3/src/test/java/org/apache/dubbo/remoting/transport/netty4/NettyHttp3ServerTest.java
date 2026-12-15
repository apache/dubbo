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
import org.apache.dubbo.common.threadpool.manager.ExecutorRepository;
import org.apache.dubbo.remoting.Channel;
import org.apache.dubbo.remoting.RemotingException;
import org.apache.dubbo.remoting.transport.ChannelHandlerAdapter;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.quic.Quic;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.apache.dubbo.remoting.http3.netty4.Constants.PIPELINE_CONFIGURATOR_KEY;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class NettyHttp3ServerTest {
    private FrameworkModel framework;
    private UdpServer server;
    private final List<EventLoopGroup> groups = new ArrayList<>();
    private final List<io.netty.channel.Channel> sockets = new ArrayList<>();

    @BeforeEach
    void setup() throws Exception {
        framework = new FrameworkModel();
        server = new UdpServer(URL.valueOf("tri://127.0.0.1:0")
                .setScopeModel(framework.newApplication().getDefaultModule()));
        groups.add(server.group());
        sockets.add(server.udp());
    }

    @AfterEach
    void cleanup() throws Exception {
        for (io.netty.channel.Channel socket : sockets) {
            if (socket.isOpen()) {
                socket.eventLoop()
                        .submit(() -> {
                            if (socket.pipeline().get(CloseFault.class) != null) {
                                socket.pipeline().remove(CloseFault.class);
                            }
                            socket.close();
                        })
                        .get(3, TimeUnit.SECONDS);
            }
        }
        for (EventLoopGroup group : groups) {
            assertTrue(
                    group.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).awaitUninterruptibly(3, TimeUnit.SECONDS));
        }
        framework.destroy();
    }

    @Test
    void confirmsRealUdpCloseAndGroupTerminationAndShutsDownServerExecutor() throws Exception {
        io.netty.channel.Channel udp = server.udp();
        int port = ((InetSocketAddress) udp.localAddress()).getPort();
        ExecutorService executor = ExecutorRepository.getInstance(
                        server.getUrl().getOrDefaultApplicationModel())
                .getExecutor(server.getUrl());
        assertTrue(server.isBound());
        server.close(2000);
        await().atMost(3, TimeUnit.SECONDS).until(server::isClosed);
        assertFalse(udp.isOpen());
        assertTrue(udp.closeFuture().isSuccess());
        assertTrue(server.group().isTerminated());
        assertTrue(executor.isShutdown());
        assertFalse(server.isBound());
        try (java.net.DatagramSocket rebound = new java.net.DatagramSocket(new InetSocketAddress("127.0.0.1", port))) {
            assertEquals(port, rebound.getLocalPort());
        }
        server.close(0);
        assertTrue(server.isClosed());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void rejectedThrownAndFalseSuccessfulUdpCloseRetainHandleForRetry(int mode) throws Exception {
        CloseFault fault = install(server.udp(), mode);
        io.netty.channel.Channel original = server.udp();
        server.close(200);
        assertFalse(server.isClosed());
        assertTrue(server.isClosing());
        assertTrue(original.isOpen());
        assertTrue(server.isBound());
        assertFalse(server.group().isShuttingDown());
        assertSame(original, server.udp());
        fault.mode = 0;
        server.close(2000);
        await().atMost(3, TimeUnit.SECONDS).until(server::isClosed);
        assertFalse(original.isOpen());
        assertEquals(2, fault.calls.get());
    }

    @Test
    void timeoutAndConcurrentCallersShareOneAttemptAndCompleteAsynchronously() throws Exception {
        CloseFault fault = install(server.udp(), 4);
        ExecutorService callers = Executors.newFixedThreadPool(4);
        try {
            long start = System.nanoTime();
            List<Future<?>> closes = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                closes.add(callers.submit(() -> server.close(40)));
            }
            for (Future<?> close : closes) {
                close.get(2, TimeUnit.SECONDS);
            }
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1500);
            assertEquals(1, fault.calls.get());
            assertTrue(server.udp().isOpen());
            assertFalse(server.isClosed());
            assertFalse(server.group().isShuttingDown());
            fault.release();
            await().atMost(3, TimeUnit.SECONDS).until(server::isClosed);
            assertFalse(server.udp().isOpen());
            assertTrue(server.group().isTerminated());
        } finally {
            callers.shutdownNow();
            assertTrue(callers.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void closeOnOwnEventLoopDoesNotBlockAndLaterCompletes() throws Exception {
        CloseFault fault = install(server.udp(), 4);
        server.udp().eventLoop().submit(() -> server.close(5000)).get(1, TimeUnit.SECONDS);
        assertEquals(1, fault.calls.get());
        assertFalse(server.isClosed());
        assertTrue(server.udp().isOpen());
        fault.release();
        await().atMost(3, TimeUnit.SECONDS).until(server::isClosed);
        assertTrue(server.group().isTerminated());
    }

    @Test
    void nativeChildFailureIsNotHiddenByWrapperClosedOrRemovedMapping() throws Exception {
        io.netty.channel.Channel child = newChild();
        CloseFault fault = install(child, 2);
        server.children().add(child);
        Map<String, Channel> map = server.channelMap();
        NettyChannel wrapper = NettyChannel.getOrAddChannel(child, server.getUrl(), new ChannelHandlerAdapter());
        map.put("child", wrapper);
        // The UDP close removes the public mapping; the transport must already have retained the child.
        server.udp().closeFuture().addListener(ignored -> map.clear());
        server.close(500);
        assertFalse(server.udp().isOpen());
        assertTrue(child.isOpen());
        assertFalse(server.isClosed());
        assertFalse(server.group().isShuttingDown());
        assertTrue(map.isEmpty());
        wrapper.close();
        assertTrue(wrapper.isClosed());
        assertTrue(child.isOpen());
        fault.mode = 0;
        server.close(2000);
        await().atMost(3, TimeUnit.SECONDS).until(server::isClosed);
        assertFalse(child.isOpen());
        assertTrue(child.closeFuture().isSuccess());
        NettyChannel.removeChannel(child);
    }

    @Test
    void childEventLoopAlsoCannotWaitForClose() throws Exception {
        io.netty.channel.Channel child = newChild();
        server.children().add(child);
        CloseFault fault = install(server.udp(), 4);
        child.eventLoop().submit(() -> server.close(5000)).get(1, TimeUnit.SECONDS);
        assertTrue(fault.entered.await(1, TimeUnit.SECONDS));
        assertFalse(server.isClosed());
        fault.release();
        await().atMost(3, TimeUnit.SECONDS).until(server::isClosed);
        assertFalse(child.isOpen());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedOrFalseSuccessfulGroupShutdownDoesNotMarkClosedAndCanRetry(boolean falseSuccess) throws Exception {
        EventLoopGroup realGroup = server.group();
        AtomicInteger shutdowns = new AtomicInteger();
        EventLoopGroup injected = (EventLoopGroup) Proxy.newProxyInstance(
                EventLoopGroup.class.getClassLoader(), new Class<?>[] {EventLoopGroup.class}, (proxy, method, args) -> {
                    if (method.getName().equals("shutdownGracefully") && shutdowns.getAndIncrement() == 0) {
                        return falseSuccess
                                ? ImmediateEventExecutor.INSTANCE.newSucceededFuture(null)
                                : ImmediateEventExecutor.INSTANCE.newFailedFuture(
                                        new IllegalStateException("injected"));
                    }
                    try {
                        return method.invoke(realGroup, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        set(server, "bossGroup", injected);
        server.close(500);
        assertFalse(server.udp().isOpen());
        assertFalse(server.isClosed());
        assertFalse(realGroup.isTerminated());
        server.close(2000);
        await().atMost(3, TimeUnit.SECONDS).until(server::isClosed);
        assertTrue(realGroup.isTerminated());
        assertEquals(2, shutdowns.get());
    }

    @Test
    void udpAndChildStagesConsumeOneTotalBudget() throws Exception {
        io.netty.channel.Channel child = newChild();
        server.children().add(child);
        CloseFault udpFault = install(server.udp(), 4);
        CloseFault childFault = install(child, 4);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            long start = System.nanoTime();
            Future<?> close = caller.submit(() -> server.close(150));
            assertTrue(udpFault.entered.await(1, TimeUnit.SECONDS));
            server.udp().eventLoop().schedule(udpFault::release, 90, TimeUnit.MILLISECONDS);
            assertTrue(childFault.entered.await(1, TimeUnit.SECONDS));
            close.get(500, TimeUnit.MILLISECONDS);
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 500);
            assertFalse(server.isClosed());
            assertFalse(server.udp().isOpen());
            assertTrue(child.isOpen());
            childFault.release();
            await().atMost(3, TimeUnit.SECONDS).until(server::isClosed);
        } finally {
            caller.shutdownNow();
            assertTrue(caller.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void boundAndChannelAccessorsTolerateMissingHandles() throws Exception {
        io.netty.channel.Channel original = server.udp();
        set(server, "channel", null);
        set(server, "channels", null);
        assertFalse(server.isBound());
        assertTrue(server.getChannels().isEmpty());
        assertNull(server.getChannel(new InetSocketAddress("127.0.0.1", 42)));
        set(server, "channel", original);
        server.close(2000);
        await().atMost(3, TimeUnit.SECONDS).until(server::isClosed);
    }

    @Test
    void productionQuicCodecBindsRealUdpWhenNativeIsAvailable() throws Exception {
        assumeTrue(Quic.isAvailable(), "QUIC native unavailable: " + Quic.unavailabilityCause());
        URL url = URL.valueOf("tri://127.0.0.1:0")
                .setScopeModel(framework.newApplication().getDefaultModule())
                .putAttribute(PIPELINE_CONFIGURATOR_KEY, (Consumer<ChannelPipeline>) pipeline -> {});
        NettyHttp3Server nativeServer = new NettyHttp3Server(url, new ChannelHandlerAdapter());
        io.netty.channel.Channel udp = (io.netty.channel.Channel) get(nativeServer, "channel");
        EventLoopGroup group = (EventLoopGroup) get(nativeServer, "bossGroup");
        groups.add(group);
        sockets.add(udp);
        assertTrue(nativeServer.isBound());
        nativeServer.close(2000);
        await().atMost(3, TimeUnit.SECONDS).until(nativeServer::isClosed);
        assertFalse(udp.isOpen());
        assertTrue(group.isTerminated());
    }

    private io.netty.channel.Channel newChild() throws Exception {
        EventLoopGroup group = new NioEventLoopGroup(1);
        groups.add(group);
        io.netty.channel.Channel child = UdpServer.bind(group);
        sockets.add(child);
        return child;
    }

    private CloseFault install(io.netty.channel.Channel socket, int mode) throws Exception {
        CloseFault fault = new CloseFault(mode);
        socket.eventLoop().submit(() -> socket.pipeline().addLast(fault)).get(3, TimeUnit.SECONDS);
        return fault;
    }

    private static Object get(Object server, String name) throws Exception {
        Field field = NettyHttp3Server.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(server);
    }

    private static void set(Object server, String name, Object value) throws Exception {
        Field field = NettyHttp3Server.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(server, value);
    }

    // Only startup is replaced: every close/lifecycle method is the real HTTP3 implementation, with real UDP.
    // These fault tests intentionally do not require QUIC JNI or a TLS credential setup.
    private static class UdpServer extends NettyHttp3Server {
        UdpServer(URL url) throws RemotingException {
            super(url, new ChannelHandlerAdapter());
        }

        @Override
        protected void doOpen() throws Exception {
            EventLoopGroup group = new NioEventLoopGroup(1);
            set(this, "bossGroup", group);
            set(this, "channels", new ConcurrentHashMap<String, Channel>());
            set(this, "quicChannels", new DefaultChannelGroup(ImmediateEventExecutor.INSTANCE));
            set(this, "serverShutdownTimeoutMills", 100);
            set(this, "channel", bind(group));
        }

        static io.netty.channel.Channel bind(EventLoopGroup group) throws InterruptedException {
            return new Bootstrap()
                    .group(group)
                    .channel(NioDatagramChannel.class)
                    .handler(new ChannelOutboundHandlerAdapter())
                    .bind(new InetSocketAddress("127.0.0.1", 0))
                    .sync()
                    .channel();
        }

        io.netty.channel.Channel udp() throws Exception {
            return (io.netty.channel.Channel) get(this, "channel");
        }

        EventLoopGroup group() throws Exception {
            return (EventLoopGroup) get(this, "bossGroup");
        }

        ChannelGroup children() throws Exception {
            return (ChannelGroup) get(this, "quicChannels");
        }

        @SuppressWarnings("unchecked")
        Map<String, Channel> channelMap() throws Exception {
            return (Map<String, Channel>) get(this, "channels");
        }
    }

    private static class CloseFault extends ChannelOutboundHandlerAdapter {
        volatile int mode;
        final AtomicInteger calls = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        volatile ChannelHandlerContext context;
        volatile ChannelPromise pending;

        CloseFault(int mode) {
            this.mode = mode;
        }

        @Override
        public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
            calls.incrementAndGet();
            switch (mode) {
                case 1:
                    promise.setFailure(new IllegalStateException("injected close failure"));
                    break;
                case 2:
                    promise.setSuccess(); // A successful request is not proof that the socket closed.
                    break;
                case 3:
                    throw new IllegalStateException("injected thrown close failure");
                case 4:
                    context = ctx;
                    pending = promise;
                    entered.countDown();
                    break;
                default:
                    ctx.close(promise);
            }
        }

        void release() {
            context.executor().execute(() -> context.close(pending));
        }
    }
}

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
import org.apache.dubbo.remoting.RemotingException;
import org.apache.dubbo.remoting.api.WireProtocol;
import org.apache.dubbo.remoting.api.pu.DefaultPuHandler;
import org.apache.dubbo.remoting.exchange.PortUnificationExchanger;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class NettyPortUnificationCloseTest {

    @ParameterizedTest
    @CsvSource({"workerGroup,true", "bossGroup,true", "workerGroup,false", "bossGroup,false"})
    void partialGroupFailureRetriesAfterSiblingTerminationWithoutReclosingListener(
            String failingField, boolean throwsFirst) throws Exception {
        FrameworkModel framework = framework("partial-group-retry");
        URL url = url(framework, NetUtils.getAvailablePort());
        NettyPortUnificationServer server =
                (NettyPortUnificationServer) PortUnificationExchanger.bind(url, new DefaultPuHandler());
        set(server, "serverShutdownTimeoutMills", 25);
        EventLoopGroup failing = group(server, failingField);
        EventLoopGroup sibling = group(server, failingField.equals("workerGroup") ? "bossGroup" : "workerGroup");
        AtomicInteger shutdownCalls = new AtomicInteger();
        EventLoopGroup decorated = (EventLoopGroup) Proxy.newProxyInstance(
                EventLoopGroup.class.getClassLoader(), new Class<?>[] {EventLoopGroup.class}, (proxy, method, args) -> {
                    if (method.getName().equals("shutdownGracefully") && shutdownCalls.incrementAndGet() == 1) {
                        IllegalStateException failure =
                                new IllegalStateException("injected first group shutdown failure");
                        if (throwsFirst) {
                            throw failure;
                        }
                        return ImmediateEventExecutor.INSTANCE.newFailedFuture(failure);
                    }
                    try {
                        return method.invoke(failing, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        set(server, failingField, decorated);
        io.netty.channel.Channel listener = listener(server);
        AtomicInteger socketCloses = new AtomicInteger();
        listener.pipeline()
                .addLast(ImmediateEventExecutor.INSTANCE, "count-close", new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                        socketCloses.incrementAndGet();
                        ctx.close(promise);
                    }
                });
        WireProtocol protocol = mock(WireProtocol.class);
        server.getProtocols().put("count-cleanup", protocol);
        try {
            PortUnificationExchanger.close(framework);
            await().atMost(3, TimeUnit.SECONDS).until(() -> closeFuture(server).isDone());
            await().atMost(3, TimeUnit.SECONDS).until(sibling::isTerminated);
            assertFalse(closeFuture(server).isSuccess());
            assertFalse(server.isClosed());
            assertTrue(server.isClosing());
            assertSame(server, PortUnificationExchanger.getServers().get(url.getAddress()));
            assertTrue(listener.closeFuture().isSuccess());
            assertFalse(listener.isOpen());
            assertFalse(failing.isShuttingDown());
            assertEquals(1, shutdownCalls.get());
            PortUnificationExchanger.close(framework);
            awaitClosed(server);
            PortUnificationExchanger.close(framework);
            assertEquals(2, shutdownCalls.get());
            assertEquals(1, socketCloses.get());
            verify(protocol, times(1)).close();
            assertTrue(failing.isTerminated());
            assertSame(listener, listener(server));
            assertFalse(PortUnificationExchanger.getServers().containsKey(url.getAddress()));
        } finally {
            set(server, failingField, failing);
            stopGroups(server);
            PortUnificationExchanger.close(framework);
            framework.destroy();
        }
    }

    @Test
    void synchronousListeningCloseAndConcurrentCallersStayWithinBudget() throws Exception {
        FrameworkModel framework = framework("synchronous-listener");
        NettyPortUnificationServer server = new NettyPortUnificationServer(url(framework, 0), new DefaultPuHandler());
        set(server, "serverShutdownTimeoutMills", 25);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        listener(server)
                .pipeline()
                .addLast(ImmediateEventExecutor.INSTANCE, "slow-inline-close", new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void close(ChannelHandlerContext ctx, ChannelPromise promise) throws Exception {
                        attempts.incrementAndGet();
                        entered.countDown();
                        assertTrue(release.await(3, TimeUnit.SECONDS));
                        ctx.close(promise);
                    }
                });
        ExecutorService callers = Executors.newFixedThreadPool(3);
        try {
            java.util.concurrent.Future<Long> first = callers.submit(() -> timedClose(server));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            Future<?> attempt = closeFuture(server);
            List<java.util.concurrent.Future<Long>> concurrent = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                concurrent.add(callers.submit(() -> timedClose(server)));
            }
            assertBudget(first);
            for (java.util.concurrent.Future<Long> call : concurrent) {
                assertBudget(call);
            }
            assertSame(attempt, closeFuture(server));
            assertEquals(1, attempts.get());
            assertFalse(attempt.isDone());
            assertFalse(server.isClosed());
            assertTrue(listener(server).isOpen());
            release.countDown();
            awaitClosed(server);
        } finally {
            release.countDown();
            callers.shutdownNow();
            assertTrue(callers.awaitTermination(3, TimeUnit.SECONDS));
            server.close();
            stopGroups(server);
            framework.destroy();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"bossGroup", "workerGroup"})
    void slowProtocolRunsOffEventLoopsAndDoesNotSelfAwait(String callingGroup) throws Exception {
        FrameworkModel framework = framework("protocol-off-loop");
        NettyPortUnificationServer server = new NettyPortUnificationServer(url(framework, 0), new DefaultPuHandler());
        set(server, "serverShutdownTimeoutMills", 25);
        EventLoopGroup boss = group(server, "bossGroup");
        EventLoopGroup worker = group(server, "workerGroup");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        WireProtocol protocol = mock(WireProtocol.class);
        doAnswer(invocation -> {
                    assertFalse(boss.next().inEventLoop());
                    assertFalse(worker.next().inEventLoop());
                    entered.countDown();
                    assertTrue(release.await(3, TimeUnit.SECONDS));
                    return null;
                })
                .when(protocol)
                .close();
        server.getProtocols().put("slow", protocol);
        try {
            long elapsed = group(server, callingGroup)
                    .next()
                    .submit(() -> timedClose(server))
                    .get(200, TimeUnit.MILLISECONDS);
            assertTrue(elapsed < 150, "event-loop close took " + elapsed + "ms");
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            // Both loops must remain able to run unrelated work while protocol cleanup is blocked.
            boss.next().submit(() -> {}).get(200, TimeUnit.MILLISECONDS);
            worker.next().submit(() -> {}).get(200, TimeUnit.MILLISECONDS);
            Future<?> attempt = closeFuture(server);
            assertTrue(timedClose(server) < 150);
            assertSame(attempt, closeFuture(server));
            assertFalse(server.isClosed());
            assertFalse(attempt.isDone());
            release.countDown();
            awaitClosed(server);
            verify(protocol, times(1)).close();
        } finally {
            release.countDown();
            server.close();
            stopGroups(server);
            framework.destroy();
        }
    }

    @Test
    void slowSynchronousAcceptedChannelCloseDoesNotBlockPublicClose() throws Exception {
        FrameworkModel framework = framework("synchronous-client");
        NettyPortUnificationServer server = new NettyPortUnificationServer(url(framework, 0), new DefaultPuHandler());
        set(server, "serverShutdownTimeoutMills", 25);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService callers = Executors.newSingleThreadExecutor();
        try (Socket client = new Socket()) {
            client.connect(server.getLocalAddress());
            client.setSoTimeout(2000);
            await().until(() -> server.getChannels().size() == 1);
            io.netty.channel.Channel accepted =
                    ((NettyChannel) server.getChannels().iterator().next()).getNioChannel();
            accepted.pipeline()
                    .addLast(ImmediateEventExecutor.INSTANCE, "slow-client-close", new ChannelOutboundHandlerAdapter() {
                        @Override
                        public void close(ChannelHandlerContext ctx, ChannelPromise promise) throws Exception {
                            entered.countDown();
                            assertTrue(release.await(3, TimeUnit.SECONDS));
                            ctx.close(promise);
                        }
                    });
            java.util.concurrent.Future<Long> close = callers.submit(() -> timedClose(server));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertBudget(close);
            assertFalse(server.isClosed());
            assertTrue(accepted.isOpen());
            release.countDown();
            awaitClosed(server);
            assertTrue(accepted.closeFuture().isSuccess());
            assertEquals(-1, client.getInputStream().read());
        } finally {
            release.countDown();
            callers.shutdownNow();
            assertTrue(callers.awaitTermination(3, TimeUnit.SECONDS));
            server.close();
            stopGroups(server);
            framework.destroy();
        }
    }

    @Test
    void boundedSharedExecutorRejectsWithoutReleasingOwnershipThenRetriesAndRetiresThreads() throws Exception {
        FrameworkModel framework = framework("close-rejection");
        URL url = url(framework, NetUtils.getAvailablePort());
        NettyPortUnificationServer server =
                (NettyPortUnificationServer) PortUnificationExchanger.bind(url, new DefaultPuHandler());
        set(server, "serverShutdownTimeoutMills", 25);
        ThreadPoolExecutor executor = (ThreadPoolExecutor) get(null, "CLOSE_EXECUTOR");
        CountDownLatch entered = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        await().until(() ->
                executor.getActiveCount() == 0 && executor.getQueue().isEmpty());
        try {
            assertEquals(4, executor.getMaximumPoolSize());
            for (int i = 0; i < 4; i++) {
                executor.execute(() -> {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            for (int i = 0; i < 64; i++) {
                executor.execute(() -> {});
            }
            assertEquals(0, executor.getQueue().remainingCapacity());
            assertTrue(timedClose(server) < 150);
            assertTrue(closeFuture(server).isDone());
            assertFalse(closeFuture(server).isSuccess());
            assertTrue(server.isBound());
            assertFalse(server.isClosed());
            assertSame(server, PortUnificationExchanger.getServers().get(url.getAddress()));
            release.countDown();
            await().until(() ->
                    executor.getActiveCount() == 0 && executor.getQueue().isEmpty());
            PortUnificationExchanger.close(framework);
            awaitClosed(server);
            PortUnificationExchanger.close(framework);
            assertFalse(PortUnificationExchanger.getServers().containsKey(url.getAddress()));
            framework.destroy();
            await().atMost(5, TimeUnit.SECONDS).until(() -> executor.getPoolSize() == 0);
            assertTrue(executor.getQueue().isEmpty());
            assertFalse(executor.isShutdown());
        } finally {
            release.countDown();
            server.close();
            stopGroups(server);
            PortUnificationExchanger.close(framework);
            framework.destroy();
        }
    }

    @Test
    void frameworkDestroyDoesNotDiscardInFlightProtocolCleanup() throws Exception {
        FrameworkModel framework = framework("destroy-in-flight");
        NettyPortUnificationServer server = new NettyPortUnificationServer(url(framework, 0), new DefaultPuHandler());
        set(server, "serverShutdownTimeoutMills", 25);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        WireProtocol protocol = mock(WireProtocol.class);
        doAnswer(invocation -> {
                    entered.countDown();
                    assertTrue(release.await(3, TimeUnit.SECONDS));
                    return null;
                })
                .when(protocol)
                .close();
        server.getProtocols().put("slow-destroy", protocol);
        try {
            server.close();
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            Future<?> attempt = closeFuture(server);
            framework.destroy();
            assertFalse(attempt.isDone());
            assertFalse(server.isClosed());
            release.countDown();
            awaitClosed(server);
            assertSame(attempt, closeFuture(server));
            assertTrue(group(server, "bossGroup").isTerminated());
            assertTrue(group(server, "workerGroup").isTerminated());
        } finally {
            release.countDown();
            server.close();
            stopGroups(server);
            framework.destroy();
        }
    }

    private static final AtomicReference<NettyPortUnificationServer> FAILED_BIND = new AtomicReference<>();

    private static class FailedBindServer extends NettyPortUnificationServer {
        FailedBindServer(URL url) throws RemotingException {
            super(url, new DefaultPuHandler());
        }

        @Override
        public void doOpen0() {
            FAILED_BIND.set(this);
            super.doOpen0();
        }
    }

    @Test
    void unpublishedFailedBindWithNullListenerClosesGroupsWithoutNpe() throws Exception {
        FrameworkModel framework = framework("failed-bind");
        NettyPortUnificationServer server = null;
        try (ServerSocket occupied = new ServerSocket(0)) {
            assertThrows(RemotingException.class, () -> new FailedBindServer(url(framework, occupied.getLocalPort())));
            server = FAILED_BIND.get();
            assertNotNull(server);
            assertEquals(null, listener(server));
            server.close(25);
            awaitClosed(server);
            server.close(25);
            assertTrue(group(server, "bossGroup").isTerminated());
            assertTrue(group(server, "workerGroup").isTerminated());
            assertTrue(closeFuture(server).isSuccess());
        } finally {
            if (server != null) {
                stopGroups(server);
            }
            FAILED_BIND.set(null);
            framework.destroy();
        }
    }

    private FrameworkModel framework(String name) {
        FrameworkModel framework = new FrameworkModel();
        framework.newApplication().getApplicationConfigManager().setApplication(new ApplicationConfig(name));
        return framework;
    }

    private URL url(FrameworkModel framework, int port) {
        return URL.valueOf("empty://127.0.0.1:" + port + "?iothreads=1")
                .setScopeModel(framework.defaultApplication().getDefaultModule());
    }

    private static Object get(NettyPortUnificationServer server, String name) throws Exception {
        Field field = NettyPortUnificationServer.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(server);
    }

    private static void set(NettyPortUnificationServer server, String name, Object value) throws Exception {
        Field field = NettyPortUnificationServer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(server, value);
    }

    private static io.netty.channel.Channel listener(NettyPortUnificationServer server) throws Exception {
        return (io.netty.channel.Channel) get(server, "channel");
    }

    private static EventLoopGroup group(NettyPortUnificationServer server, String name) throws Exception {
        return (EventLoopGroup) get(server, name);
    }

    private static Future<?> closeFuture(NettyPortUnificationServer server) throws Exception {
        return (Future<?>) get(server, "closeFuture");
    }

    private long timedClose(NettyPortUnificationServer server) {
        long start = System.nanoTime();
        server.close();
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private void assertBudget(java.util.concurrent.Future<Long> call) throws Exception {
        long elapsed = call.get(200, TimeUnit.MILLISECONDS);
        assertTrue(elapsed < 150, "25ms close budget overrun: " + elapsed + "ms");
    }

    private void awaitClosed(NettyPortUnificationServer server) {
        await().atMost(5, TimeUnit.SECONDS).until(server::isClosed);
    }

    private void stopGroups(NettyPortUnificationServer server) throws Exception {
        for (String name : new String[] {"bossGroup", "workerGroup"}) {
            EventLoopGroup group = group(server, name);
            if (group != null) {
                group.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).awaitUninterruptibly(3, TimeUnit.SECONDS);
            }
        }
    }
}

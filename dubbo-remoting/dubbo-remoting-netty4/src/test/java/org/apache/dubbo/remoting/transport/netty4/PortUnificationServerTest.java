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
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.AbstractConfig;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.context.ConfigManager;
import org.apache.dubbo.remoting.api.WireProtocol;
import org.apache.dubbo.remoting.api.pu.DefaultPuHandler;
import org.apache.dubbo.remoting.exchange.PortUnificationExchanger;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.socket.SocketChannel;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.apache.dubbo.common.constants.CommonConstants.EXECUTOR_MANAGEMENT_MODE_DEFAULT;
import static org.apache.dubbo.common.constants.CommonConstants.EXT_PROTOCOL;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

class PortUnificationServerTest {

    @Test
    void testBind() throws Throwable {
        int port = NetUtils.getAvailablePort();
        URL url = URL.valueOf("empty://127.0.0.1:" + port + "?foo=bar&" + EXT_PROTOCOL + "=tri");
        ApplicationModel applicationModel = ApplicationModel.defaultModel();
        ApplicationConfig applicationConfig = new ApplicationConfig("provider-app");
        applicationConfig.setExecutorManagementMode(EXECUTOR_MANAGEMENT_MODE_DEFAULT);
        applicationModel.getApplicationConfigManager().setApplication(applicationConfig);
        ConfigManager configManager = new ConfigManager(applicationModel);
        configManager.setApplication(applicationConfig);
        configManager.getApplication();
        applicationModel.setConfigManager(configManager);
        url = url.setScopeModel(applicationModel);
        ModuleModel moduleModel = applicationModel.getDefaultModule();
        url = url.putAttribute(CommonConstants.SCOPE_MODEL, moduleModel);
        // abstract endpoint need to get codec of url(which is in triple package)
        final NettyPortUnificationServer server = new NettyPortUnificationServer(url, new DefaultPuHandler());
        server.bind();
        Assertions.assertTrue(server.isBound());
        Assertions.assertEquals(2, server.getProtocols().size());
        server.close();
    }

    @Test
    void confirmedCloseStopsRealSocketsAndAllowsStandaloneRebind() throws Throwable {
        FrameworkModel framework = framework("close-sockets");
        NettyPortUnificationServer server = new NettyPortUnificationServer(url(framework, 0), new DefaultPuHandler());
        try (Socket client = new Socket()) {
            InetSocketAddress address = server.getLocalAddress();
            io.netty.channel.Channel listener = listener(server);
            assertTrue(address.getPort() > 0);
            assertTrue(server.isBound());
            assertFalse(server.isClosed());
            client.connect(address, 1000);
            client.setSoTimeout(2000);
            await().untilAsserted(() -> assertEquals(1, server.getChannels().size()));
            server.close();
            assertTrue(server.isClosed());
            assertFalse(server.isClosing());
            assertFalse(server.isBound());
            assertTrue(listener.closeFuture().isSuccess());
            assertFalse(listener.isOpen());
            for (String name : new String[] {"bossGroup", "workerGroup"}) {
                Field field = NettyPortUnificationServer.class.getDeclaredField(name);
                field.setAccessible(true);
                io.netty.channel.EventLoopGroup group = (io.netty.channel.EventLoopGroup) field.get(server);
                assertTrue(group.isTerminated());
                assertTrue(group.terminationFuture().isSuccess());
            }
            assertSame(listener, listener(server));
            assertEquals(address, server.getLocalAddress());
            assertEquals(-1, client.getInputStream().read());
            assertSocketClosed(address);
            server.close();
            assertTrue(server.isClosed());
            server.bind();
            assertFalse(server.isClosed());
            assertFalse(server.isClosing());
            assertTrue(server.isBound());
            assertNotSame(listener, listener(server));
            assertSocketOpen(server.getLocalAddress());
            server.close();
            assertTrue(server.isClosed());
            assertSocketClosed(server.getLocalAddress());
        } finally {
            server.close();
            framework.destroy();
        }
    }

    @Test
    void exchangerReleasesConfirmedOwnerAndAnotherFrameworkRebindsRealAddress() throws Exception {
        FrameworkModel first = framework("first-owner");
        FrameworkModel second = framework("second-owner");
        URL firstUrl = url(first, NetUtils.getAvailablePort());
        try {
            NettyPortUnificationServer original =
                    (NettyPortUnificationServer) PortUnificationExchanger.bind(firstUrl, new DefaultPuHandler());
            assertSocketOpen(original.getLocalAddress());
            PortUnificationExchanger.close(first);
            assertTrue(original.isClosed());
            assertFalse(original.isBound());
            assertThrows(IllegalStateException.class, original::bind);
            assertFalse(PortUnificationExchanger.getServers().containsKey(firstUrl.getAddress()));
            assertSocketClosed(original.getLocalAddress());
            URL secondUrl = firstUrl.setScopeModel(second.defaultApplication().getDefaultModule());
            NettyPortUnificationServer replacement =
                    (NettyPortUnificationServer) PortUnificationExchanger.bind(secondUrl, new DefaultPuHandler());
            assertSame(second, replacement.getUrl().getOrDefaultFrameworkModel());
            assertTrue(replacement.isBound());
            assertFalse(replacement.isClosed());
            PortUnificationExchanger.close(first);
            assertSocketOpen(replacement.getLocalAddress());
            assertSame(replacement, PortUnificationExchanger.getServers().get(secondUrl.getAddress()));
        } finally {
            PortUnificationExchanger.close(first);
            PortUnificationExchanger.close(second);
            first.destroy();
            second.destroy();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedOrUnconfirmedSocketCloseRetainsRealHandleAndOwnershipUntilRetry(boolean falseSuccess) throws Exception {
        FrameworkModel first = framework("failed-close");
        FrameworkModel second = framework("retry-owner");
        URL url = url(first, NetUtils.getAvailablePort());
        NettyPortUnificationServer server =
                (NettyPortUnificationServer) PortUnificationExchanger.bind(url, new DefaultPuHandler());
        io.netty.channel.Channel listener = listener(server);
        AtomicBoolean reject = new AtomicBoolean(true);
        listener.eventLoop()
                .submit(() -> listener.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void close(ChannelHandlerContext context, ChannelPromise promise) {
                        if (reject.get()) {
                            if (falseSuccess) {
                                promise.setSuccess();
                            } else {
                                promise.setFailure(new IOException("injected socket close failure"));
                            }
                        } else {
                            context.close(promise);
                        }
                    }
                }))
                .get(2, TimeUnit.SECONDS);
        try {
            PortUnificationExchanger.close(first);
            assertFalse(server.isClosed());
            assertTrue(server.isClosing());
            assertTrue(server.isBound());
            assertTrue(listener.isOpen());
            assertThrows(IllegalStateException.class, server::bind);
            assertSame(listener, listener(server));
            assertSame(server, PortUnificationExchanger.getServers().get(url.getAddress()));
            assertSocketOpen(server.getLocalAddress());
            assertThrows(IllegalStateException.class, () -> PortUnificationExchanger.bind(url, new DefaultPuHandler()));
            assertThrows(
                    IllegalStateException.class,
                    () -> PortUnificationExchanger.bind(
                            url.setScopeModel(second.defaultApplication().getDefaultModule()), new DefaultPuHandler()));
            reject.set(false);
            PortUnificationExchanger.close(first);
            assertTrue(server.isClosed());
            assertFalse(server.isBound());
            assertTrue(listener.closeFuture().isSuccess());
            assertSame(listener, listener(server));
            assertFalse(PortUnificationExchanger.getServers().containsKey(url.getAddress()));
            assertSocketClosed(server.getLocalAddress());
        } finally {
            reject.set(false);
            PortUnificationExchanger.close(first);
            PortUnificationExchanger.close(second);
            first.destroy();
            second.destroy();
        }
    }

    @Test
    void pendingConcurrentCloseIsBoundedAndDoesNotAwaitOwnBossLoopOrReleaseOwnership() throws Exception {
        FrameworkModel first = framework("pending-close");
        FrameworkModel second = framework("pending-new-owner");
        URL url = url(first, NetUtils.getAvailablePort());
        NettyPortUnificationServer server =
                (NettyPortUnificationServer) PortUnificationExchanger.bind(url, new DefaultPuHandler());
        setShutdownTimeout(server, 25);
        io.netty.channel.Channel listener = listener(server);
        CountDownLatch requested = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        AtomicReference<ChannelHandlerContext> context = new AtomicReference<>();
        AtomicReference<ChannelPromise> promise = new AtomicReference<>();
        listener.eventLoop()
                .submit(() -> listener.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void close(ChannelHandlerContext ctx, ChannelPromise closePromise) {
                        attempts.incrementAndGet();
                        context.set(ctx);
                        promise.set(closePromise);
                        requested.countDown();
                    }
                }))
                .get(2, TimeUnit.SECONDS);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            listener.eventLoop()
                    .submit(() -> {
                        server.close();
                    })
                    .get(1, TimeUnit.SECONDS);
            assertTrue(requested.await(1, TimeUnit.SECONDS));
            java.util.concurrent.Future<?> firstClose = callers.submit(() -> {
                server.close();
            });
            java.util.concurrent.Future<?> secondClose = callers.submit(() -> {
                server.close();
            });
            firstClose.get(1, TimeUnit.SECONDS);
            secondClose.get(1, TimeUnit.SECONDS);
            PortUnificationExchanger.close(first);
            assertEquals(1, attempts.get());
            assertFalse(server.isClosed());
            assertTrue(server.isClosing());
            assertTrue(server.isBound());
            assertSame(listener, listener(server));
            assertSame(server, PortUnificationExchanger.getServers().get(url.getAddress()));
            assertSocketOpen(server.getLocalAddress());
            try (ServerSocket competing = new ServerSocket()) {
                assertThrows(IOException.class, () -> competing.bind(server.getLocalAddress()));
            }
            assertThrows(
                    IllegalStateException.class,
                    () -> PortUnificationExchanger.bind(
                            url.setScopeModel(second.defaultApplication().getDefaultModule()), new DefaultPuHandler()));
            context.get()
                    .executor()
                    .submit(() -> context.get().close(promise.get()))
                    .get(1, TimeUnit.SECONDS);
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertTrue(server.isClosed()));
            assertFalse(server.isBound());
            assertSocketClosed(server.getLocalAddress());
            // The asynchronous listener confirms closure; the exchanger's retry performs ownership removal.
            assertSame(server, PortUnificationExchanger.getServers().get(url.getAddress()));
            PortUnificationExchanger.close(first);
            assertFalse(PortUnificationExchanger.getServers().containsKey(url.getAddress()));
        } finally {
            if (listener.isOpen() && context.get() != null) {
                context.get()
                        .executor()
                        .submit(() -> context.get().close(promise.get()))
                        .get(2, TimeUnit.SECONDS);
            }
            callers.shutdownNow();
            assertTrue(callers.awaitTermination(2, TimeUnit.SECONDS));
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertTrue(server.isClosed()));
            PortUnificationExchanger.close(first);
            PortUnificationExchanger.close(second);
            first.destroy();
            second.destroy();
        }
    }

    @Test
    void closeOnOwnWorkerLoopCompletesWithoutSelfAwait() throws Exception {
        FrameworkModel framework = framework("worker-close");
        NettyPortUnificationServer server = new NettyPortUnificationServer(url(framework, 0), new DefaultPuHandler());
        try (Socket client = new Socket()) {
            client.connect(server.getLocalAddress(), 1000);
            client.setSoTimeout(2000);
            await().untilAsserted(() -> assertEquals(1, server.getChannels().size()));
            NettyChannel accepted =
                    (NettyChannel) server.getChannels().iterator().next();
            accepted.getNioChannel()
                    .eventLoop()
                    .submit(() -> {
                        server.close();
                    })
                    .get(1, TimeUnit.SECONDS);
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertTrue(server.isClosed()));
            assertFalse(server.isBound());
            assertEquals(-1, client.getInputStream().read());
            assertSocketClosed(server.getLocalAddress());
        } finally {
            server.close();
            framework.destroy();
        }
    }

    @Test
    void protocolCleanupFailureDoesNotConfirmCloseAndRetryCompletes() throws Exception {
        FrameworkModel framework = framework("cleanup-retry");
        URL url = url(framework, NetUtils.getAvailablePort());
        NettyPortUnificationServer server =
                (NettyPortUnificationServer) PortUnificationExchanger.bind(url, new DefaultPuHandler());
        WireProtocol protocol = mock(WireProtocol.class);
        doThrow(new IllegalStateException("injected protocol close failure"))
                .doNothing()
                .when(protocol)
                .close();
        server.getProtocols().put("close-failure", protocol);
        try {
            PortUnificationExchanger.close(framework);
            assertFalse(server.isClosed());
            assertTrue(server.isClosing());
            assertFalse(server.isBound());
            assertFalse(listener(server).isOpen());
            assertSocketClosed(server.getLocalAddress());
            assertSame(server, PortUnificationExchanger.getServers().get(url.getAddress()));
            PortUnificationExchanger.close(framework);
            assertTrue(server.isClosed());
            assertFalse(PortUnificationExchanger.getServers().containsKey(url.getAddress()));
        } finally {
            doNothing().when(protocol).close();
            PortUnificationExchanger.close(framework);
            framework.destroy();
        }
    }

    private FrameworkModel framework(String name) {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig(name));
        return framework;
    }

    private URL url(FrameworkModel framework, int port) {
        return URL.valueOf("empty://127.0.0.1:" + port + "?iothreads=1")
                .setScopeModel(framework.defaultApplication().getDefaultModule());
    }

    private io.netty.channel.Channel listener(NettyPortUnificationServer server) throws Exception {
        Field field = NettyPortUnificationServer.class.getDeclaredField("channel");
        field.setAccessible(true);
        return (io.netty.channel.Channel) field.get(server);
    }

    private void setShutdownTimeout(NettyPortUnificationServer server, int timeout) throws Exception {
        Field field = NettyPortUnificationServer.class.getDeclaredField("serverShutdownTimeoutMills");
        field.setAccessible(true);
        field.setInt(server, timeout);
    }

    private void assertSocketOpen(InetSocketAddress address) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(address, 1000);
            assertTrue(socket.isConnected());
        }
    }

    private void assertSocketClosed(InetSocketAddress address) {
        assertThrows(IOException.class, () -> assertSocketOpen(address));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = {true, false})
    void testKeepAliveOnAcceptedChannels(Boolean keepAlive) throws Throwable {
        FrameworkModel frameworkModel = new FrameworkModel();
        try {
            ApplicationModel applicationModel = frameworkModel.newApplication();
            applicationModel.getApplicationConfigManager().setApplication(new ApplicationConfig("provider-app"));
            ProtocolConfig protocolConfig = new ProtocolConfig();
            protocolConfig.setKeepAlive(keepAlive);
            Map<String, String> parameters = new HashMap<>();
            AbstractConfig.appendParameters(parameters, protocolConfig);
            URL url = URL.valueOf("empty://127.0.0.1:0")
                    .addParameters(parameters)
                    .setScopeModel(applicationModel.getDefaultModule());
            NettyPortUnificationServer server = new NettyPortUnificationServer(url, new DefaultPuHandler());
            try {
                server.bind();
                try (Socket client = new Socket()) {
                    client.connect(new InetSocketAddress(
                            "127.0.0.1", server.getLocalAddress().getPort()));
                    await().untilAsserted(() ->
                            Assertions.assertEquals(1, server.getChannels().size()));
                    NettyChannel channel =
                            (NettyChannel) server.getChannels().iterator().next();
                    SocketChannel socketChannel = (SocketChannel) channel.getNioChannel();
                    Assertions.assertEquals(
                            Boolean.TRUE.equals(keepAlive),
                            socketChannel.config().isKeepAlive());
                }
            } finally {
                server.close();
            }
        } finally {
            frameworkModel.destroy();
        }
    }
}

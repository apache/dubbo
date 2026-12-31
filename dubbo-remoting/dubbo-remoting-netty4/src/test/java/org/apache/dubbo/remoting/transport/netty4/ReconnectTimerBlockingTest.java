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
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.remoting.Constants;
import org.apache.dubbo.remoting.RemotingException;
import org.apache.dubbo.remoting.exchange.support.header.HeaderExchangeClient;
import org.apache.dubbo.remoting.exchange.support.header.HeartbeatHandler;
import org.apache.dubbo.remoting.transport.ChannelHandlerAdapter;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.AttributeKey;
import io.netty.util.DefaultAttributeMap;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReconnectTimerBlockingTest {
    private final FrameworkModel framework = new FrameworkModel();
    private final ApplicationModel application = framework.newApplication();

    @BeforeEach
    void setup() {
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("timer-reconnect-test"));
    }

    @AfterEach
    void tearDown() {
        framework.destroy();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 80})
    void pendingConnectShouldNotBlockOtherClients(int count) throws Exception {
        List<TestClient> slow = new ArrayList<>();
        try {
            for (int i = 0; i < count; i++) {
                slow.add(new TestClient(20000, true));
            }
            await().atMost(6, SECONDS).until(() -> slow.stream().allMatch(c -> c.started.getCount() == 0));
            // Wait for all slow connects to start so the test does not depend on bucket ordering.
            try (TestClient fast = new TestClient(10000, true)) {
                fast.first.setSuccess();
                await().atMost(3, SECONDS).until(fast.client::isConnected);
                for (TestClient c : slow) {
                    assertFalse(c.first.isDone());
                    assertEquals(1, c.calls.get());
                }
            }
        } finally {
            slow.forEach(c -> c.first.cancel(false));
            slow.forEach(TestClient::close);
        }
    }

    @Test
    void skipPendingAndConnectedClientsAndRetryAfterFailure() throws Exception {
        try (TestClient c = new TestClient(10000, false)) {
            c.transport.reconnectOnTimer();
            c.transport.reconnectOnTimer();
            assertEquals(1, c.calls.get());
            c.first.setFailure(new IOException("offline"));

            ChannelPromise retry = c.nextResult().setSuccess();
            c.transport.reconnectOnTimer();
            c.transport.reconnectOnTimer();
            assertEquals(2, c.calls.get());
            assertSame(retry.channel(), c.transport.getNettyChannel());
        }
    }

    @Test
    void replaceOnlyAReadIdleConnection() throws Exception {
        try (TestClient c = new TestClient(10000, false)) {
            c.first.setSuccess();
            c.client.reconnect();
            c.client.setAttribute(HeartbeatHandler.KEY_READ_TIMESTAMP, System.currentTimeMillis());
            c.transport.reconnectOnTimer();
            assertEquals(1, c.calls.get());

            c.client.setAttribute(HeartbeatHandler.KEY_READ_TIMESTAMP, System.currentTimeMillis() - 60000);
            ChannelPromise retry = c.nextResult().setSuccess();
            c.transport.reconnectOnTimer();
            verify(c.first.channel()).close();
            assertSame(retry.channel(), c.transport.getNettyChannel());
        }
    }

    @Test
    void timeoutClosesUncancellableConnectAndIgnoresLateSuccess() throws Exception {
        try (TestClient c = new TestClient(200, false)) {
            c.first.setUncancellable();
            c.transport.reconnectOnTimer();
            verify(c.first.channel(), timeout(2000)).close();

            ChannelPromise retry = c.nextResult();
            c.transport.reconnectOnTimer();
            c.first.setSuccess();
            assertFalse(c.client.isConnected());
            retry.setSuccess();
            assertSame(retry.channel(), c.transport.getNettyChannel());
        }
    }

    @Test
    void timerDoesNotWaitForSynchronousConnectLock() throws Exception {
        try (TestClient c = new TestClient(10000, false)) {
            FutureTask<Void> sync = new FutureTask<>(() -> {
                c.client.reconnect();
                return null;
            });
            new Thread(sync, "sync-reconnect").start();
            try {
                assertTrue(c.started.await(3, SECONDS));
                assertTimeoutPreemptively(Duration.ofSeconds(1), c.transport::reconnectOnTimer);
                assertEquals(1, c.calls.get());
                assertFalse(sync.isDone());
            } finally {
                c.first.trySuccess();
                sync.get(3, SECONDS);
            }
            assertTrue(c.client.isConnected());
        }
    }

    @Test
    void lateSuccessCannotReplaceSynchronousConnection() throws Exception {
        try (TestClient c = new TestClient(10000, false)) {
            c.first.setUncancellable();
            c.transport.reconnectOnTimer();
            ChannelPromise sync = c.nextResult().setSuccess();
            c.client.reconnect();
            verify(c.first.channel()).close();
            c.first.setSuccess();
            assertSame(sync.channel(), c.transport.getNettyChannel());
        }
    }

    @Test
    void sendReconnectStillReportsSynchronousFailure() throws Exception {
        try (TestClient c = new TestClient(10000, false)) {
            c.transport.reconnectOnTimer();
            IOException failure = new IOException("send reconnect failed");
            c.nextResult().setFailure(failure);
            RemotingException error = assertThrows(RemotingException.class, () -> c.transport.send("request", false));
            assertSame(failure, error.getCause());
            verify(c.first.channel()).close();
        }
    }

    @Test
    void waitForTlsBeforePublishingChannel() throws Exception {
        try (TestClient c = new TestClient(10000, false)) {
            DefaultPromise<Channel> tls = handshake(c.first);
            c.transport.reconnectOnTimer();
            c.first.setSuccess();
            assertFalse(c.client.isConnected());
            c.transport.reconnectOnTimer();
            assertEquals(1, c.calls.get());
            tls.setSuccess(c.first.channel());
            assertTrue(c.client.isConnected());
        }
    }

    @Test
    void failedHandshakeReleasesAttempt() throws Exception {
        try (TestClient c = new TestClient(10000, false)) {
            DefaultPromise<Channel> tls = handshake(c.first);
            c.transport.reconnectOnTimer();
            c.first.setSuccess();
            tls.setFailure(new IOException("handshake failed"));
            verify(c.first.channel()).close();
            assertFalse(c.client.isConnected());
            ChannelPromise retry = c.nextResult().setSuccess();
            c.transport.reconnectOnTimer();
            assertSame(retry.channel(), c.transport.getNettyChannel());
        }
    }

    @Test
    void tlsCannotOutliveTheConnectionTimeout() throws Exception {
        try (TestClient c = new TestClient(200, false)) {
            DefaultPromise<Channel> tls = handshake(c.first);
            c.transport.reconnectOnTimer();
            c.first.setSuccess();
            verify(c.first.channel(), timeout(2000)).close();
            tls.setSuccess(c.first.channel());
            assertFalse(c.client.isConnected());
        }
    }

    @Test
    void ipv6FailureFallsBackToTheConfiguredAddress() throws Exception {
        try (MockedStatic<NetUtils> net = mockStatic(NetUtils.class, CALLS_REAL_METHODS)) {
            net.when(NetUtils::getLocalHostV6).thenReturn(null);
            try (TestClient c = new TestClient(10000, false, "::1")) {
                net.when(NetUtils::getLocalHostV6).thenReturn("::1");
                ChannelPromise fallback = c.nextResult().setSuccess();
                c.transport.reconnectOnTimer();
                c.first.setFailure(new IOException("IPv6 unavailable"));
                assertEquals(new InetSocketAddress("::1", 20880), c.addresses.get(0));
                assertEquals(c.transport.getConnectAddress(), c.addresses.get(1));
                assertSame(fallback.channel(), c.transport.getNettyChannel());
            }
        }
    }

    @Test
    void startCloseSkipsNewAttemptsButAllowsAnInFlightConnectionToFinish() throws Exception {
        try (TestClient c = new TestClient(10000, false)) {
            c.beforeConnectReturns = c.client::startClose;
            c.transport.reconnectOnTimer();
            c.first.setSuccess();
            assertTrue(c.client.isConnected());
            c.transport.disconnect();
            c.transport.reconnectOnTimer();
            assertEquals(1, c.calls.get());
        }
    }

    @Test
    void finalCloseCannotBeUndoneByALateHandshake() throws Exception {
        try (TestClient c = new TestClient(10000, false)) {
            DefaultPromise<Channel> tls = handshake(c.first);
            c.transport.reconnectOnTimer();
            c.first.setSuccess();
            c.client.close();
            verify(c.first.channel()).close();
            tls.setSuccess(c.first.channel());
            c.transport.reconnectOnTimer();
            assertEquals(1, c.calls.get());
            assertFalse(c.client.isConnected());
        }
    }

    @Test
    void finalCloseDuringSubmissionDiscardsTheConnection() throws Exception {
        try (TestClient c = new TestClient(10000, false)) {
            c.beforeConnectReturns = c.client::close;
            c.transport.reconnectOnTimer();
            verify(c.first.channel()).close();
            assertFalse(c.client.isConnected());
        }
    }

    private static DefaultPromise<Channel> handshake(ChannelPromise tcp) {
        DefaultPromise<Channel> tls = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
        SslHandler handler = mock(SslHandler.class);
        when(handler.handshakeFuture()).thenReturn(tls);
        when(tcp.channel().pipeline().get(SslHandler.class)).thenReturn(handler);
        return tls;
    }

    private final class TestClient implements AutoCloseable {
        final CountDownLatch started = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final List<ChannelPromise> results = new ArrayList<>();
        final List<SocketAddress> addresses = new ArrayList<>();
        final ChannelPromise first = nextResult();
        final NettyClient transport;
        final HeaderExchangeClient client;
        Runnable beforeConnectReturns = () -> {};

        TestClient(int timeout, boolean startTimer) throws Exception {
            this(timeout, startTimer, null);
        }

        TestClient(int timeout, boolean startTimer, String ipv6) throws Exception {
            URL url = URL.valueOf("exchange://127.0.0.1:20880/test?check=false&heartbeat=100")
                    .addParameter(Constants.LEAST_RECONNECT_DURATION_KEY, 1)
                    .addParameter("connect.timeout", timeout)
                    .setScopeModel(application);
            if (ipv6 != null) {
                url = url.addParameter(CommonConstants.IPV6_KEY, ipv6);
            }
            Bootstrap bootstrap = mock(Bootstrap.class);
            ChannelPromise initial = new DefaultChannelPromise(mock(Channel.class), ImmediateEventExecutor.INSTANCE);
            when(bootstrap.connect(any(SocketAddress.class)))
                    .thenReturn(initial.setFailure(new IOException("offline")))
                    .thenAnswer(call -> {
                        addresses.add(call.getArgument(0));
                        ChannelPromise result = results.get(calls.getAndIncrement());
                        started.countDown();
                        beforeConnectReturns.run();
                        return result;
                    });

            transport = new NettyClient(url, new ChannelHandlerAdapter()) {
                @Override
                protected void doOpen() throws Exception {
                    Field field = NettyClient.class.getDeclaredField("bootstrap");
                    field.setAccessible(true);
                    field.set(this, bootstrap);
                }
            };
            client = new HeaderExchangeClient(transport, startTimer);
        }

        ChannelPromise nextResult() {
            Channel channel = mock(Channel.class);
            DefaultAttributeMap attributes = new DefaultAttributeMap();
            when(channel.attr(any(AttributeKey.class))).thenAnswer(call -> attributes.attr(call.getArgument(0)));
            when(channel.pipeline()).thenReturn(mock(ChannelPipeline.class));
            when(channel.localAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 20000));
            when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 20880));
            ChannelPromise result = new DefaultChannelPromise(channel, ImmediateEventExecutor.INSTANCE);
            when(channel.isOpen()).thenReturn(true);
            when(channel.isActive()).thenAnswer(call -> result.isSuccess());
            results.add(result);
            return result;
        }

        @Override
        public void close() {
            client.close();
            for (ChannelPromise result : results) {
                result.cancel(false);
                NettyChannel.removeChannel(result.channel());
            }
        }
    }
}

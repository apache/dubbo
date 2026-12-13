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
package org.apache.dubbo.remoting.http12.netty4.h2;

import org.apache.dubbo.remoting.http12.h2.Http2ChannelDelegate;

import java.nio.channels.ClosedChannelException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2Connection;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2FrameStream;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class NettyH2StreamChannelTest {
    @Test
    void workerCallbackRunsOnRealStreamEventLoopThroughDelegate() throws Exception {
        try (RealStream fixture = new RealStream()) {
            ExecutorService worker = Executors.newSingleThreadExecutor();
            try {
                AtomicReference<Thread> submittingThread = new AtomicReference<>();
                AtomicReference<Thread> callbackThread = new AtomicReference<>();
                Http2ChannelDelegate delegate = new Http2ChannelDelegate(fixture.transport);
                worker.submit(() -> {
                            submittingThread.set(Thread.currentThread());
                            return delegate.execute(() -> {
                                assertTrue(fixture.stream.eventLoop().inEventLoop());
                                callbackThread.set(Thread.currentThread());
                            });
                        })
                        .get(5, TimeUnit.SECONDS)
                        .get(5, TimeUnit.SECONDS);
                assertNotSame(submittingThread.get(), callbackThread.get());
                assertSame(
                        fixture.stream.eventLoop().submit(Thread::currentThread).get(), callbackThread.get());
            } finally {
                worker.shutdownNow();
                assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void closeBeforeQueuedTaskStartsFailsWithoutRunningCallback() throws Exception {
        try (RealStream fixture = new RealStream()) {
            CountDownLatch blocked = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            fixture.stream.eventLoop().execute(() -> {
                blocked.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            });
            assertTrue(blocked.await(5, TimeUnit.SECONDS));
            AtomicBoolean ran = new AtomicBoolean();
            CompletableFuture<Void> result;
            try {
                fixture.stream.close(); // Queued ahead of the callback on the same real event loop.
                result = fixture.transport.execute(() -> ran.set(true));
            } finally {
                release.countDown();
            }
            assertInstanceOf(
                    ClosedChannelException.class,
                    assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS))
                            .getCause());
            assertFalse(ran.get());
            assertInstanceOf(
                    ClosedChannelException.class,
                    assertThrows(ExecutionException.class, () -> fixture.transport
                                    .execute(() -> ran.set(true))
                                    .get(5, TimeUnit.SECONDS))
                            .getCause());
            assertFalse(ran.get());
        }
    }

    @Test
    void callbackFailureIsObservableAndDoesNotBreakEventLoop() throws Exception {
        try (RealStream fixture = new RealStream()) {
            RuntimeException failure = new IllegalStateException("callback failed");
            assertSame(
                    failure,
                    assertThrows(ExecutionException.class, () -> fixture.transport
                                    .execute(() -> {
                                        throw failure;
                                    })
                                    .get(5, TimeUnit.SECONDS))
                            .getCause());
            fixture.transport
                    .execute(() -> assertTrue(fixture.stream.eventLoop().inEventLoop()))
                    .get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void queuedCallbackFailsClosedWhenRealEventLoopShutsDown() throws Exception {
        EventLoopGroup group = new DefaultEventLoopGroup(1);
        EventLoop loop = group.next();
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            loop.execute(() -> {
                blocked.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            });
            assertTrue(blocked.await(5, TimeUnit.SECONDS));
            Http2StreamChannel channel = mock(Http2StreamChannel.class);
            when(channel.isActive()).thenReturn(true);
            when(channel.eventLoop()).thenReturn(loop);
            NettyH2StreamChannel transport = new NettyH2StreamChannel(channel, null, null);
            AtomicBoolean ran = new AtomicBoolean();
            CompletableFuture<Void> result = transport.execute(() -> ran.set(true));
            group.shutdownGracefully(0, 5, TimeUnit.SECONDS);
            release.countDown();
            assertInstanceOf(
                    RejectedExecutionException.class,
                    assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS))
                            .getCause());
            assertFalse(ran.get());
        } finally {
            release.countDown();
            group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    void rejectedEventLoopNeverFallsBackToCaller() throws Exception {
        Http2StreamChannel channel = mock(Http2StreamChannel.class);
        EventLoop loop = mock(EventLoop.class);
        when(channel.isActive()).thenReturn(true);
        when(channel.eventLoop()).thenReturn(loop);
        RejectedExecutionException rejection = new RejectedExecutionException("stopped");
        doThrow(rejection).when(loop).execute(any(Runnable.class));
        AtomicBoolean ran = new AtomicBoolean();
        NettyH2StreamChannel transport = new NettyH2StreamChannel(channel, null, null);
        assertSame(
                rejection,
                assertThrows(
                                ExecutionException.class,
                                () -> transport.execute(() -> ran.set(true)).get(5, TimeUnit.SECONDS))
                        .getCause());
        assertFalse(ran.get());
        when(loop.isShuttingDown()).thenReturn(true);
        assertInstanceOf(
                RejectedExecutionException.class,
                assertThrows(
                                ExecutionException.class,
                                () -> transport.execute(() -> ran.set(true)).get(5, TimeUnit.SECONDS))
                        .getCause());
        verify(loop, times(1)).execute(any(Runnable.class));
        assertFalse(ran.get());
    }

    private static final class RealStream implements AutoCloseable {
        private final EventLoopGroup group = new DefaultEventLoopGroup(1);
        private final Channel server;
        private final Channel parent;
        private final Http2StreamChannel stream;
        private final NettyH2StreamChannel transport;

        RealStream() throws Exception {
            ChannelInitializer<LocalChannel> initializer = new ChannelInitializer<LocalChannel>() {
                @Override
                protected void initChannel(LocalChannel channel) {
                    channel.pipeline()
                            .addLast(Http2FrameCodecBuilder.forServer().build());
                    channel.pipeline().addLast(new Http2MultiplexHandler(new ChannelInitializer<Http2StreamChannel>() {
                        @Override
                        protected void initChannel(Http2StreamChannel child) {
                            child.pipeline().addLast(new ChannelInboundHandlerAdapter());
                        }
                    }));
                }
            };
            server = new ServerBootstrap()
                    .group(group)
                    .channel(LocalServerChannel.class)
                    .childHandler(initializer)
                    .bind(new LocalAddress("execute-" + java.util.UUID.randomUUID()))
                    .sync()
                    .channel();
            parent = new Bootstrap()
                    .group(group)
                    .channel(LocalChannel.class)
                    .handler(new ChannelInitializer<LocalChannel>() {
                        @Override
                        protected void initChannel(LocalChannel channel) {
                            channel.pipeline()
                                    .addLast(Http2FrameCodecBuilder.forClient().build());
                            channel.pipeline()
                                    .addLast(new Http2MultiplexHandler(new ChannelInitializer<Http2StreamChannel>() {
                                        @Override
                                        protected void initChannel(Http2StreamChannel child) {}
                                    }));
                        }
                    })
                    .connect(server.localAddress())
                    .sync()
                    .channel();
            stream = new Http2StreamChannelBootstrap(parent).open().sync().getNow();
            stream.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()
                            .method("POST")
                            .scheme("http")
                            .authority("localhost")
                            .path("/execute")))
                    .sync();
            assertTrue(stream.stream().id() > 0);
            transport = new NettyH2StreamChannel(stream, null, null);
        }

        @Override
        public void close() throws Exception {
            stream.close().sync();
            parent.close().sync();
            server.close().sync();
            group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    void streamLookupAndFlowControlRunTogetherOnEventLoop() throws Exception {
        verifyDeferredConsumption(false);
    }

    @Test
    void retiredStreamIsLookedUpAfterQueuedCallbackStarts() throws Exception {
        verifyDeferredConsumption(true);
    }

    private static void verifyDeferredConsumption(boolean retired) throws Exception {
        Http2Connection connection = mock(Http2Connection.class, RETURNS_DEEP_STUBS);
        Http2StreamChannel channel = mock(Http2StreamChannel.class);
        Http2FrameStream frameStream = mock(Http2FrameStream.class);
        EventLoop loop = mock(EventLoop.class);
        Http2Stream stream = mock(Http2Stream.class);
        when(channel.stream()).thenReturn(frameStream);
        when(frameStream.id()).thenReturn(3);
        when(channel.eventLoop()).thenReturn(loop);
        when(connection.stream(3)).thenReturn(stream);
        AtomicReference<Runnable> pending = new AtomicReference<>();
        doAnswer(call -> {
                    pending.set(call.getArgument(0));
                    return null;
                })
                .when(loop)
                .execute(any(Runnable.class));
        NettyH2StreamChannel transport = new NettyH2StreamChannel(channel, null, connection);
        transport.consumeBytes(10);
        verify(connection, never()).stream(3);
        assertNotNull(pending.get());
        if (retired) {
            when(connection.stream(3)).thenReturn(null);
        }
        pending.get().run();
        verify(connection).stream(3);
        verify(connection.local().flowController(), retired ? never() : times(1))
                .consumeBytes(stream, 10);
    }
}

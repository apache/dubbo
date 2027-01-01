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
import org.apache.dubbo.common.url.component.ServiceConfigURL;
import org.apache.dubbo.remoting.ChannelHandler;
import org.apache.dubbo.remoting.Codec2;
import org.apache.dubbo.remoting.RemotingException;
import org.apache.dubbo.remoting.buffer.ChannelBuffer;
import org.apache.dubbo.remoting.exchange.Request;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.IllegalReferenceCountException;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.AbstractEventExecutor;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GenericFutureListener;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

class NettyChannelTest {
    private Channel channel = Mockito.mock(Channel.class);
    private URL url = new ServiceConfigURL("dubbo", "127.0.0.1", 8080);
    private ChannelHandler channelHandler = Mockito.mock(ChannelHandler.class);

    @Test
    void test() throws Exception {
        Channel channel = Mockito.mock(Channel.class);
        Mockito.when(channel.isActive()).thenReturn(true);
        URL url = URL.valueOf("test://127.0.0.1/test");
        ChannelHandler channelHandler = Mockito.mock(ChannelHandler.class);
        NettyChannel nettyChannel = NettyChannel.getOrAddChannel(channel, url, channelHandler);

        Assertions.assertEquals(nettyChannel.getChannelHandler(), channelHandler);
        Assertions.assertTrue(nettyChannel.isActive());

        NettyChannel.removeChannel(channel);
        Assertions.assertFalse(nettyChannel.isActive());

        nettyChannel = NettyChannel.getOrAddChannel(channel, url, channelHandler);
        Mockito.when(channel.isActive()).thenReturn(false);
        NettyChannel.removeChannelIfDisconnected(channel);
        Assertions.assertFalse(nettyChannel.isActive());

        nettyChannel = NettyChannel.getOrAddChannel(channel, url, channelHandler);
        Assertions.assertFalse(nettyChannel.isConnected());

        nettyChannel = NettyChannel.getOrAddChannel(channel, url, channelHandler);
        nettyChannel.markActive(true);
        Assertions.assertTrue(nettyChannel.isActive());
    }

    @Test
    void testAddress() {
        NettyChannel nettyChannel = NettyChannel.getOrAddChannel(channel, url, channelHandler);
        InetSocketAddress localAddress = InetSocketAddress.createUnresolved("127.0.0.1", 8888);
        InetSocketAddress remoteAddress = InetSocketAddress.createUnresolved("127.0.0.1", 9999);
        Mockito.when(channel.localAddress()).thenReturn(localAddress);
        Mockito.when(channel.remoteAddress()).thenReturn(remoteAddress);
        Assertions.assertEquals(nettyChannel.getLocalAddress(), localAddress);
        Assertions.assertEquals(nettyChannel.getRemoteAddress(), remoteAddress);
    }

    @Test
    void testSend() throws Exception {
        Mockito.when(channel.eventLoop()).thenReturn(Mockito.mock(EventLoop.class));
        Mockito.when(channel.alloc()).thenReturn(PooledByteBufAllocator.DEFAULT);
        NettyChannel nettyChannel = NettyChannel.getOrAddChannel(channel, url, channelHandler);
        ChannelPromise future = Mockito.mock(ChannelPromise.class);
        Mockito.when(future.await(1000)).thenReturn(true);
        Mockito.when(future.cause()).thenReturn(null);
        Mockito.when(channel.writeAndFlush(Mockito.any())).thenReturn(future);
        Mockito.when(channel.newPromise()).thenReturn(future);
        Mockito.when(future.addListener(Mockito.any())).thenReturn(future);
        nettyChannel.send("msg", true);

        NettyChannel finalNettyChannel = nettyChannel;
        Exception exception = Mockito.mock(Exception.class);
        Mockito.when(exception.getMessage()).thenReturn("future cause");
        Mockito.when(future.cause()).thenReturn(exception);
        Assertions.assertThrows(
                RemotingException.class,
                () -> {
                    finalNettyChannel.send("msg", true);
                },
                "future cause");

        Mockito.when(future.await(1000)).thenReturn(false);
        Mockito.when(future.cause()).thenReturn(null);
        Assertions.assertThrows(
                RemotingException.class,
                () -> {
                    finalNettyChannel.send("msg", true);
                },
                "in timeout(1000ms) limit");

        ChannelPromise channelPromise = Mockito.mock(ChannelPromise.class);
        Mockito.when(channel.newPromise()).thenReturn(channelPromise);
        Mockito.when(channelPromise.await(1000)).thenReturn(true);
        Mockito.when(channelPromise.cause()).thenReturn(null);
        Mockito.when(channelPromise.addListener(Mockito.any())).thenReturn(channelPromise);
        finalNettyChannel.send("msg", true);
        ArgumentCaptor<GenericFutureListener> listenerArgumentCaptor =
                ArgumentCaptor.forClass(GenericFutureListener.class);
        Mockito.verify(channelPromise, Mockito.times(1)).addListener(listenerArgumentCaptor.capture());
    }

    /**
     * A real {@link DefaultChannelPromise} that counts down a latch the moment the caller enters
     * {@link #await(long)}. Used to deterministically observe that the sending thread has reached
     * the {@code future.await(timeout)} phase in {@link NettyChannel#send(Object, boolean)}.
     */
    private static final class AwaitSignalingPromise extends DefaultChannelPromise {
        private final CountDownLatch awaitEntered;

        AwaitSignalingPromise(Channel channel, EventExecutor executor, CountDownLatch awaitEntered) {
            super(channel, executor);
            this.awaitEntered = awaitEntered;
        }

        @Override
        public boolean await(long timeoutMillis) throws InterruptedException {
            awaitEntered.countDown();
            return super.await(timeoutMillis);
        }
    }

    /**
     * An executor that reports {@code inEventLoop == true} only for the given thread. This keeps
     * listener notifications inline (EmbeddedChannel asserts synchronous registration) while the
     * sender thread can still block in {@code await()} (EmbeddedEventLoop.inEventLoop() is always
     * true, which would otherwise make {@code DefaultPromise.checkDeadLock()} throw
     * {@code BlockingOperationException}).
     */
    private static EventExecutor inlineOnTestThreadExecutor(Thread testThread) {
        return new AbstractEventExecutor() {
            @Override
            public boolean inEventLoop(Thread thread) {
                return thread == testThread;
            }

            @Override
            public void execute(Runnable command) {
                // fallback used only when notifying listeners from foreign threads
                GlobalEventExecutor.INSTANCE.execute(command);
            }

            @SuppressWarnings("deprecation")
            @Override
            public void shutdown() {
                // no-op test executor, never shut down
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public Future<?> terminationFuture() {
                return GlobalEventExecutor.INSTANCE.terminationFuture();
            }

            @SuppressWarnings("deprecation")
            @Override
            public Future<?> shutdownGracefully(long quietPeriod, long timeout, TimeUnit unit) {
                return GlobalEventExecutor.INSTANCE.terminationFuture();
            }

            @Override
            public boolean isShuttingDown() {
                return false;
            }
        };
    }

    /**
     * Regression guard for the ownership race in {@link NettyChannel#send(Object, boolean)}
     * (apache/dubbo issue #16980), asserting the FIXED behavior.
     *
     * <p>Timeline (default configuration, i.e. {@code encode.in.io=false}):
     * <ol>
     *   <li>The calling thread allocates a ByteBuf and encodes the message into it (refCnt == 1).</li>
     *   <li>The buffer is handed over to the asynchronous write queue; from that point on it is
     *       exclusively owned by the queue / EventLoop / netty write pipeline, which will release
     *       it when the write completes.</li>
     *   <li>The calling thread blocks in {@code future.await(timeout)}. If it is interrupted here,
     *       {@code await} throws {@link InterruptedException} and the catch branch of
     *       {@code send()} must NOT release the buffer - ownership has already been transferred
     *       to the write queue.</li>
     *   <li>When the EventLoop later executes the pending flush, the write path must be able to
     *       release the still-intact buffer exactly once, without any
     *       {@link IllegalReferenceCountException}.</li>
     * </ol>
     *
     * <p>Deterministic timing control (no Thread.sleep based racing):
     * <ul>
     *   <li>The {@link EventLoop} is a mock whose {@code execute(Runnable)} captures the flush
     *       task instead of running it, so the buffer stays in the queue but is never flushed.</li>
     *   <li>The enqueue promise is a real {@link DefaultChannelPromise} subclass that signals when
     *       the sender enters {@code await()}, so we know the interruption can only happen while
     *       the sender is blocked in the await phase.</li>
     *   <li>{@code channel.writeAndFlush(...)} is answered by a test double that mimics the netty
     *       pipeline contract "the pipeline releases the outbound message when the write
     *       completes" by calling {@link ReferenceCountUtil#release(Object)}.</li>
     * </ul>
     */
    @Test
    void testSendInterruptDuringAwaitAfterEnqueueDoesNotReleaseQueuedByteBuf() throws Exception {
        // default configuration: encode in the calling thread (encode.in.io=false)
        URL url = URL.valueOf("test://127.0.0.1:9000?encode.in.io=false&timeout=60000");

        // --- 1. mock netty Channel with real behaviors where it matters -------------------------
        Channel channel = Mockito.mock(Channel.class);
        Mockito.when(channel.isActive()).thenReturn(true);
        Mockito.when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 9000));
        Mockito.when(channel.localAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 7000));

        // allocator mock hands out a REAL ByteBuf and remembers it, so the test can observe refCnt
        AtomicReference<ByteBuf> encodedBuf = new AtomicReference<>();
        ByteBufAllocator allocator = Mockito.mock(ByteBufAllocator.class);
        Mockito.when(allocator.buffer()).thenAnswer(invocation -> {
            ByteBuf buf = UnpooledByteBufAllocator.DEFAULT.buffer();
            encodedBuf.set(buf);
            return buf;
        });
        Mockito.when(channel.alloc()).thenReturn(allocator);

        // EventLoop mock: capture the flush task submitted by the write queue but never run it.
        // This freezes the write queue in the exact state required by the bug:
        // "ByteBuf already enqueued, flush not yet executed".
        EventLoop eventLoop = Mockito.mock(EventLoop.class);
        AtomicReference<Runnable> pendingFlushTask = new AtomicReference<>();
        Mockito.doAnswer(invocation -> {
                    pendingFlushTask.compareAndSet(null, invocation.getArgument(0));
                    return null;
                })
                .when(eventLoop)
                .execute(Mockito.any(Runnable.class));
        Mockito.when(channel.eventLoop()).thenReturn(eventLoop);

        // real enqueue promise that signals when the sender enters future.await()
        CountDownLatch awaitEntered = new CountDownLatch(1);
        Mockito.when(channel.newPromise())
                .thenAnswer(
                        invocation -> new AwaitSignalingPromise(channel, GlobalEventExecutor.INSTANCE, awaitEntered));

        // test double for the netty write pipeline: mimics the "release message on write
        // completion" contract of the pipeline (success or failure, netty releases the message)
        AtomicReference<Throwable> writeReleaseError = new AtomicReference<>();
        Mockito.when(channel.writeAndFlush(Mockito.any())).thenAnswer(invocation -> {
            Object msg = invocation.getArgument(0);
            try {
                ReferenceCountUtil.release(msg);
            } catch (Throwable t) {
                writeReleaseError.compareAndSet(null, t);
            }
            return new DefaultChannelPromise(channel, GlobalEventExecutor.INSTANCE);
        });

        // --- 2. build the NettyChannel with a fake codec that really fills the ByteBuf --------
        NettyChannel nettyChannel = NettyChannel.getOrAddChannel(channel, url, channelHandler);
        Codec2 codec = Mockito.mock(Codec2.class);
        Mockito.doAnswer(invocation -> {
                    ChannelBuffer buffer = invocation.getArgument(1);
                    buffer.writeBytes(new byte[16]);
                    return null;
                })
                .when(codec)
                .encode(Mockito.any(), Mockito.any(), Mockito.any());
        nettyChannel.setCodec(codec);

        // --- 3. send(message, true) on a separate thread and interrupt it inside await() ------
        AtomicReference<Throwable> sendError = new AtomicReference<>();
        Thread sender = new Thread(
                () -> {
                    try {
                        nettyChannel.send(new Request(), true);
                    } catch (Throwable t) {
                        sendError.set(t);
                    }
                },
                "netty-channel-test-sender");
        sender.start();

        // deterministic: wait until the sender is really inside future.await(timeout)
        Assertions.assertTrue(
                awaitEntered.await(10, TimeUnit.SECONDS), "sender thread did not enter future.await() within 10s");
        Assertions.assertNotNull(encodedBuf.get(), "ByteBuf must have been allocated by send()");
        Assertions.assertNotNull(
                pendingFlushTask.get(), "flush task must already have been submitted to the EventLoop (enqueue done)");
        Assertions.assertEquals(
                1,
                encodedBuf.get().refCnt(),
                "after enqueue the ByteBuf belongs to the write queue and refCnt must be 1");
        System.out.println("[repro] refCnt before interrupt (flush still pending): "
                + encodedBuf.get().refCnt());

        sender.interrupt();
        sender.join(10_000);
        Assertions.assertFalse(sender.isAlive(), "sender thread did not exit after interruption");

        Assertions.assertTrue(
                sendError.get() instanceof RemotingException,
                "interrupted send must fail with RemotingException, got: " + sendError.get());
        Assertions.assertTrue(
                sendError.get().getCause() instanceof InterruptedException,
                "RemotingException cause must be the InterruptedException from future.await(), got: "
                        + sendError.get().getCause());
        System.out.println("[repro] exception thrown by the interrupted sending thread:");
        sendError.get().printStackTrace(System.out);

        // --- 4. the catch branch must NOT have released the still-queued ByteBuf ---------------
        System.out.println("[repro] refCnt after interrupt (flush still pending): "
                + encodedBuf.get().refCnt());
        Assertions.assertEquals(
                1,
                encodedBuf.get().refCnt(),
                "the catch branch of send() must not release the ByteBuf after ownership was"
                        + " transferred to the write queue (issue #16980 regression)");

        // --- 5. execute the pending flush: the write path releases the buffer exactly once ----
        Runnable flushTask = pendingFlushTask.get();
        flushTask.run();

        Throwable releaseError = writeReleaseError.get();
        System.out.println("[repro] error thrown by write path release: " + releaseError);
        Assertions.assertNull(
                releaseError,
                "the write path must be able to release the still-owned ByteBuf without"
                        + " IllegalReferenceCountException");
        Assertions.assertEquals(
                0,
                encodedBuf.get().refCnt(),
                "ByteBuf must be released exactly once by the write path (no leak, no double release)");
    }

    /**
     * Second-round verification with a REAL Netty pipeline, asserting the FIXED behavior of
     * {@link NettyChannel#send(Object, boolean)} (issue #16980).
     *
     * <p>Unlike {@link #testSendInterruptDuringAwaitAfterEnqueueDoesNotReleaseQueuedByteBuf()},
     * this test does not simulate the netty write path with a Mockito stub. It uses a real
     * {@link EmbeddedChannel} (real pipeline, real {@link ChannelOutboundBuffer}, real write path)
     * and only freezes the timing:
     * <ul>
     *   <li>{@link io.netty.channel.embedded.EmbeddedEventLoop#execute(Runnable)} merely queues the
     *       flush task (bytecode: {@code tasks.add(command)}) and {@code inEventLoop()} always
     *       returns true, so the pending flush only runs when the test calls
     *       {@link EmbeddedChannel#runPendingTasks()} - deterministic freeze/release.</li>
     *   <li>The enqueue promise is a real {@link DefaultChannelPromise} subclass that signals when
     *       the sender enters {@code await()}, so the interruption can only happen while the
     *       sender is blocked in the await phase.</li>
     * </ul>
     *
     * <p>Expected FIXED behavior: after the interrupted {@code send()} the queued ByteBuf is
     * still intact (refCnt == 1); the real pipeline then receives the intact buffer, the real
     * write path succeeds, and the buffer is released exactly once by the write path.
     */
    @Test
    void testSendInterruptKeepsQueuedByteBufIntactForRealNettyPipeline() throws Exception {
        URL url = URL.valueOf("test://127.0.0.1:9000?encode.in.io=false&timeout=60000");

        CountDownLatch awaitEntered = new CountDownLatch(1);
        Queue<ChannelPromise> createdPromises = new ConcurrentLinkedQueue<>();
        AtomicReference<Object> pipelineMsg = new AtomicReference<>();
        AtomicInteger pipelineMsgRefCnt = new AtomicInteger(-1);
        AtomicReference<ByteBuf> encodedBuf = new AtomicReference<>();

        Thread testThread = Thread.currentThread();
        EventExecutor inlineOnTestThreadExecutor = inlineOnTestThreadExecutor(testThread);

        // real netty channel: real pipeline, real ChannelOutboundBuffer, real write path.
        // an outbound handler records what the pipeline actually receives.
        EmbeddedChannel embeddedChannel =
                new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                        if (msg instanceof ByteBuf) {
                            pipelineMsg.compareAndSet(null, msg);
                            pipelineMsgRefCnt.compareAndSet(-1, ((ByteBuf) msg).refCnt());
                            System.out.println("[repro-real] real pipeline write() saw ByteBuf with refCnt="
                                    + ((ByteBuf) msg).refCnt());
                        }
                        ctx.write(msg, promise);
                    }
                }) {
                    // EmbeddedChannel reports EmbeddedSocketAddress which AddressUtils cannot cast
                    // to InetSocketAddress; report normal inet addresses instead.
                    @Override
                    protected SocketAddress remoteAddress0() {
                        return new InetSocketAddress("127.0.0.1", 9000);
                    }

                    @Override
                    protected SocketAddress localAddress0() {
                        return new InetSocketAddress("127.0.0.1", 7000);
                    }

                    @Override
                    public ChannelPromise newPromise() {
                        if (encodedBuf.get() != null) {
                            System.out.println("[repro-real] newPromise() at thread "
                                    + Thread.currentThread().getName() + ", encodedBuf refCnt="
                                    + encodedBuf.get().refCnt());
                        }
                        AwaitSignalingPromise promise =
                                new AwaitSignalingPromise(this, inlineOnTestThreadExecutor, awaitEntered);
                        createdPromises.add(promise);
                        return promise;
                    }

                    @Override
                    protected void doWrite(ChannelOutboundBuffer in) throws Exception {
                        System.out.println("[repro-real] real doWrite() current msg=" + in.current() + " thread="
                                + Thread.currentThread().getName());
                        super.doWrite(in);
                    }

                    @Override
                    protected void doClose() throws Exception {
                        System.out.println("[repro-real] doClose() called at:");
                        new Exception("doClose trace").printStackTrace(System.out);
                        super.doClose();
                    }

                    @Override
                    protected void doShutdownOutput() throws Exception {
                        System.out.println("[repro-real] doShutdownOutput() called at:");
                        new Exception("doShutdownOutput trace").printStackTrace(System.out);
                        super.doShutdownOutput();
                    }
                };

        NettyChannel nettyChannel = NettyChannel.getOrAddChannel(embeddedChannel, url, channelHandler);
        // fake codec really fills the ByteBuf and captures it via the NettyBackedChannelBuffer wrapper
        Codec2 codec = Mockito.mock(Codec2.class);
        Mockito.doAnswer(invocation -> {
                    ChannelBuffer buffer = invocation.getArgument(1);
                    buffer.writeBytes(new byte[16]);
                    Field field = NettyBackedChannelBuffer.class.getDeclaredField("buffer");
                    field.setAccessible(true);
                    encodedBuf.set((ByteBuf) field.get(buffer));
                    return null;
                })
                .when(codec)
                .encode(Mockito.any(), Mockito.any(), Mockito.any());
        nettyChannel.setCodec(codec);

        AtomicReference<Throwable> sendError = new AtomicReference<>();
        Thread sender = new Thread(
                () -> {
                    try {
                        nettyChannel.send(new Request(), true);
                        System.out.println("[repro-real] send() RETURNED NORMALLY, encodedBuf refCnt="
                                + encodedBuf.get().refCnt());
                    } catch (Throwable t) {
                        System.out.println("[repro-real] send() THREW " + t + ", encodedBuf refCnt="
                                + (encodedBuf.get() == null
                                        ? "?"
                                        : encodedBuf.get().refCnt()));
                        t.printStackTrace(System.out);
                        sendError.set(t);
                    }
                },
                "netty-channel-real-pipeline-sender");
        sender.start();

        Assertions.assertTrue(
                awaitEntered.await(10, TimeUnit.SECONDS), "sender thread did not enter future.await() within 10s");
        Assertions.assertNotNull(encodedBuf.get(), "underlying ByteBuf must be captured by the codec");
        System.out.println("[repro-real] channel open=" + embeddedChannel.isOpen() + " active="
                + embeddedChannel.isActive() + " registered=" + embeddedChannel.isRegistered());
        for (ChannelPromise p : createdPromises) {
            System.out.println("[repro-real] promise@" + Integer.toHexString(System.identityHashCode(p)) + " done="
                    + p.isDone() + " cause=" + p.cause());
        }
        Assertions.assertEquals(
                1,
                encodedBuf.get().refCnt(),
                "after enqueue the ByteBuf belongs to the write queue and refCnt must be 1");
        System.out.println("[repro-real] refCnt before interrupt (real flush task pending): "
                + encodedBuf.get().refCnt());

        sender.interrupt();
        sender.join(10_000);
        Assertions.assertFalse(sender.isAlive(), "sender thread did not exit after interruption");
        Assertions.assertTrue(
                sendError.get() instanceof RemotingException,
                "interrupted send must fail with RemotingException, got: " + sendError.get());
        Assertions.assertTrue(
                sendError.get().getCause() instanceof InterruptedException,
                "RemotingException cause must be InterruptedException, got: "
                        + sendError.get().getCause());

        // the catch branch of send() must NOT have released the ByteBuf although the real flush
        // task is still pending inside the real EmbeddedEventLoop task queue
        System.out.println("[repro-real] refCnt after interrupt (real flush task pending): "
                + encodedBuf.get().refCnt());
        Assertions.assertEquals(
                1,
                encodedBuf.get().refCnt(),
                "the catch branch of send() must not release the queued ByteBuf after ownership"
                        + " was transferred to the write queue (issue #16980 regression)");

        // release the frozen flush: the REAL pipeline now receives the intact ByteBuf
        embeddedChannel.runPendingTasks();

        Assertions.assertSame(
                encodedBuf.get(),
                pipelineMsg.get(),
                "the real netty pipeline must have received the exact ByteBuf that send() enqueued");
        Assertions.assertEquals(
                1,
                pipelineMsgRefCnt.get(),
                "the ByteBuf observed by the real pipeline must still be intact (refCnt == 1)");

        // the real write path must have succeeded: no promise may carry a failure cause
        for (ChannelPromise p : createdPromises) {
            System.out.println("[repro-real] promise@" + Integer.toHexString(System.identityHashCode(p)) + " done="
                    + p.isDone() + " cause=" + p.cause());
        }
        for (ChannelPromise p : createdPromises) {
            Assertions.assertNull(
                    p.cause(),
                    "the real write path must succeed for the intact ByteBuf, but promise "
                            + Integer.toHexString(System.identityHashCode(p)) + " failed with: " + p.cause());
        }

        // drain the written message from the embedded channel and verify exactly-once release
        Object written = embeddedChannel.readOutbound();
        Assertions.assertSame(encodedBuf.get(), written, "the written outbound message must be the enqueued ByteBuf");
        Assertions.assertEquals(
                1,
                encodedBuf.get().refCnt(),
                "after the successful write the buffer must still be intact (released by the write path)");
        ReferenceCountUtil.release(written);
        Assertions.assertEquals(0, encodedBuf.get().refCnt(), "ByteBuf must end up fully released (no leak)");

        // cleanup: make sure nothing lingers
        try {
            embeddedChannel.close();
        } catch (Throwable t) {
            System.out.println("[repro-real] cleanup note: " + t);
        }
        Assertions.assertEquals(0, encodedBuf.get().refCnt(), "ByteBuf must remain fully released (no leak)");
    }

    /**
     * Regression guard for issue #16980 with the REAL production outbound encoder
     * ({@link NettyCodecAdapter#getEncoder()}, i.e. the {@code InternalEncoder}
     * {@link io.netty.handler.codec.MessageToByteEncoder} installed by the netty transport).
     *
     * <p>This is the strongest form of the regression test: the write path is not simulated in
     * any way. The pipeline contains the very encoder the transport installs in production, so
     * the buffer release semantics are exactly those of the real runtime: after a successful
     * write the original ByteBuf is released by {@code MessageToByteEncoder}'s {@code finally}
     * block, exactly once.
     *
     * <p>Deterministic timing control (no Thread.sleep based racing):
     * <ul>
     *   <li>{@link io.netty.channel.embedded.EmbeddedEventLoop#execute(Runnable)} merely queues
     *       the flush task, which only runs when the test calls
     *       {@link EmbeddedChannel#runPendingTasks()}.</li>
     *   <li>The enqueue promise is a real {@link DefaultChannelPromise} subclass that signals when
     *       the sender enters {@code await()}, so the interruption can only happen while the
     *       sender is blocked in the await phase.</li>
     * </ul>
     *
     * <p>Expected FIXED behavior: after the interrupted {@code send()} the queued ByteBuf is
     * still intact (refCnt == 1); the real encoder then receives the intact buffer, copies its
     * bytes into a new buffer, releases the original one exactly once, and the write promise
     * completes successfully.
     */
    @Test
    void testSendInterruptUnderRealInternalEncoderReleasesBufferExactlyOnce() throws Exception {
        URL url = URL.valueOf("test://127.0.0.1:9000?encode.in.io=false&timeout=60000");

        CountDownLatch awaitEntered = new CountDownLatch(1);
        Queue<ChannelPromise> createdPromises = new ConcurrentLinkedQueue<>();
        AtomicReference<Object> preEncoderMsg = new AtomicReference<>();
        AtomicInteger preEncoderMsgRefCnt = new AtomicInteger(-1);
        AtomicReference<Object> postEncoderMsg = new AtomicReference<>();
        AtomicReference<ByteBuf> encodedBuf = new AtomicReference<>();
        // capture the JUnit thread ONCE: newPromise() is also invoked from the sender thread,
        // where inlineOnTestThreadExecutor(Thread.currentThread()) would wrongly report
        // inEventLoop == true and make DefaultPromise.checkDeadLock() throw
        // BlockingOperationException instead of honoring the interrupt inside await()
        Thread testThread = Thread.currentThread();

        // fake codec really fills the ByteBuf and captures it via the NettyBackedChannelBuffer
        // wrapper; the same codec instance builds the REAL production encoder for the pipeline
        Codec2 codec = Mockito.mock(Codec2.class);
        Mockito.doAnswer(invocation -> {
                    ChannelBuffer buffer = invocation.getArgument(1);
                    buffer.writeBytes(new byte[16]);
                    Field field = NettyBackedChannelBuffer.class.getDeclaredField("buffer");
                    field.setAccessible(true);
                    encodedBuf.set((ByteBuf) field.get(buffer));
                    return null;
                })
                .when(codec)
                .encode(Mockito.any(), Mockito.any(), Mockito.any());

        // pipeline order (outbound traversal: tail -> post-encoder recorder -> REAL encoder ->
        // pre-encoder recorder -> head):
        // the pre-encoder recorder sees what the encoder RECEIVES (the original ByteBuf);
        // the post-encoder recorder sees what the encoder PRODUCED (the copy).
        io.netty.channel.ChannelHandler realEncoder = new NettyCodecAdapter(codec, url, channelHandler).getEncoder();
        EmbeddedChannel embeddedChannel =
                new EmbeddedChannel(
                        new ChannelOutboundHandlerAdapter() {
                            @Override
                            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
                                    throws Exception {
                                postEncoderMsg.compareAndSet(null, msg);
                                ctx.write(msg, promise);
                            }
                        },
                        realEncoder,
                        new ChannelOutboundHandlerAdapter() {
                            @Override
                            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
                                    throws Exception {
                                if (msg instanceof ByteBuf) {
                                    preEncoderMsg.compareAndSet(null, msg);
                                    preEncoderMsgRefCnt.compareAndSet(-1, ((ByteBuf) msg).refCnt());
                                }
                                ctx.write(msg, promise);
                            }
                        }) {
                    // deterministic allocation and normal inet addresses (EmbeddedSocketAddress would
                    // break AddressUtils remote address casting)
                    @Override
                    public ByteBufAllocator alloc() {
                        return UnpooledByteBufAllocator.DEFAULT;
                    }

                    @Override
                    protected SocketAddress remoteAddress0() {
                        return new InetSocketAddress("127.0.0.1", 9000);
                    }

                    @Override
                    protected SocketAddress localAddress0() {
                        return new InetSocketAddress("127.0.0.1", 7000);
                    }

                    @Override
                    public ChannelPromise newPromise() {
                        AwaitSignalingPromise promise =
                                new AwaitSignalingPromise(this, inlineOnTestThreadExecutor(testThread), awaitEntered);
                        createdPromises.add(promise);
                        return promise;
                    }
                };

        NettyChannel nettyChannel = NettyChannel.getOrAddChannel(embeddedChannel, url, channelHandler);
        nettyChannel.setCodec(codec);

        // send(message, true) on a separate thread and interrupt it inside await()
        AtomicReference<Throwable> sendError = new AtomicReference<>();
        Thread sender = new Thread(
                () -> {
                    try {
                        nettyChannel.send(new Request(), true);
                    } catch (Throwable t) {
                        sendError.set(t);
                    }
                },
                "netty-channel-real-encoder-sender");
        sender.start();

        // deterministic: wait until the sender is really inside future.await(timeout)
        Assertions.assertTrue(
                awaitEntered.await(10, TimeUnit.SECONDS), "sender thread did not enter future.await() within 10s");
        Assertions.assertNotNull(encodedBuf.get(), "underlying ByteBuf must be captured by the codec");
        Assertions.assertNull(preEncoderMsg.get(), "the real flush must not have executed yet (buffer still queued)");
        Assertions.assertEquals(
                1,
                encodedBuf.get().refCnt(),
                "after enqueue the ByteBuf belongs to the write queue and refCnt must be 1");

        sender.interrupt();
        sender.join(10_000);
        Assertions.assertFalse(sender.isAlive(), "sender thread did not exit after interruption");

        Assertions.assertTrue(
                sendError.get() instanceof RemotingException,
                "interrupted send must fail with RemotingException, got: " + sendError.get());
        Assertions.assertTrue(
                sendError.get().getCause() instanceof InterruptedException,
                "RemotingException cause must be InterruptedException, got: "
                        + sendError.get().getCause());

        // the catch branch of send() must NOT have released the still-queued ByteBuf
        System.out.println("[repro-encoder] refCnt after interrupt (real flush task pending): "
                + encodedBuf.get().refCnt());
        Assertions.assertEquals(
                1,
                encodedBuf.get().refCnt(),
                "the catch branch of send() must not release the queued ByteBuf after ownership"
                        + " was transferred to the write queue (issue #16980 regression)");

        // release the frozen flush: the REAL production encoder now processes the intact buffer
        embeddedChannel.runPendingTasks();

        Assertions.assertSame(
                encodedBuf.get(),
                preEncoderMsg.get(),
                "the real InternalEncoder must have received the exact ByteBuf that send() enqueued");
        Assertions.assertEquals(
                1,
                preEncoderMsgRefCnt.get(),
                "the ByteBuf received by the real encoder must still be intact (refCnt == 1)");
        Assertions.assertInstanceOf(
                ByteBuf.class, postEncoderMsg.get(), "the real encoder must have produced a copy of the encoded bytes");
        Assertions.assertNotSame(
                encodedBuf.get(),
                postEncoderMsg.get(),
                "the real encoder must not forward the original ByteBuf (it copies the data)");
        Assertions.assertEquals(
                16, ((ByteBuf) postEncoderMsg.get()).readableBytes(), "copy must contain the 16 encoded bytes");

        // the real MessageToByteEncoder finally block released the original buffer exactly once
        Assertions.assertEquals(
                0,
                encodedBuf.get().refCnt(),
                "the original ByteBuf must be released exactly once by the real encoder"
                        + " (MessageToByteEncoder finally), not by send()'s catch branch");

        // the write promise must have completed successfully
        ChannelPromise tuplePromise = null;
        for (ChannelPromise p : createdPromises) {
            tuplePromise = p; // last created = the tuple promise of this send
        }
        Assertions.assertNotNull(tuplePromise, "the tuple promise of the send must exist");
        Assertions.assertTrue(tuplePromise.isDone(), "the write promise must be completed after the flush");
        Assertions.assertNull(
                tuplePromise.cause(),
                "the write promise must succeed for the intact ByteBuf, got: " + tuplePromise.cause());

        // cleanup
        embeddedChannel.close();
        Assertions.assertEquals(0, encodedBuf.get().refCnt(), "ByteBuf must remain fully released (no leak)");
    }

    /**
     * Guard for the encode-failure path of {@link NettyChannel#send(Object, boolean)}: when
     * {@code codec.encode(...)} throws synchronously, the ByteBuf has NOT been handed over to
     * the write queue yet, so the catch branch of {@code send()} must still release it. This
     * behavior is intentionally preserved by the ownership fix (issue #16980) - only buffers
     * whose ownership has been transferred are exempted from the catch-branch release.
     */
    @Test
    void testSendEncodeFailureReleasesUntransferredBuffer() throws Exception {
        URL url = URL.valueOf("test://127.0.0.1:9000?encode.in.io=false&timeout=60000");

        Channel channel = Mockito.mock(Channel.class);
        Mockito.when(channel.isActive()).thenReturn(true);
        Mockito.when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 9000));
        Mockito.when(channel.localAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 7000));

        // allocator mock hands out a REAL ByteBuf and remembers it, so the test can observe refCnt
        AtomicReference<ByteBuf> allocatedBuf = new AtomicReference<>();
        ByteBufAllocator allocator = Mockito.mock(ByteBufAllocator.class);
        Mockito.when(allocator.buffer()).thenAnswer(invocation -> {
            ByteBuf buf = UnpooledByteBufAllocator.DEFAULT.buffer();
            allocatedBuf.set(buf);
            return buf;
        });
        Mockito.when(channel.alloc()).thenReturn(allocator);

        // capture (but do not run) any flush task: when encoding fails nothing must be enqueued
        EventLoop eventLoop = Mockito.mock(EventLoop.class);
        AtomicReference<Runnable> pendingFlushTask = new AtomicReference<>();
        Mockito.doAnswer(invocation -> {
                    pendingFlushTask.compareAndSet(null, invocation.getArgument(0));
                    return null;
                })
                .when(eventLoop)
                .execute(Mockito.any(Runnable.class));
        Mockito.when(channel.eventLoop()).thenReturn(eventLoop);

        NettyChannel nettyChannel = NettyChannel.getOrAddChannel(channel, url, channelHandler);
        Codec2 codec = Mockito.mock(Codec2.class);
        RuntimeException encodeFailure = new RuntimeException("encode failure");
        Mockito.doThrow(encodeFailure).when(codec).encode(Mockito.any(), Mockito.any(), Mockito.any());
        nettyChannel.setCodec(codec);

        RemotingException e =
                Assertions.assertThrows(RemotingException.class, () -> nettyChannel.send(new Request(), false));
        Assertions.assertSame(encodeFailure, e.getCause(), "the encode failure must be the cause");
        Assertions.assertNotNull(allocatedBuf.get(), "the ByteBuf must have been allocated before encoding");
        Assertions.assertNull(pendingFlushTask.get(), "nothing must have been enqueued when encoding fails");
        Assertions.assertEquals(
                0,
                allocatedBuf.get().refCnt(),
                "the catch branch of send() must release the not-yet-transferred ByteBuf (refCnt back to 0)");
    }

    /**
     * Guard for the NORMAL send path with the REAL production encoder
     * ({@link NettyCodecAdapter#getEncoder()}): a successful enqueue followed by a successful
     * flush must release the original ByteBuf exactly once - by the real
     * {@link io.netty.handler.codec.MessageToByteEncoder} {@code finally} block on the write
     * path, never by the calling thread.
     */
    @Test
    void testNormalSendUnderRealInternalEncoderReleasesBufferExactlyOnce() throws Exception {
        URL url = URL.valueOf("test://127.0.0.1:9000?encode.in.io=false&timeout=60000");

        Queue<ChannelPromise> createdPromises = new ConcurrentLinkedQueue<>();
        AtomicReference<Object> preEncoderMsg = new AtomicReference<>();
        AtomicInteger preEncoderMsgRefCnt = new AtomicInteger(-1);
        AtomicReference<Object> postEncoderMsg = new AtomicReference<>();
        AtomicReference<ByteBuf> encodedBuf = new AtomicReference<>();

        // fake codec really fills the ByteBuf and captures it via the NettyBackedChannelBuffer
        // wrapper; the same codec instance builds the REAL production encoder for the pipeline
        Codec2 codec = Mockito.mock(Codec2.class);
        Mockito.doAnswer(invocation -> {
                    ChannelBuffer buffer = invocation.getArgument(1);
                    buffer.writeBytes(new byte[16]);
                    Field field = NettyBackedChannelBuffer.class.getDeclaredField("buffer");
                    field.setAccessible(true);
                    encodedBuf.set((ByteBuf) field.get(buffer));
                    return null;
                })
                .when(codec)
                .encode(Mockito.any(), Mockito.any(), Mockito.any());

        // pipeline order (outbound traversal: tail -> post-encoder recorder -> REAL encoder ->
        // pre-encoder recorder -> head)
        io.netty.channel.ChannelHandler realEncoder = new NettyCodecAdapter(codec, url, channelHandler).getEncoder();
        EmbeddedChannel embeddedChannel =
                new EmbeddedChannel(
                        new ChannelOutboundHandlerAdapter() {
                            @Override
                            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
                                    throws Exception {
                                postEncoderMsg.compareAndSet(null, msg);
                                ctx.write(msg, promise);
                            }
                        },
                        realEncoder,
                        new ChannelOutboundHandlerAdapter() {
                            @Override
                            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
                                    throws Exception {
                                if (msg instanceof ByteBuf) {
                                    preEncoderMsg.compareAndSet(null, msg);
                                    preEncoderMsgRefCnt.compareAndSet(-1, ((ByteBuf) msg).refCnt());
                                }
                                ctx.write(msg, promise);
                            }
                        }) {
                    @Override
                    public ByteBufAllocator alloc() {
                        return UnpooledByteBufAllocator.DEFAULT;
                    }

                    @Override
                    protected SocketAddress remoteAddress0() {
                        return new InetSocketAddress("127.0.0.1", 9000);
                    }

                    @Override
                    protected SocketAddress localAddress0() {
                        return new InetSocketAddress("127.0.0.1", 7000);
                    }

                    @Override
                    public ChannelPromise newPromise() {
                        // everything in this test runs on the JUnit thread, so capturing it here
                        // keeps listener notifications inline (registration assert)
                        AwaitSignalingPromise promise = new AwaitSignalingPromise(
                                this, inlineOnTestThreadExecutor(Thread.currentThread()), new CountDownLatch(1));
                        createdPromises.add(promise);
                        return promise;
                    }
                };

        NettyChannel nettyChannel = NettyChannel.getOrAddChannel(embeddedChannel, url, channelHandler);
        nettyChannel.setCodec(codec);

        // normal asynchronous send: enqueue only, no await
        nettyChannel.send(new Request(), false);

        Assertions.assertNotNull(encodedBuf.get(), "underlying ByteBuf must be captured by the codec");
        Assertions.assertNull(preEncoderMsg.get(), "the real flush must not have executed yet (buffer still queued)");
        Assertions.assertEquals(
                1,
                encodedBuf.get().refCnt(),
                "after enqueue the ByteBuf belongs to the write queue and refCnt must be 1");

        // execute the real flush through the REAL production encoder
        embeddedChannel.runPendingTasks();

        Assertions.assertSame(
                encodedBuf.get(),
                preEncoderMsg.get(),
                "the real InternalEncoder must have received the exact ByteBuf that send() enqueued");
        Assertions.assertEquals(
                1, preEncoderMsgRefCnt.get(), "the ByteBuf received by the real encoder must be intact (refCnt == 1)");
        Assertions.assertInstanceOf(
                ByteBuf.class, postEncoderMsg.get(), "the real encoder must have produced a copy of the encoded bytes");
        Assertions.assertNotSame(
                encodedBuf.get(),
                postEncoderMsg.get(),
                "the real encoder must not forward the original ByteBuf (it copies the data)");
        Assertions.assertEquals(
                16, ((ByteBuf) postEncoderMsg.get()).readableBytes(), "copy must contain the 16 encoded bytes");
        Assertions.assertEquals(
                0,
                encodedBuf.get().refCnt(),
                "the original ByteBuf must be released exactly once by the real encoder"
                        + " (MessageToByteEncoder finally), never by the calling thread");

        // the write promise must have completed successfully
        ChannelPromise tuplePromise = null;
        for (ChannelPromise p : createdPromises) {
            tuplePromise = p; // last created = the tuple promise of this send
        }
        Assertions.assertNotNull(tuplePromise, "the tuple promise of the send must exist");
        Assertions.assertTrue(tuplePromise.isDone(), "the write promise must be completed after the flush");
        Assertions.assertNull(
                tuplePromise.cause(),
                "the write promise must succeed on the normal path, got: " + tuplePromise.cause());

        embeddedChannel.close();
        Assertions.assertEquals(0, encodedBuf.get().refCnt(), "ByteBuf must remain fully released (no leak)");
    }

    @Test
    void testAttribute() {
        NettyChannel nettyChannel = NettyChannel.getOrAddChannel(channel, url, channelHandler);
        nettyChannel.setAttribute("k1", "v1");
        Assertions.assertTrue(nettyChannel.hasAttribute("k1"));
        Assertions.assertEquals(nettyChannel.getAttribute("k1"), "v1");
        nettyChannel.removeAttribute("k1");
        Assertions.assertFalse(nettyChannel.hasAttribute("k1"));
    }

    @Test
    void testEquals() {
        Channel channel2 = Mockito.mock(Channel.class);
        NettyChannel nettyChannel = NettyChannel.getOrAddChannel(channel, url, channelHandler);
        NettyChannel nettyChannel2 = NettyChannel.getOrAddChannel(channel2, url, channelHandler);
        Assertions.assertEquals(nettyChannel, nettyChannel);
        Assertions.assertNotEquals(nettyChannel, nettyChannel2);
    }
}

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
package org.apache.dubbo.rpc.protocol.tri.stream;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.threadpool.ThreadlessExecutor;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.ModuleServiceRepository;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.apache.dubbo.rpc.protocol.tri.RequestMetadata;
import org.apache.dubbo.rpc.protocol.tri.TripleConstant;
import org.apache.dubbo.rpc.protocol.tri.TripleHeaderEnum;
import org.apache.dubbo.rpc.protocol.tri.command.CancelQueueCommand;
import org.apache.dubbo.rpc.protocol.tri.command.CreateStreamQueueCommand;
import org.apache.dubbo.rpc.protocol.tri.command.DataQueueCommand;
import org.apache.dubbo.rpc.protocol.tri.command.EndStreamQueueCommand;
import org.apache.dubbo.rpc.protocol.tri.command.HeaderQueueCommand;
import org.apache.dubbo.rpc.protocol.tri.command.QueuedCommand;
import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;
import org.apache.dubbo.rpc.protocol.tri.support.IGreeter;
import org.apache.dubbo.rpc.protocol.tri.transport.H2TransportListener;
import org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpScheme;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TripleClientStreamTest {

    @Test
    void progress() {
        final URL url = URL.valueOf("tri://127.0.0.1:8080/foo.bar.service");
        final ModuleServiceRepository repo =
                ApplicationModel.defaultModel().getDefaultModule().getServiceRepository();
        repo.registerService(IGreeter.class);
        final ServiceDescriptor serviceDescriptor = repo.getService(IGreeter.class.getName());
        final MethodDescriptor methodDescriptor = serviceDescriptor.getMethod("echo", new Class<?>[] {String.class});

        MockClientStreamListener listener = new MockClientStreamListener();
        TripleWriteQueue writeQueue = mock(TripleWriteQueue.class);
        final EmbeddedChannel channel = new EmbeddedChannel();
        when(writeQueue.enqueueFuture(any(QueuedCommand.class), any(Executor.class)))
                .thenReturn(channel.newPromise());
        Http2StreamChannel http2StreamChannel = mock(Http2StreamChannel.class);
        when(http2StreamChannel.isActive()).thenReturn(true);
        when(http2StreamChannel.newSucceededFuture()).thenReturn(channel.newSucceededFuture());
        when(http2StreamChannel.eventLoop()).thenReturn(new NioEventLoopGroup().next());
        when(http2StreamChannel.newPromise()).thenReturn(channel.newPromise());
        when(http2StreamChannel.parent()).thenReturn(channel);
        TripleClientStream stream = new TripleClientStream(
                url.getOrDefaultFrameworkModel(),
                ImmediateEventExecutor.INSTANCE,
                writeQueue,
                listener,
                http2StreamChannel);
        verify(writeQueue).enqueue(any(CreateStreamQueueCommand.class));

        final RequestMetadata requestMetadata = new RequestMetadata();
        requestMetadata.method = methodDescriptor;
        requestMetadata.scheme = TripleConstant.HTTP_SCHEME;
        requestMetadata.compressor = Compressor.NONE;
        requestMetadata.acceptEncoding = Compressor.NONE.getMessageEncoding();
        requestMetadata.address = url.getAddress();
        requestMetadata.service = url.getPath();
        requestMetadata.group = url.getGroup();
        requestMetadata.version = url.getVersion();
        stream.sendHeader(requestMetadata.toHeaders());
        verify(writeQueue).enqueueFuture(any(HeaderQueueCommand.class), any(Executor.class));
        // no other commands
        verify(writeQueue).enqueue(any(QueuedCommand.class));
        stream.sendMessage(new byte[0], 0, false);
        verify(writeQueue).enqueueFuture(any(DataQueueCommand.class), any(Executor.class));
        verify(writeQueue, times(2)).enqueueFuture(any(QueuedCommand.class), any(Executor.class));
        stream.halfClose();
        verify(writeQueue).enqueueFuture(any(EndStreamQueueCommand.class), any(Executor.class));
        verify(writeQueue, times(3)).enqueueFuture(any(QueuedCommand.class), any(Executor.class));

        H2TransportListener transportListener = stream.createTransportListener();
        DefaultHttp2Headers headers = new DefaultHttp2Headers();
        headers.scheme(HttpScheme.HTTP.name()).status(HttpResponseStatus.OK.codeAsText());
        headers.set(TripleHeaderEnum.STATUS_KEY.getHeader(), TriRpcStatus.OK.code.code + "");
        headers.set(TripleHeaderEnum.CONTENT_TYPE_KEY.getHeader(), TripleHeaderEnum.CONTENT_PROTO.getHeader());
        transportListener.onHeader(headers, false);
        Assertions.assertTrue(listener.started);
        stream.request(2);
        byte[] data = new byte[] {0, 0, 0, 0, 1, 1};
        final ByteBuf buf = Unpooled.wrappedBuffer(data);
        transportListener.onData(buf, false);
        Assertions.assertEquals(1, listener.message.length);

        stream.cancelByLocal(TriRpcStatus.CANCELLED);
        verify(writeQueue, times(1)).enqueue(any(CancelQueueCommand.class));
        verify(writeQueue, times(3)).enqueueFuture(any(QueuedCommand.class), any(Executor.class));
    }

    @Test
    void cancelByLocalReleasesBufferedData() {
        BufferedResponse response = newBufferedResponse(ImmediateEventExecutor.INSTANCE);

        response.stream.cancelByLocal(TriRpcStatus.CANCELLED);

        Assertions.assertEquals(0, response.data.refCnt());
    }

    @Test
    void cancelByRemoteReleasesBufferedData() {
        BufferedResponse response = newBufferedResponse(ImmediateEventExecutor.INSTANCE);

        response.transportListener.cancelByRemote(0);

        Assertions.assertEquals(0, response.data.refCnt());
    }

    @Test
    void transportCloseReleasesBufferedData() {
        BufferedResponse response = newBufferedResponse(ImmediateEventExecutor.INSTANCE);

        response.transportListener.onClose();

        Assertions.assertEquals(0, response.data.refCnt());
    }

    @Test
    void dataBeforeHeadersIsReleased() {
        MockClientStreamListener listener = new MockClientStreamListener();
        H2TransportListener transportListener =
                newStream(ImmediateEventExecutor.INSTANCE, listener).createTransportListener();
        ByteBuf data = partialMessage();

        transportListener.onData(data, false);

        Assertions.assertEquals(0, data.refCnt());
        Assertions.assertEquals(TriRpcStatus.Code.INTERNAL, listener.status.code);
    }

    @Test
    void trailersAfterTransportErrorReleaseBufferedData() {
        BufferedResponse response = newBufferedResponse(ImmediateEventExecutor.INSTANCE);
        try {
            response.transportListener.onHeader(responseHeaders(), false);
            response.stream.halfClose();

            DefaultHttp2Headers trailers = responseHeaders();
            trailers.set(TripleHeaderEnum.STATUS_KEY.getHeader(), Integer.toString(TriRpcStatus.OK.code.code));
            response.transportListener.onHeader(trailers, true);

            Assertions.assertEquals(0, response.data.refCnt());
        } finally {
            if (response.data.refCnt() > 0) {
                response.data.release();
            }
        }
    }

    @Test
    void threadlessShutdownReleasesBufferedAndLateDataWithoutCallbacks() throws InterruptedException {
        ThreadlessExecutor executor = new ThreadlessExecutor();
        ClientStream.Listener listener = mock(ClientStream.Listener.class);
        TripleClientStream stream = newStream(executor, listener);
        H2TransportListener transportListener = stream.createTransportListener();
        transportListener.onHeader(responseHeaders(), false);
        executor.waitAndDrain(Long.MAX_VALUE);
        clearInvocations(listener);

        ByteBuf bufferedData = partialMessage();
        transportListener.onData(bufferedData, false);
        executor.waitAndDrain(Long.MAX_VALUE);
        Assertions.assertEquals(1, bufferedData.refCnt());

        executor.shutdownNow();
        Assertions.assertEquals(0, bufferedData.refCnt());

        ByteBuf lateData = partialMessage();
        transportListener.onData(lateData, false);
        Assertions.assertEquals(0, lateData.refCnt());
        verifyNoInteractions(listener);
    }

    @Test
    void asyncResultTimeoutReleasesBufferedData() throws InterruptedException {
        ThreadlessExecutor executor = new ThreadlessExecutor();
        ClientStream.Listener listener = mock(ClientStream.Listener.class);
        TripleClientStream stream = newStream(executor, listener);
        H2TransportListener transportListener = stream.createTransportListener();
        transportListener.onHeader(responseHeaders(), false);
        executor.waitAndDrain(Long.MAX_VALUE);

        ByteBuf bufferedData = partialMessage();
        transportListener.onData(bufferedData, false);
        executor.waitAndDrain(Long.MAX_VALUE);
        Assertions.assertEquals(1, bufferedData.refCnt());

        AsyncRpcResult result = new AsyncRpcResult(new CompletableFuture<>(), new RpcInvocation());
        result.setExecutor(executor);
        Assertions.assertThrows(TimeoutException.class, () -> result.get(0, TimeUnit.NANOSECONDS));

        Assertions.assertEquals(0, bufferedData.refCnt());
    }

    @Test
    void normalThreadlessResultShutdownAvoidsRejectedExecution() throws Exception {
        CountingThreadlessExecutor executor = new CountingThreadlessExecutor();
        newStream(executor, mock(ClientStream.Listener.class));
        AsyncRpcResult result =
                new AsyncRpcResult(CompletableFuture.completedFuture(new AppResponse()), new RpcInvocation());
        result.setExecutor(executor);

        result.get(1, TimeUnit.SECONDS);

        Assertions.assertTrue(executor.isShutdown());
        Assertions.assertEquals(0, executor.rejectedExecutions.get());
    }

    @Test
    void threadlessProcessesResponseBeforeShutdown() throws InterruptedException {
        ThreadlessExecutor executor = new ThreadlessExecutor();
        MockClientStreamListener listener = new MockClientStreamListener();
        TripleClientStream stream = newStream(executor, listener);
        H2TransportListener transportListener = stream.createTransportListener();

        transportListener.onHeader(responseHeaders(), false);
        executor.waitAndDrain(Long.MAX_VALUE);
        Assertions.assertTrue(listener.started);

        stream.request(1);
        ByteBuf data = Unpooled.directBuffer();
        data.writeByte(0);
        data.writeInt(1);
        data.writeByte(7);
        transportListener.onData(data, false);
        executor.waitAndDrain(Long.MAX_VALUE);

        Assertions.assertArrayEquals(new byte[] {7}, listener.message);
        Assertions.assertEquals(0, data.refCnt());

        stream.halfClose();
        DefaultHttp2Headers trailers = responseHeaders();
        trailers.set(TripleHeaderEnum.STATUS_KEY.getHeader(), Integer.toString(TriRpcStatus.OK.code.code));
        transportListener.onHeader(trailers, true);
        executor.shutdownNow();
        Assertions.assertEquals(TriRpcStatus.Code.OK, listener.status.code);
    }

    @Test
    void threadlessShutdownProcessesPreviouslyAcceptedCallbacks() {
        ThreadlessExecutor executor = new ThreadlessExecutor();
        MockClientStreamListener listener = new MockClientStreamListener();
        H2TransportListener transportListener = newStream(executor, listener).createTransportListener();

        transportListener.onHeader(responseHeaders(), false);
        transportListener.cancelByRemote(0);
        Assertions.assertFalse(listener.started);
        Assertions.assertNull(listener.status);

        executor.shutdownNow();

        Assertions.assertTrue(listener.started);
        Assertions.assertEquals(TriRpcStatus.Code.CANCELLED, listener.status.code);
    }

    @Test
    void dataSubmittedAfterShutdownIsCleanedBehindAcceptedCallback() throws InterruptedException {
        ThreadlessExecutor executor = new ThreadlessExecutor();
        CountDownLatch startEntered = new CountDownLatch(1);
        CountDownLatch allowStartToFinish = new CountDownLatch(1);
        AtomicInteger messages = new AtomicInteger();
        AtomicReference<TripleClientStream> streamReference = new AtomicReference<>();
        MockClientStreamListener listener = new MockClientStreamListener() {
            @Override
            public void onStart() {
                streamReference.get().request(1);
                startEntered.countDown();
                try {
                    allowStartToFinish.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void onMessage(byte[] message, boolean isNeedReturnException) {
                messages.incrementAndGet();
            }
        };
        TripleClientStream stream = newStream(executor, listener);
        streamReference.set(stream);
        H2TransportListener transportListener = stream.createTransportListener();
        transportListener.onHeader(responseHeaders(), false);

        Thread shutdownThread = new Thread(executor::shutdownNow);
        shutdownThread.start();
        ByteBuf lateData = Unpooled.directBuffer();
        try {
            Assertions.assertTrue(startEntered.await(5, TimeUnit.SECONDS));
            lateData.writeByte(0);
            lateData.writeInt(1);
            lateData.writeByte(7);
            transportListener.onData(lateData, false);
        } finally {
            allowStartToFinish.countDown();
        }

        shutdownThread.join(TimeUnit.SECONDS.toMillis(5));
        Assertions.assertFalse(shutdownThread.isAlive());
        Assertions.assertEquals(0, messages.get());
        Assertions.assertEquals(0, lateData.refCnt());
    }

    @Test
    void cancelByLocalStillSendsResetWhenCleanupIsRejected() {
        TripleWriteQueue writeQueue = mock(TripleWriteQueue.class);
        EmbeddedChannel parent = new EmbeddedChannel();
        Http2StreamChannel http2StreamChannel = mock(Http2StreamChannel.class);
        when(http2StreamChannel.parent()).thenReturn(parent);
        TripleClientStream stream = new TripleClientStream(
                URL.valueOf("tri://127.0.0.1:8080/foo.bar.service").getOrDefaultFrameworkModel(),
                ImmediateEventExecutor.INSTANCE,
                writeQueue,
                new MockClientStreamListener(),
                http2StreamChannel);
        stream.setExecutor(command -> {
            throw new RejectedExecutionException();
        });

        stream.cancelByLocal(TriRpcStatus.CANCELLED);

        verify(writeQueue).enqueue(any(CancelQueueCommand.class));
    }

    @Test
    void shutdownRejectionDrainsDataQueuedBehindFirstSubmission() throws InterruptedException {
        PausingThreadlessExecutor executor = new PausingThreadlessExecutor();
        ClientStream.Listener listener = mock(ClientStream.Listener.class);
        H2TransportListener transportListener = newStream(executor, listener).createTransportListener();
        ByteBuf first = partialMessage().retain();
        ByteBuf second = partialMessage().retain();

        executor.pauseNextExecution();
        Thread firstSubmission = new Thread(() -> transportListener.onData(first, false));
        firstSubmission.start();
        try {
            Assertions.assertTrue(executor.awaitPausedSubmission());
            transportListener.onData(second, false);
            Assertions.assertEquals(2, second.refCnt());
            executor.shutdownNow();
        } finally {
            executor.resumeSubmission();
        }

        firstSubmission.join(TimeUnit.SECONDS.toMillis(5));
        Assertions.assertFalse(firstSubmission.isAlive());
        Assertions.assertEquals(1, first.refCnt());
        Assertions.assertEquals(1, second.refCnt());
        Assertions.assertTrue(first.release());
        Assertions.assertTrue(second.release());
        verifyNoInteractions(listener);
    }

    private static BufferedResponse newBufferedResponse(Executor executor) {
        TripleClientStream stream = newStream(executor, new MockClientStreamListener());
        H2TransportListener transportListener = stream.createTransportListener();
        transportListener.onHeader(responseHeaders(), false);
        ByteBuf data = partialMessage();
        transportListener.onData(data, false);
        Assertions.assertEquals(1, data.refCnt());
        return new BufferedResponse(stream, transportListener, data);
    }

    private static TripleClientStream newStream(Executor executor, ClientStream.Listener listener) {
        TripleWriteQueue writeQueue = mock(TripleWriteQueue.class);
        EmbeddedChannel parent = new EmbeddedChannel();
        when(writeQueue.enqueueFuture(any(QueuedCommand.class), any(Executor.class)))
                .thenReturn(parent.newSucceededFuture());
        Http2StreamChannel http2StreamChannel = mock(Http2StreamChannel.class);
        when(http2StreamChannel.parent()).thenReturn(parent);
        when(http2StreamChannel.isActive()).thenReturn(true);
        return new TripleClientStream(
                URL.valueOf("tri://127.0.0.1:8080/foo.bar.service").getOrDefaultFrameworkModel(),
                executor,
                writeQueue,
                listener,
                http2StreamChannel);
    }

    private static DefaultHttp2Headers responseHeaders() {
        DefaultHttp2Headers headers = new DefaultHttp2Headers();
        headers.scheme(HttpScheme.HTTP.name()).status(HttpResponseStatus.OK.codeAsText());
        headers.set(TripleHeaderEnum.CONTENT_TYPE_KEY.getHeader(), TripleHeaderEnum.CONTENT_PROTO.getHeader());
        return headers;
    }

    private static ByteBuf partialMessage() {
        ByteBuf data = Unpooled.directBuffer();
        data.writeByte(0);
        data.writeInt(2);
        data.writeByte(1);
        return data;
    }

    private static final class BufferedResponse {
        private final TripleClientStream stream;
        private final H2TransportListener transportListener;
        private final ByteBuf data;

        private BufferedResponse(TripleClientStream stream, H2TransportListener transportListener, ByteBuf data) {
            this.stream = stream;
            this.transportListener = transportListener;
            this.data = data;
        }
    }

    private static final class PausingThreadlessExecutor extends ThreadlessExecutor {
        private final AtomicBoolean pauseNextExecution = new AtomicBoolean();
        private final CountDownLatch submissionPaused = new CountDownLatch(1);
        private final CountDownLatch resumeSubmission = new CountDownLatch(1);

        @Override
        public void execute(Runnable command) {
            if (pauseNextExecution.compareAndSet(true, false)) {
                submissionPaused.countDown();
                try {
                    if (!resumeSubmission.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Timed out waiting to resume submission");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
            super.execute(command);
        }

        private void pauseNextExecution() {
            pauseNextExecution.set(true);
        }

        private boolean awaitPausedSubmission() throws InterruptedException {
            return submissionPaused.await(5, TimeUnit.SECONDS);
        }

        private void resumeSubmission() {
            resumeSubmission.countDown();
        }
    }

    private static final class CountingThreadlessExecutor extends ThreadlessExecutor {
        private final AtomicInteger rejectedExecutions = new AtomicInteger();

        @Override
        public void execute(Runnable command) {
            try {
                super.execute(command);
            } catch (RejectedExecutionException e) {
                rejectedExecutions.incrementAndGet();
                throw e;
            }
        }
    }
}

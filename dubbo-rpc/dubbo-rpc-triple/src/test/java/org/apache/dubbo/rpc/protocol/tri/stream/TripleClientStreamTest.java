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
import org.apache.dubbo.remoting.http12.HttpHeaderNames;
import org.apache.dubbo.remoting.http12.message.MediaType;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.ModuleServiceRepository;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.apache.dubbo.rpc.protocol.tri.RequestMetadata;
import org.apache.dubbo.rpc.protocol.tri.TripleConstants;
import org.apache.dubbo.rpc.protocol.tri.TripleContentType;
import org.apache.dubbo.rpc.protocol.tri.TripleHeaderEnum;
import org.apache.dubbo.rpc.protocol.tri.command.CancelQueueCommand;
import org.apache.dubbo.rpc.protocol.tri.command.CreateStreamQueueCommand;
import org.apache.dubbo.rpc.protocol.tri.command.DataQueueCommand;
import org.apache.dubbo.rpc.protocol.tri.command.EndStreamQueueCommand;
import org.apache.dubbo.rpc.protocol.tri.command.HeaderQueueCommand;
import org.apache.dubbo.rpc.protocol.tri.command.InitOnReadyQueueCommand;
import org.apache.dubbo.rpc.protocol.tri.command.QueuedCommand;
import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;
import org.apache.dubbo.rpc.protocol.tri.h12.http2.Http2TripleClientStream;
import org.apache.dubbo.rpc.protocol.tri.support.IGreeter;
import org.apache.dubbo.rpc.protocol.tri.transport.H2TransportListener;
import org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.google.rpc.Status;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpScheme;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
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
        AbstractTripleClientStream stream = new Http2TripleClientStream(
                url.getOrDefaultFrameworkModel(),
                ImmediateEventExecutor.INSTANCE,
                writeQueue,
                listener,
                http2StreamChannel);
        stream.initStream();
        verify(writeQueue).enqueue(any(CreateStreamQueueCommand.class));
        verify(writeQueue).enqueue(any(InitOnReadyQueueCommand.class));

        final RequestMetadata requestMetadata = new RequestMetadata();
        requestMetadata.method = methodDescriptor;
        requestMetadata.scheme = TripleConstants.HTTP_SCHEME;
        requestMetadata.compressor = Compressor.NONE;
        requestMetadata.acceptEncoding = Compressor.NONE.getMessageEncoding();
        requestMetadata.address = url.getAddress();
        requestMetadata.service = url.getPath();
        requestMetadata.group = url.getGroup();
        requestMetadata.version = url.getVersion();
        stream.sendHeader(requestMetadata.toHeaders());
        verify(writeQueue).enqueueFuture(any(HeaderQueueCommand.class), any(Executor.class));
        // enqueue should have been called twice: CreateStreamQueueCommand and InitOnReadyQueueCommand
        verify(writeQueue, times(2)).enqueue(any(QueuedCommand.class));
        stream.sendMessage(new byte[0], 0);
        verify(writeQueue).enqueueFuture(any(DataQueueCommand.class), any(Executor.class));
        verify(writeQueue, times(2)).enqueueFuture(any(QueuedCommand.class), any(Executor.class));
        // After sendHeader and sendMessage, enqueue should have been called twice:
        // once for CreateStreamQueueCommand and once for InitOnReadyQueueCommand
        stream.halfClose();
        verify(writeQueue).enqueueFuture(any(EndStreamQueueCommand.class), any(Executor.class));
        verify(writeQueue, times(3)).enqueueFuture(any(QueuedCommand.class), any(Executor.class));

        H2TransportListener transportListener = stream.createTransportListener();
        DefaultHttp2Headers headers = new DefaultHttp2Headers();
        headers.scheme(HttpScheme.HTTP.name()).status(HttpResponseStatus.OK.codeAsText());
        headers.set(TripleHeaderEnum.STATUS_KEY.getKey(), TriRpcStatus.OK.code.code + "");
        headers.set(HttpHeaderNames.CONTENT_TYPE.getKey(), MediaType.APPLICATION_GRPC_PROTO.getName());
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
        channel.finishAndReleaseAll();
    }

    @ParameterizedTest
    @EnumSource(Termination.class)
    void releasesBufferedAndLateDataWhenStreamTerminates(Termination termination) {
        try (ClientStreamFixture fixture = new ClientStreamFixture(ImmediateEventExecutor.INSTANCE)) {
            ByteBuf buffered = fixture.receiveBufferedMessage();
            Assertions.assertEquals(1, buffered.refCnt());

            switch (termination) {
                case LOCAL_CANCEL:
                    fixture.stream.cancelByLocal(TriRpcStatus.CANCELLED);
                    break;
                case REMOTE_RESET:
                    fixture.transport.cancelByRemote(Http2Error.CANCEL.code());
                    break;
                case CHANNEL_CLOSE:
                    fixture.transport.onClose();
                    break;
                default:
                    throw new AssertionError(termination);
            }

            Assertions.assertEquals(0, buffered.refCnt());
            ByteBuf late = Unpooled.buffer().writeByte(1);
            fixture.transport.onData(late, false);
            Assertions.assertEquals(0, late.refCnt());
            Assertions.assertNull(fixture.listener.message);
        }
    }

    @Test
    void synchronousTimeoutReleasesBufferedDataAndDropsLaterFrames() throws Exception {
        ThreadlessExecutor executor = new ThreadlessExecutor();
        try (ClientStreamFixture fixture = new ClientStreamFixture(executor)) {
            ByteBuf buffered = fixture.receiveBufferedMessage();
            executor.waitAndDrain(System.nanoTime());
            Assertions.assertEquals(1, buffered.refCnt());

            AsyncRpcResult result = new AsyncRpcResult(new CompletableFuture<>(), new RpcInvocation());
            result.setExecutor(executor);
            Assertions.assertThrows(TimeoutException.class, () -> result.get(1, TimeUnit.MILLISECONDS));
            Assertions.assertEquals(0, buffered.refCnt());

            ByteBuf late = Unpooled.buffer().writeByte(1);
            fixture.transport.onData(late, false);
            Assertions.assertEquals(0, late.refCnt());
            Assertions.assertNull(fixture.listener.status);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void preservesBufferedMessageWhenChannelClosesAfterNormalTrailers() {
        try (ClientStreamFixture fixture = new ClientStreamFixture(ImmediateEventExecutor.INSTANCE)) {
            ByteBuf buffered = fixture.receiveBufferedMessage();
            DefaultHttp2Headers trailers = new DefaultHttp2Headers();
            trailers.set(TripleHeaderEnum.STATUS_KEY.getKey(), String.valueOf(TriRpcStatus.Code.OK.code));
            fixture.transport.onHeader(trailers, true);
            fixture.transport.onClose();

            Assertions.assertEquals(1, buffered.refCnt());
            Assertions.assertNull(fixture.listener.status);
            fixture.stream.request(1);
            Assertions.assertArrayEquals(new byte[] {42}, fixture.listener.message);
            Assertions.assertTrue(fixture.listener.status.isOk());
            Assertions.assertEquals(0, buffered.refCnt());
        }
    }

    @Test
    void rejectsWrongResponseFormatBeforeDecodingEvenWithOkTrailers() {
        try (ClientStreamFixture fixture = new ClientStreamFixture(ImmediateEventExecutor.INSTANCE)) {
            fixture.expected = TripleContentType.JSON;
            ByteBuf data = fixture.receiveBufferedMessage();
            DefaultHttp2Headers trailers = new DefaultHttp2Headers();
            trailers.set(TripleHeaderEnum.STATUS_KEY.getKey(), "0");
            fixture.transport.onHeader(trailers, true);
            Assertions.assertEquals(0, data.refCnt());
            Assertions.assertNull(fixture.listener.message);
            Assertions.assertEquals(TriRpcStatus.Code.INTERNAL, fixture.listener.status.code);
        }
    }

    private enum Termination {
        LOCAL_CANCEL,
        REMOTE_RESET,
        CHANNEL_CLOSE
    }

    private static final class ClientStreamFixture implements AutoCloseable {
        final EmbeddedChannel channel = new EmbeddedChannel();
        TripleContentType expected = TripleContentType.LEGACY;
        final MockClientStreamListener listener = new MockClientStreamListener() {
            @Override
            public TripleContentType expectedContentType() {
                return expected;
            }
        };
        final AbstractTripleClientStream stream;
        final H2TransportListener transport;

        ClientStreamFixture(Executor executor) {
            URL url = URL.valueOf("tri://127.0.0.1:8080/foo.bar.service");
            Http2StreamChannel streamChannel = mock(Http2StreamChannel.class);
            when(streamChannel.parent()).thenReturn(channel);
            stream = new Http2TripleClientStream(
                    url.getOrDefaultFrameworkModel(), executor, mock(TripleWriteQueue.class), listener, streamChannel);
            stream.initStream();
            stream.getStreamChannelFuture().complete(streamChannel);
            transport = stream.createTransportListener();
        }

        ByteBuf receiveBufferedMessage() {
            DefaultHttp2Headers headers = new DefaultHttp2Headers();
            headers.status(HttpResponseStatus.OK.codeAsText());
            headers.set(HttpHeaderNames.CONTENT_TYPE.getKey(), MediaType.APPLICATION_GRPC_PROTO.getName());
            transport.onHeader(headers, false);
            ByteBuf data = Unpooled.wrappedBuffer(new byte[] {0, 0, 0, 0, 1, 42});
            transport.onData(data, false);
            return data;
        }

        @Override
        public void close() {
            stream.cancelByLocal(TriRpcStatus.CANCELLED);
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void cancelByLocalBeforeStreamChannelAllocated() {
        URL url = URL.valueOf("tri://127.0.0.1:8080/foo.bar.service");
        TripleWriteQueue writeQueue = mock(TripleWriteQueue.class);
        EmbeddedChannel channel = new EmbeddedChannel();
        Http2StreamChannel http2StreamChannel = mock(Http2StreamChannel.class);
        when(http2StreamChannel.parent()).thenReturn(channel);
        AbstractTripleClientStream stream = new Http2TripleClientStream(
                url.getOrDefaultFrameworkModel(),
                ImmediateEventExecutor.INSTANCE,
                writeQueue,
                new MockClientStreamListener(),
                http2StreamChannel);
        // initStream() never ran, so streamChannelFuture is still null: cancelling
        // must be a no-op instead of throwing and masking the original failure.
        Assertions.assertTrue(stream.cancelByLocal(TriRpcStatus.CANCELLED).isSuccess());
        verify(writeQueue, times(0)).enqueue(any(CancelQueueCommand.class));
        channel.finishAndReleaseAll();
    }

    @Test
    void handleH2TransportErrorBeforeStreamChannelAllocated() {
        URL url = URL.valueOf("tri://127.0.0.1:8080/foo.bar.service");
        TripleWriteQueue writeQueue = mock(TripleWriteQueue.class);
        EmbeddedChannel channel = new EmbeddedChannel();
        Http2StreamChannel http2StreamChannel = mock(Http2StreamChannel.class);
        when(http2StreamChannel.parent()).thenReturn(channel);
        MockClientStreamListener listener = new MockClientStreamListener();
        AbstractTripleClientStream stream = new Http2TripleClientStream(
                url.getOrDefaultFrameworkModel(),
                ImmediateEventExecutor.INSTANCE,
                writeQueue,
                listener,
                http2StreamChannel);

        AbstractTripleClientStream.ClientTransportListener transportListener =
                (AbstractTripleClientStream.ClientTransportListener) stream.createTransportListener();
        transportListener.handleH2TransportError(TriRpcStatus.INTERNAL.withDescription("transport error"));

        verify(writeQueue, times(0)).enqueue(any(CancelQueueCommand.class));
        Assertions.assertNotNull(listener.status);
        Assertions.assertEquals(TriRpcStatus.Code.INTERNAL, listener.status.code);
        Assertions.assertEquals("transport error", listener.status.description);
        channel.finishAndReleaseAll();
    }

    @Test
    void statusDetailsMessageWithPercentSign() {
        // grpc-java and grpc-go percent-encode grpc-message, but not the message inside grpc-status-details-bin
        TriRpcStatus status = receiveErrorTrailers("C++ quota 100%25 used", "C++ quota 100% used");
        Assertions.assertNotNull(status);
        Assertions.assertEquals(TriRpcStatus.Code.INVALID_ARGUMENT, status.code);
        Assertions.assertEquals("C++ quota 100% used", status.description);
    }

    @Test
    void statusDetailsMessageWithPercentEscape() {
        String message = "redirect_uri https%3A%2F%2Fa.example%2Fcb not registered";
        TriRpcStatus status =
                receiveErrorTrailers("redirect_uri https%253A%252F%252Fa.example%252Fcb not registered", message);
        Assertions.assertEquals(message, status.description);
    }

    @Test
    void statusDetailsMessageFromDubbo32Provider() {
        // Dubbo 3.0 to 3.2 providers percent-encode the message in grpc-message and in the status details
        String encoded = "not%20found%3A%20%E4%B8%AD%E6%96%87%20a%2Bb";
        Assertions.assertEquals("not found: 中文 a+b", receiveErrorTrailers(encoded, encoded).description);
        Assertions.assertEquals("not found: 中文 a+b", receiveErrorTrailers(null, encoded).description);
    }

    /**
     * Sends a trailers-only INVALID_ARGUMENT response with grpc-status-details-bin to a client stream.
     */
    private static TriRpcStatus receiveErrorTrailers(String grpcMessage, String detailsMessage) {
        final URL url = URL.valueOf("tri://127.0.0.1:8080/foo.bar.service");
        MockClientStreamListener listener = new MockClientStreamListener();
        TripleWriteQueue writeQueue = mock(TripleWriteQueue.class);
        final EmbeddedChannel channel = new EmbeddedChannel();
        Http2StreamChannel http2StreamChannel = mock(Http2StreamChannel.class);
        when(http2StreamChannel.isActive()).thenReturn(true);
        when(http2StreamChannel.newSucceededFuture()).thenReturn(channel.newSucceededFuture());
        when(http2StreamChannel.parent()).thenReturn(channel);
        AbstractTripleClientStream stream = new Http2TripleClientStream(
                url.getOrDefaultFrameworkModel(),
                ImmediateEventExecutor.INSTANCE,
                writeQueue,
                listener,
                http2StreamChannel);
        stream.initStream();
        // the mocked write queue does not run CreateStreamQueueCommand
        stream.getStreamChannelFuture().complete(http2StreamChannel);

        Status details = Status.newBuilder()
                .setCode(TriRpcStatus.Code.INVALID_ARGUMENT.code)
                .setMessage(detailsMessage)
                .build();
        DefaultHttp2Headers trailers = new DefaultHttp2Headers();
        trailers.status(HttpResponseStatus.OK.codeAsText());
        trailers.set(HttpHeaderNames.CONTENT_TYPE.getKey(), MediaType.APPLICATION_GRPC_PROTO.getName());
        trailers.set(TripleHeaderEnum.STATUS_KEY.getKey(), String.valueOf(TriRpcStatus.Code.INVALID_ARGUMENT.code));
        if (grpcMessage != null) {
            trailers.set(TripleHeaderEnum.MESSAGE_KEY.getKey(), grpcMessage);
        }
        trailers.set(TripleHeaderEnum.STATUS_DETAIL_KEY.getKey(), StreamUtils.encodeBase64ASCII(details.toByteArray()));
        stream.createTransportListener().onHeader(trailers, true);
        return listener.status;
    }

    @Test
    public void testDecodeFailureReleasesByteBufAndNotifiesCaller() {
        // Regression test for #16587:
        // When deframer.decode() throws (e.g. negative gRPC length field),
        // the ByteBuf must be released and the error must propagate to the caller.
        // Previously deframer.close() took a deferred path and never ran in this case,
        // leaking the ByteBuf. Now deframer.onStreamClosed() closes accumulate directly.

        TripleWriteQueue writeQueue = mock(TripleWriteQueue.class);
        when(writeQueue.enqueueFuture(any(QueuedCommand.class), any(Executor.class)))
                .thenReturn(new CompletableFuture<>());
        when(writeQueue.enqueue(any(QueuedCommand.class))).thenReturn(new CompletableFuture<>());

        TripleClientStreamListener listener = new TripleClientStreamListener();
        StreamObserver<Object> streamObserver = new StreamObserver<>() {
            @Override
            public void onNext(Object data) {}

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}

            @Override
            public void setCompletableFuture(CompletableFuture<Object> completableFuture) {}
        };
        ClientStream stream = new Http2TripleClientStream(
                ApplicationModel.defaultModel(),
                Runnable::run,
                writeQueue,
                listener,
                streamObserver,
                new SocketStub(),
                new Metadata(),
                new Metadata(),
                Compressor.NONE);
        stream.initStream();

        H2TransportListener transportListener = stream.createTransportListener();

        // Send valid headers first
        DefaultHttp2Headers headers = new DefaultHttp2Headers();
        headers.scheme(HttpScheme.HTTP.name()).status(HttpResponseStatus.OK.codeAsText());
        headers.set(TripleHeaderEnum.STATUS_KEY.getKey(), TriRpcStatus.OK.code.code + "");
        headers.set(HttpHeaderNames.CONTENT_TYPE.getKey(), MediaType.APPLICATION_GRPC_PROTO.getName());
        transportListener.onHeader(headers, false);
        assertTrue(listener.started);

        stream.request(2);

        // DATA frame with NEGATIVE gRPC length field (0x80000000 = -2147483648)
        // This makes LengthFieldStreamingDecoder.processHeader() throw RpcException
        byte[] corruptData = new byte[] {0, (byte) 0x80, 0, 0, 1};
        final ByteBuf buf = Unpooled.wrappedBuffer(corruptData);
        assertEquals(1, buf.refCnt());

        transportListener.onData(buf, false);

        // ByteBuf MUST be released (refCnt == 0) after decode failure
        assertEquals(0, buf.refCnt(), "ByteBuf should be released after decode failure");

        // Caller MUST be notified via listener.onComplete (not silently timeout)
        assertTrue(listener.completed, "listener.onComplete should be called on decode failure");
        assertNotNull(listener.status, "listener.status should be set on decode failure");
    }
}

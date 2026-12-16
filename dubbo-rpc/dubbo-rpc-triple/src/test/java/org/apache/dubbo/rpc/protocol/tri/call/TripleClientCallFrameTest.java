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
package org.apache.dubbo.rpc.protocol.tri.call;

import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.protocol.tri.RequestMetadata;
import org.apache.dubbo.rpc.protocol.tri.TripleContentType;
import org.apache.dubbo.rpc.protocol.tri.UnaryRetryState;
import org.apache.dubbo.rpc.protocol.tri.compressor.Identity;
import org.apache.dubbo.rpc.protocol.tri.stream.ClientStream;
import org.apache.dubbo.rpc.protocol.tri.stream.ClientStreamFactory;
import org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.util.AsciiString;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The call builds the frame, so it owns it until the stream takes it, and a request it rejects must free it. */
class TripleClientCallFrameTest {

    private static final byte[] PACKED = {1, 2, 3};

    private ClientStream stream;
    private PackableMethod packer;
    private RequestMetadata metadata;
    private ClientCall.Listener listener;
    private TripleClientCall call;
    private final List<ByteBuf> allocated = new ArrayList<>();
    private final List<ByteBuf> sent = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        FrameworkModel framework = mock(FrameworkModel.class);
        ClientStreamFactory factory = mock(ClientStreamFactory.class);
        stream = mock(ClientStream.class);
        when(framework.getActivateExtensions(ClientStreamFactory.class)).thenReturn(Collections.singletonList(factory));
        when(factory.createClientStream(any(), any(), any(), any(), any())).thenReturn(stream);
        // remember every frame so a test can see whether it was released
        ByteBufAllocator allocator = mock(ByteBufAllocator.class);
        when(allocator.buffer(anyInt())).thenAnswer(invocation -> {
            ByteBuf buf = UnpooledByteBufAllocator.DEFAULT.heapBuffer(invocation.getArgument(0));
            allocated.add(buf);
            return buf;
        });
        when(stream.allocator()).thenReturn(allocator);
        when(stream.sendMessage(any(ByteBuf.class))).thenAnswer(invocation -> {
            sent.add(invocation.getArgument(0));
            return ImmediateEventExecutor.INSTANCE.newSucceededFuture(null);
        });
        packer = mock(PackableMethod.class);
        when(packer.packRequest(any())).thenReturn(PACKED);
        metadata = new RequestMetadata();
        metadata.packableMethod = packer;
        metadata.method = mock(MethodDescriptor.class);
        when(metadata.method.getMethodName()).thenReturn("chat");
        metadata.scheme = AsciiString.cached("http");
        metadata.address = "localhost";
        metadata.service = "test";
        metadata.compressor = Identity.IDENTITY;
        metadata.contentType = TripleContentType.WRAPPER;
        metadata.maxBodySize = 1 << 20;
        listener = mock(ClientCall.Listener.class);
        call = new TripleClientCall(
                mock(AbstractConnectionClient.class), Runnable::run, framework, mock(TripleWriteQueue.class));
    }

    @Test
    void theStreamGetsTheFrameWithItsHeader() {
        call.start(metadata, listener);
        call.sendMessage("request");
        assertEquals(1, sent.size());
        ByteBuf frame = sent.get(0);
        assertEquals(0, frame.readByte());
        assertEquals(PACKED.length, frame.readInt());
        byte[] payload = new byte[frame.readableBytes()];
        frame.readBytes(payload);
        assertArrayEquals(PACKED, payload);
    }

    @Test
    void frameIsFreedWhenTheHeaderCannotBeSent() {
        doThrow(new IllegalStateException("no header")).when(stream).sendHeader(any());
        call.start(metadata, listener);
        call.sendMessage("request");
        assertEquals(1, allocated.size());
        assertEquals(0, allocated.get(0).refCnt());
        verify(stream, never()).sendMessage(any(ByteBuf.class));
    }

    @Test
    void tooLargeHttpRequestIsRejectedAndTheFrameFreed() {
        metadata.contentType = TripleContentType.HTTP_JSON;
        metadata.maxBodySize = 2; // the packed request has 3 bytes
        call.start(metadata, listener);
        call.sendMessage("request");
        assertEquals(0, allocated.get(0).refCnt());
        verify(stream, never()).sendMessage(any(ByteBuf.class));
        verify(stream, never()).sendHeader(any());
    }

    @Test
    void retryKeepsThePackedBytesAndReplaysThemWithoutPackingAgain() throws Exception {
        UnaryRetryState state = new UnaryRetryState();
        metadata.retryAttempt = new UnaryRetryState.Attempt(state);
        call.start(metadata, listener);
        call.sendMessage("request");
        assertArrayEquals(PACKED, state.getRequest());

        call.sendMessage("request");
        assertEquals(2, sent.size());
        verify(packer, org.mockito.Mockito.times(1)).packRequest(any());
    }

    @Test
    void serializedRequestHoldsItsAllocationUntilTheFrameIsWritten() throws Exception {
        AtomicInteger reserved = new AtomicInteger();
        SerializedRequest.Allocation allocation = new SerializedRequest.Allocation() {
            @Override
            public void reserve(int bytes) {
                reserved.addAndGet(bytes);
            }

            @Override
            public void release(int bytes) {
                reserved.addAndGet(-bytes);
            }
        };
        Object pojo = new Object();
        org.mockito.Mockito.doAnswer(args -> {
                    ((OutputStream) args.getArgument(1)).write(PACKED);
                    return null;
                })
                .when(packer)
                .packRequest(any(), any(OutputStream.class));
        SerializedRequest request = SerializedRequest.encode(packer, pojo, allocation, () -> false);
        int afterEncode = reserved.get();

        Promise<Void> written = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
        when(stream.sendMessage(any(ByteBuf.class))).thenAnswer(invocation -> {
            sent.add(invocation.getArgument(0));
            assertEquals(afterEncode + PACKED.length, reserved.get()); // still held while the frame is in flight
            return written;
        });
        call.start(metadata, listener);
        call.sendMessage(request);
        assertEquals(afterEncode + PACKED.length, reserved.get());
        written.setSuccess(null);
        assertEquals(afterEncode, reserved.get());

        ByteBuf frame = sent.get(0);
        frame.skipBytes(5);
        byte[] payload = new byte[frame.readableBytes()];
        frame.readBytes(payload);
        assertArrayEquals(PACKED, payload);
    }
}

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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.protocol.tri.RequestMetadata;
import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;
import org.apache.dubbo.rpc.protocol.tri.compressor.Identity;
import org.apache.dubbo.rpc.protocol.tri.stream.ClientStream;
import org.apache.dubbo.rpc.protocol.tri.stream.ClientStreamFactory;
import org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.util.AsciiString;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SerializedRequestTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void childBufferBudgetFailureSurvivesSerializerWrappingOrSuppression(boolean suppress) throws Exception {
        AtomicInteger allocated = new AtomicInteger();
        RuntimeException exhausted =
                TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED).asException();
        SerializedRequest.Allocation allocation = new SerializedRequest.Allocation() {
            public void reserve(int bytes) {
                if (bytes > 2 - allocated.get()) throw exhausted;
                allocated.addAndGet(bytes);
            }

            public void release(int bytes) {
                allocated.addAndGet(-bytes);
            }
        };
        PackableMethod method = mock(PackableMethod.class);
        doAnswer(args -> {
                    SerializedRequest.Buffer output = args.getArgument(1);
                    output.write(new byte[] {1});
                    try (SerializedRequest.Buffer child = output.child()) {
                        child.write(new byte[] {2, 3});
                    } catch (RuntimeException error) {
                        if (!suppress) throw new IOException("Serializer wrapped its output failure", error);
                    }
                    return null;
                })
                .when(method)
                .packRequest(any(), any());
        assertSame(
                exhausted,
                assertThrows(
                        RuntimeException.class,
                        () -> SerializedRequest.encode(method, "value", allocation, () -> false)));
        assertEquals(0, allocated.get(), "No partial encoded request or staged argument may retain capacity");
    }

    @Test
    void cancelledOutputKeepsItsStatusWhenSerializerWrapsTheWriteFailure() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicInteger allocated = new AtomicInteger();
        SerializedRequest.Allocation allocation = new SerializedRequest.Allocation() {
            public void reserve(int bytes) {
                allocated.addAndGet(bytes);
            }

            public void release(int bytes) {
                allocated.addAndGet(-bytes);
            }
        };
        PackableMethod method = mock(PackableMethod.class);
        doAnswer(args -> {
                    SerializedRequest.Buffer output = args.getArgument(1);
                    output.write(new byte[] {1});
                    cancelled.set(true);
                    try {
                        output.write(new byte[] {2});
                    } catch (RuntimeException error) {
                        throw new IOException("Serializer wrapped cancellation", error);
                    }
                    return null;
                })
                .when(method)
                .packRequest(any(), any());
        assertEquals(
                TriRpcStatus.Code.CANCELLED,
                TriRpcStatus.getStatus(assertThrows(
                                RuntimeException.class,
                                () -> SerializedRequest.encode(method, "value", allocation, cancelled::get)))
                        .code);
        assertEquals(0, allocated.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void generatedProtobufStringsAreAdmittedBeforeEncodingWithoutOutputStreamScratch(boolean reflection)
            throws Exception {
        FrameworkModel framework = new FrameworkModel();
        try {
            com.google.protobuf.StringValue message =
                    spy(com.google.protobuf.StringValue.of(new String(new char[8192]).replace('\0', '\u4e2d')));
            PackableMethod method;
            if (reflection) {
                URL url = URL.valueOf("tri://localhost/test", framework.newApplication());
                method = org.apache.dubbo.rpc.protocol.tri.TripleRequestPacker.create(
                        url,
                        new org.apache.dubbo.rpc.model.ReflectionMethodDescriptor(ProtobufService.class.getMethod(
                                "chat",
                                com.google.protobuf.StringValue.class,
                                org.apache.dubbo.common.stream.StreamObserver.class)));
            } else {
                method = new org.apache.dubbo.rpc.model.StubMethodDescriptor(
                        "chat",
                        com.google.protobuf.StringValue.class,
                        com.google.protobuf.StringValue.class,
                        MethodDescriptor.RpcType.SERVER_STREAM,
                        value -> ((com.google.protobuf.StringValue) value).toByteArray(),
                        value -> ((com.google.protobuf.StringValue) value).toByteArray(),
                        com.google.protobuf.StringValue::parseFrom,
                        com.google.protobuf.StringValue::parseFrom);
            }
            int size = message.getSerializedSize();
            java.util.concurrent.atomic.AtomicInteger live = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger limit = new java.util.concurrent.atomic.AtomicInteger(size - 1);
            SerializedRequest.Allocation allocation = new SerializedRequest.Allocation() {
                public void reserve(int count) {
                    if (count > limit.get() - live.get())
                        throw org.apache.dubbo.rpc.TriRpcStatus.fromCode(
                                        org.apache.dubbo.rpc.TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                                .asException();
                    live.addAndGet(count);
                }

                public void release(int count) {
                    live.addAndGet(-count);
                }
            };
            assertThrows(
                    RuntimeException.class, () -> SerializedRequest.encode(method, message, allocation, () -> false));
            assertEquals(0, live.get());
            verify(message, never()).writeTo(any(com.google.protobuf.CodedOutputStream.class));
            verify(message, never()).writeTo(any(java.io.OutputStream.class));
            limit.set(size);
            doAnswer(args -> {
                        assertEquals(size, live.get(), "Admission must precede the protobuf codec and its allocation");
                        return args.callRealMethod();
                    })
                    .when(message)
                    .writeTo(any(com.google.protobuf.CodedOutputStream.class));
            SerializedRequest encoded = SerializedRequest.encode(method, message, allocation, () -> false);
            assertEquals(size, encoded.allocationSize());
            assertEquals(size, live.get());
            assertArrayEquals(message.toByteArray(), encoded.copyBytes());
            verify(message, never()).writeTo(any(java.io.OutputStream.class));
            allocation.release(encoded.allocationSize());
            assertEquals(0, live.get());
        } finally {
            framework.destroy();
        }
    }

    public interface ProtobufService {
        void chat(
                com.google.protobuf.StringValue request,
                org.apache.dubbo.common.stream.StreamObserver<com.google.protobuf.StringValue> response);
    }

    @org.junit.jupiter.api.Test
    void boundedOutputReservesBeforeAllocatingStopsEarlyAndIsSealedWithoutAFullClone() throws Exception {
        PackableMethod method = mock(PackableMethod.class);
        java.util.concurrent.atomic.AtomicInteger live = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger peak = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
        SerializedRequest.Allocation allocation = new SerializedRequest.Allocation() {
            public void reserve(int count) {
                if (count > 16384 - live.get())
                    throw org.apache.dubbo.rpc.TriRpcStatus.fromCode(
                                    org.apache.dubbo.rpc.TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                            .asException();
                peak.accumulateAndGet(live.addAndGet(count), Math::max);
            }

            public void release(int count) {
                live.addAndGet(-count);
            }
        };
        doAnswer(args -> {
                    java.io.OutputStream out = args.getArgument(1);
                    byte[] chunk = new byte[8192];
                    for (int i = 0; i < 10000; i++) {
                        out.write(chunk);
                        writes.incrementAndGet();
                    }
                    return null;
                })
                .when(method)
                .packRequest(any(), any());
        assertEquals(
                org.apache.dubbo.rpc.TriRpcStatus.Code.RESOURCE_EXHAUSTED,
                org.apache.dubbo.rpc.TriRpcStatus.getStatus(assertThrows(
                                RuntimeException.class,
                                () -> SerializedRequest.encode(method, "large", allocation, () -> false)))
                        .code);
        assertEquals(2, writes.get());
        assertEquals(16384, peak.get());
        assertEquals(0, live.get());
        verify(method, never()).packRequest(any());
        byte[] source = {1, 2, 3};
        java.util.concurrent.atomic.AtomicReference<java.io.OutputStream> escaped =
                new java.util.concurrent.atomic.AtomicReference<>();
        doAnswer(args -> {
                    java.io.OutputStream out = args.getArgument(1);
                    escaped.set(out);
                    out.write(source);
                    return null;
                })
                .when(method)
                .packRequest(any(), any());
        SerializedRequest retained = SerializedRequest.encode(method, "small", allocation, () -> false);
        source[0] = 99;
        assertArrayEquals(new byte[] {1, 2, 3}, retained.copyBytes());
        assertEquals(3, live.get(), "Successful encoding retains just the owned chunks; no clone allocation");
        assertThrows(IllegalStateException.class, () -> escaped.get().write(99));
    }

    @org.junit.jupiter.api.Test
    void transportCopyMustReserveCapacityBeforeAllocatingAndRetainsItUntilWriteCompletion() throws Exception {
        java.util.concurrent.atomic.AtomicInteger live = new java.util.concurrent.atomic.AtomicInteger();
        SerializedRequest.Allocation allocation = new SerializedRequest.Allocation() {
            public void reserve(int bytes) {
                if (bytes > 16384 - live.get())
                    throw org.apache.dubbo.rpc.TriRpcStatus.fromCode(
                                    org.apache.dubbo.rpc.TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                            .asException();
                live.addAndGet(bytes);
            }

            public void release(int bytes) {
                live.addAndGet(-bytes);
            }
        };
        PackableMethod method = mock(PackableMethod.class);
        doAnswer(args -> {
                    ((java.io.OutputStream) args.getArgument(1)).write(new byte[8192]);
                    return null;
                })
                .when(method)
                .packRequest(any(), any());
        SerializedRequest request = SerializedRequest.encode(method, "request", allocation, () -> false);
        allocation.reserve(4096);
        assertThrows(RuntimeException.class, request::reserveForSend);
        assertEquals(12288, live.get());
        allocation.release(4096);
        SerializedRequest.SendReservation copy = request.reserveForSend();
        assertEquals(16384, live.get());
        allocation.release(8192); // The deferred gate releases its marker, but the transport still owns its copy.
        assertEquals(8192, live.get());
        copy.close();
        copy.close();
        assertEquals(0, live.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void encodedRequestIsImmutableAcrossPackerAndTransportAndIsNeverReencoded(boolean mutateCompression)
            throws Exception {
        byte[] ownedByPacker = new byte[] {1, 2, 3};
        PackableMethod packer = mock(PackableMethod.class);
        Object pojo = new Object();
        doAnswer(args -> {
                    ((java.io.OutputStream) args.getArgument(1)).write(ownedByPacker);
                    return null;
                })
                .when(packer)
                .packRequest(eq(pojo), any());
        SerializedRequest encoded = SerializedRequest.encode(packer, pojo);
        ownedByPacker[0] = 9;
        assertEquals(3, encoded.size());
        assertArrayEquals(new byte[] {1, 2, 3}, encoded.copyBytes());
        byte[] escaped = encoded.copyBytes();
        escaped[1] = 9;
        assertArrayEquals(new byte[] {1, 2, 3}, encoded.copyBytes());
        assertSame(encoded, SerializedRequest.encode(packer, encoded));

        FrameworkModel framework = mock(FrameworkModel.class);
        ClientStreamFactory factory = mock(ClientStreamFactory.class);
        ClientStream stream = mock(ClientStream.class);
        when(framework.getActivateExtensions(ClientStreamFactory.class)).thenReturn(Collections.singletonList(factory));
        when(factory.createClientStream(any(), any(), any(), any(), any())).thenReturn(stream);
        when(stream.allocator()).thenReturn(UnpooledByteBufAllocator.DEFAULT);
        List<byte[]> framed = new ArrayList<>();
        doAnswer(args -> {
                    ByteBuf frame = args.getArgument(0);
                    byte[] wire = new byte[frame.readableBytes()];
                    frame.readBytes(wire);
                    frame.release();
                    framed.add(wire);
                    return ImmediateEventExecutor.INSTANCE.newSucceededFuture(null);
                })
                .when(stream)
                .sendMessage(any(ByteBuf.class));
        TripleClientCall call = new TripleClientCall(
                mock(AbstractConnectionClient.class), Runnable::run, framework, mock(TripleWriteQueue.class));
        RequestMetadata metadata = new RequestMetadata();
        metadata.packableMethod = packer;
        metadata.method = mock(MethodDescriptor.class);
        when(metadata.method.getMethodName()).thenReturn("chat");
        metadata.scheme = AsciiString.cached("http");
        metadata.address = "localhost";
        metadata.service = "test";
        metadata.compressor = Identity.IDENTITY;
        if (mutateCompression) {
            Compressor compressor = mock(Compressor.class);
            when(compressor.getMessageEncoding()).thenReturn("mutating-test");
            when(compressor.compressInto(any())).thenAnswer(args -> {
                OutputStream sink = args.getArgument(0);
                return new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        sink.write(b ^ 0x55); // a compressor transforms what it is given, never the retained chunks
                    }
                };
            });
            metadata.compressor = compressor;
        }
        call.start(metadata, mock(ClientCall.Listener.class));
        call.sendMessage(encoded);
        call.sendMessage(encoded);
        assertEquals(2, framed.size());
        for (byte[] wire : framed) {
            // header: compressed flag and length, then the payload
            assertEquals(mutateCompression ? 1 : 0, wire[0]);
            assertEquals(3, wire[4]);
            for (int i = 0; i < 3; i++) {
                assertEquals((byte) (mutateCompression ? (i + 1) ^ 0x55 : i + 1), wire[5 + i]);
            }
        }
        assertArrayEquals(new byte[] {1, 2, 3}, encoded.copyBytes());
        verify(packer, times(1)).packRequest(eq(pojo), any());
        verify(packer, never()).packRequest(eq(encoded), any());
        // Ordinary callers still use the original packRequest path.
        when(packer.packRequest("ordinary")).thenReturn(new byte[] {1, 2, 3});
        call.sendMessage("ordinary");
        verify(packer).packRequest("ordinary");
    }
}

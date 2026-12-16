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

import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.protocol.tri.TripleRequestPacker;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Message;
import io.netty.buffer.ByteBuf;

/** Immutable request bytes. Bounded encoding owns chunks, with no full-message encode/clone peak. */
public final class SerializedRequest {
    private final byte[][] chunks;
    private final int size;
    private final Allocation allocation;

    private SerializedRequest(byte[][] chunks, int size, Allocation allocation) {
        this.chunks = chunks;
        this.size = size;
        this.allocation = allocation;
    }

    public static SerializedRequest encode(PackableMethod method, Object message) throws Exception {
        if (message instanceof SerializedRequest) return (SerializedRequest) message;
        return encode(
                method,
                message,
                new Allocation() {
                    private int bytes;

                    public synchronized void reserve(int count) {
                        if (count > 4 * 1024 * 1024 - bytes)
                            throw TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                                    .withDescription("Deferred Triple encoding allocation limit exceeded")
                                    .asException();
                        bytes += count;
                    }

                    public synchronized void release(int count) {
                        bytes -= count;
                    }
                },
                () -> false);
    }

    public interface Allocation {
        void reserve(int bytes);

        void release(int bytes);

        default AutoCloseable reserveCopy(int bytes) {
            reserve(bytes);
            return () -> release(bytes);
        }
    }

    public static SerializedRequest encode(
            PackableMethod method, Object message, Allocation allocation, BooleanSupplier cancelled) throws Exception {
        if (message instanceof SerializedRequest) return (SerializedRequest) message;
        Buffer output = new Buffer(allocation, cancelled, new AtomicReference<>());
        try {
            output.checkOpen();
            TripleRequestPacker.writeBounded(method, message, output);
            output.checkOpen();
            output.sealed = true;
            return new SerializedRequest(output.chunks.toArray(new byte[0][]), output.size, allocation);
        } catch (Throwable error) {
            output.close();
            // A serializer may wrap a failed output write or even catch it and return.
            // Preserve the buffer's original admission/cancellation failure, including child staging.
            if (!(error instanceof Error) && output.failure.get() != null) throw output.failure.get();
            throw error;
        }
    }

    public int size() {
        return size;
    }

    public int allocationSize() {
        int capacity = 0;
        for (byte[] chunk : chunks) capacity += chunk.length;
        return capacity;
    }

    /** Write the bytes into a frame buffer. No array copy of the request is made. */
    public void writeTo(ByteBuf out) {
        int left = size;
        for (byte[] chunk : chunks) {
            int length = Math.min(left, chunk.length);
            out.writeBytes(chunk, 0, length);
            left -= length;
        }
    }

    /** Write the bytes into a stream, such as a compressor. No array copy of the request is made. */
    public void writeTo(OutputStream out) throws IOException {
        int left = size;
        for (byte[] chunk : chunks) {
            int length = Math.min(left, chunk.length);
            out.write(chunk, 0, length);
            left -= length;
        }
    }

    /**
     * Reserve the allocation budget for the time the frame is in flight, as {@link #copyForSend()} does for its
     * array. The bytes themselves are written into the frame, so the returned copy has no array.
     */
    ByteCopy reserveForSend() throws Exception {
        return new ByteCopy(null, allocation == null ? () -> {} : allocation.reserveCopy(size));
    }

    ByteCopy copyForSend() throws Exception {
        AutoCloseable reservation = allocation == null ? () -> {} : allocation.reserveCopy(size);
        try {
            return new ByteCopy(copyBytes(), reservation);
        } catch (Throwable error) {
            reservation.close();
            throw error;
        }
    }

    static final class ByteCopy implements AutoCloseable {
        /** The copy, or null when only the allocation budget is held. */
        final byte[] bytes;

        private final AutoCloseable reservation;
        private final java.util.concurrent.atomic.AtomicBoolean closed =
                new java.util.concurrent.atomic.AtomicBoolean();

        ByteCopy(byte[] bytes, AutoCloseable reservation) {
            this.bytes = bytes;
            this.reservation = reservation;
        }

        public void close() {
            if (closed.compareAndSet(false, true)) {
                try {
                    reservation.close();
                } catch (Exception error) {
                    throw new IllegalStateException(error);
                }
            }
        }
    }

    // Compressors/transports may mutate their input; retained chunks are never exposed.
    byte[] copyBytes() {
        byte[] result = new byte[size];
        int offset = 0;
        for (byte[] chunk : chunks) {
            int length = Math.min(chunk.length, size - offset);
            System.arraycopy(chunk, 0, result, offset, length);
            offset += length;
        }
        return result;
    }

    /** Also used for wrapper argument staging: temporary buffers share the same allocation budget. */
    public static final class Buffer extends OutputStream {
        private static final int CHUNK = 8192;
        private final Allocation allocation;
        private final BooleanSupplier cancelled;
        private final AtomicReference<RuntimeException> failure;
        private final List<byte[]> chunks = new ArrayList<>();
        private int size;
        private int capacity;
        private int lastUsed;
        private boolean sealed;

        private Buffer(Allocation allocation, BooleanSupplier cancelled, AtomicReference<RuntimeException> failure) {
            this.allocation = allocation;
            this.cancelled = cancelled;
            this.failure = failure;
        }

        public Buffer child() {
            checkOpen();
            return new Buffer(allocation, cancelled, failure);
        }

        public int size() {
            return size;
        }

        public void writeProtobuf(Message message) throws java.io.IOException {
            checkOpen();
            if (!chunks.isEmpty()) throw new IllegalStateException("Protobuf encoding requires an empty output");
            int length = message.getSerializedSize();
            reserve(length);
            byte[] bytes;
            try {
                bytes = new byte[length];
            } catch (Throwable error) {
                allocation.release(length);
                throw error;
            }
            chunks.add(bytes);
            capacity = length;
            // OutputStreamEncoder allocates a potentially message-sized UTF-8 scratch array.
            // A pre-admitted flat encoder writes directly into the retained allocation instead.
            CodedOutputStream wire = CodedOutputStream.newInstance(bytes);
            message.writeTo(wire);
            wire.checkNoSpaceLeft();
            checkOpen();
            size = length;
            lastUsed = length;
        }

        public void writeTo(OutputStream output) throws java.io.IOException {
            checkOpen();
            int left = size;
            for (byte[] chunk : chunks) {
                int length = Math.min(left, chunk.length);
                output.write(chunk, 0, length);
                left -= length;
            }
        }

        private void checkOpen() {
            if (failure.get() != null) throw failure.get();
            if (sealed) throw new IllegalStateException("Encoded request output has been sealed");
            if (cancelled.getAsBoolean()) {
                failure.compareAndSet(null, TriRpcStatus.CANCELLED.asException());
                throw failure.get();
            }
        }

        private void reserve(int length) {
            checkOpen();
            try {
                allocation.reserve(length);
            } catch (RuntimeException error) {
                failure.compareAndSet(null, error);
                throw failure.get();
            }
        }

        private byte[] writable(int requested) {
            checkOpen();
            if (!chunks.isEmpty() && lastUsed < chunks.get(chunks.size() - 1).length)
                return chunks.get(chunks.size() - 1);
            int length = Math.min(CHUNK, Math.max(1, requested));
            // Admission precedes allocation, including all wrapper temporary storage.
            reserve(length);
            byte[] chunk;
            try {
                chunk = new byte[length];
            } catch (Throwable error) {
                allocation.release(length);
                throw error;
            }
            chunks.add(chunk);
            capacity += length;
            lastUsed = 0;
            return chunk;
        }

        @Override
        public void write(int value) {
            byte[] chunk = writable(CHUNK);
            chunk[lastUsed++] = (byte) value;
            size++;
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
            if (offset < 0 || length < 0 || offset > bytes.length - length) throw new IndexOutOfBoundsException();
            checkOpen();
            while (length > 0) {
                byte[] chunk = writable(length);
                int count = Math.min(length, chunk.length - lastUsed);
                System.arraycopy(bytes, offset, chunk, lastUsed, count);
                lastUsed += count;
                size += count;
                offset += count;
                length -= count;
            }
        }

        @Override
        public void close() {
            if (sealed) return;
            sealed = true;
            chunks.clear();
            allocation.release(capacity);
            capacity = 0;
        }
    }
}

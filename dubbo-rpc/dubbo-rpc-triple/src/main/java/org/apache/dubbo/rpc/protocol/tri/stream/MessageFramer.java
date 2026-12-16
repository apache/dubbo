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

import org.apache.dubbo.common.io.StreamUtils;
import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;
import org.apache.dubbo.rpc.protocol.tri.compressor.Identity;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufOutputStream;

/**
 * Encodes one message into the bytes that go on the wire, on the calling thread.
 * The write queue then only moves a finished {@link ByteBuf} to the event loop, so compression never
 * runs on an I/O thread (the same split as grpc-java's {@code MessageFramer}).
 *
 * <p>gRPC message frame format:
 * <pre>
 * +----------------------+
 * | Compressed-Flag (1B) |  0 = uncompressed, 1 = compressed
 * +----------------------+
 * | Message-Length  (4B) |  big-endian unsigned integer, payload length after compression
 * +----------------------+
 * | Message Data    (N)  |  compressed or uncompressed payload
 * +----------------------+
 * </pre>
 */
public final class MessageFramer {

    public static final int HEADER_LENGTH = 5;

    private static final int LENGTH_OFFSET = 1;

    private MessageFramer() {}

    /**
     * Build a gRPC frame: compressed flag, payload length, payload.
     *
     * @param message raw (uncompressed) message, read to its end and not closed
     * @param size    exact size of the raw message in bytes
     * @return a buffer owned by the caller
     */
    public static ByteBuf grpcFrame(ByteBufAllocator alloc, InputStream message, int size, Compressor compressor)
            throws IOException {
        boolean compressed = isCompressing(compressor);
        ByteBuf buf = allocate(alloc, HEADER_LENGTH, size, compressed);
        try {
            buf.writeByte(compressed ? 1 : 0);
            buf.writeInt(0); // the length is known only after compression
            writePayload(buf, message, size, compressor);
            buf.setInt(LENGTH_OFFSET, buf.readableBytes() - HEADER_LENGTH);
            return buf;
        } catch (Throwable t) {
            buf.release();
            throw t;
        }
    }

    /**
     * Build a plain HTTP body: the payload without a frame header.
     *
     * @see #grpcFrame
     */
    public static ByteBuf httpBody(ByteBufAllocator alloc, InputStream message, int size, Compressor compressor)
            throws IOException {
        ByteBuf buf = allocate(alloc, 0, size, isCompressing(compressor));
        try {
            writePayload(buf, message, size, compressor);
            return buf;
        } catch (Throwable t) {
            buf.release();
            throw t;
        }
    }

    private static boolean isCompressing(Compressor compressor) {
        return !Identity.MESSAGE_ENCODING.equals(compressor.getMessageEncoding());
    }

    /** Identity output has a known size. A compressed size is not known up front, so that buffer grows. */
    private static ByteBuf allocate(ByteBufAllocator alloc, int headerLength, int size, boolean compressed) {
        return compressed ? alloc.buffer() : alloc.buffer(headerLength + size);
    }

    private static void writePayload(ByteBuf buf, InputStream message, int size, Compressor compressor)
            throws IOException {
        if (size == 0) {
            return; // an empty message stays empty: compressors would add a header and trailer
        }
        try (ByteBufOutputStream bbos = new ByteBufOutputStream(buf);
                OutputStream out = compressor.decorate(bbos)) {
            StreamUtils.copy(message, out);
        }
    }
}

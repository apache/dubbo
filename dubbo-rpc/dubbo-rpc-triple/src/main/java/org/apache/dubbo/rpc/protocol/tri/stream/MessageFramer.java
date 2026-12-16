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

    private static final int LENGTH_FIELD_OFFSET = 1;

    private MessageFramer() {}

    /**
     * @param alloc      allocator of the channel that will write the frame
     * @param message    raw (uncompressed) message, consumed and closed by this method
     * @param size       exact size of the raw message in bytes
     * @param compressor compressor to apply
     * @param grpcFrame  {@code true} to prepend the gRPC frame header, {@code false} for a plain HTTP body
     * @return a buffer owned by the caller
     */
    public static ByteBuf frame(
            ByteBufAllocator alloc, InputStream message, int size, Compressor compressor, boolean grpcFrame)
            throws IOException {
        boolean identity = Identity.MESSAGE_ENCODING.equals(compressor.getMessageEncoding());
        try (InputStream in = message) {
            // Identity output has a known size. A compressed size is not known up front, so the buffer grows.
            ByteBuf buf = identity ? alloc.buffer((grpcFrame ? HEADER_LENGTH : 0) + size) : alloc.buffer();
            try {
                if (grpcFrame) {
                    buf.writeByte(identity ? 0 : 1);
                    // placeholder, patched once the compressed size is known
                    buf.writeInt(0);
                }
                // An empty message stays an empty payload: compressors would add a header and trailer.
                if (size > 0) {
                    try (ByteBufOutputStream bbos = new ByteBufOutputStream(buf);
                            OutputStream out = compressor.decorate(bbos)) {
                        StreamUtils.copy(in, out);
                    }
                }
                if (grpcFrame) {
                    buf.setInt(LENGTH_FIELD_OFFSET, buf.writerIndex() - HEADER_LENGTH);
                }
                return buf;
            } catch (Throwable t) {
                buf.release();
                throw t;
            }
        }
    }
}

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

import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;
import org.apache.dubbo.rpc.protocol.tri.compressor.Identity;

import java.io.IOException;
import java.io.OutputStream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufOutputStream;

/**
 * Builds the bytes that go on the wire for one message, on the calling thread. The write queue then only moves the
 * finished {@link ByteBuf} to the event loop, so no serialization or compression runs on an I/O thread (the same
 * split as grpc-java's {@code MessageFramer}).
 *
 * <p>The message is written once, into the buffer that the transport writes. Without compression a {@link
 * MessagePayload} serializes straight into it. With compression the serializer feeds the compressor, which writes
 * straight into it. No array holds the whole message or the whole compressed message.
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
    private static final int UNKNOWN_SIZE = 256;
    // The compression ratio is unknown, so start small and let the buffer grow.
    private static final int MAX_COMPRESSED_START = 8192;

    private MessageFramer() {}

    /** A finished frame and the size its message had before compression. */
    public static final class Framed {
        private final ByteBuf buf;
        private final int uncompressedSize;

        private Framed(ByteBuf buf, int uncompressedSize) {
            this.buf = buf;
            this.uncompressedSize = uncompressedSize;
        }

        /** The frame. The owner must release it or hand it on. */
        public ByteBuf buf() {
            return buf;
        }

        /** Size of the message before compression, without the frame header. */
        public int uncompressedSize() {
            return uncompressedSize;
        }
    }

    /**
     * A gRPC frame: compressed flag, length, payload.
     *
     * @throws Exception if the payload cannot be written or compressed; the buffer is released then
     */
    public static Framed frameGrpc(ByteBufAllocator alloc, MessagePayload payload, Compressor compressor)
            throws Exception {
        return frame(alloc, payload, compressor, true);
    }

    /**
     * A plain HTTP body: the payload without a frame header.
     *
     * @throws Exception if the payload cannot be written or compressed; the buffer is released then
     */
    public static Framed frameHttpBody(ByteBufAllocator alloc, MessagePayload payload, Compressor compressor)
            throws Exception {
        return frame(alloc, payload, compressor, false);
    }

    private static Framed frame(
            ByteBufAllocator alloc, MessagePayload payload, Compressor compressor, boolean grpcHeader)
            throws Exception {
        boolean compressing = !Identity.MESSAGE_ENCODING.equals(compressor.getMessageEncoding());
        int hint = payload.sizeHint();
        int expected = hint < 0 ? UNKNOWN_SIZE : hint;
        int header = grpcHeader ? HEADER_LENGTH : 0;
        ByteBuf buf = alloc.buffer(header + (compressing ? Math.min(expected, MAX_COMPRESSED_START) : expected));
        try {
            if (grpcHeader) {
                buf.writeByte(compressing ? 1 : 0);
                buf.writeInt(0); // the length is known only after the payload is written
            }
            int uncompressedSize =
                    compressing ? writeCompressed(buf, payload, compressor) : writeIdentity(buf, payload);
            if (grpcHeader) {
                buf.setInt(LENGTH_OFFSET, buf.readableBytes() - HEADER_LENGTH);
            }
            return new Framed(buf, uncompressedSize);
        } catch (Throwable t) {
            buf.release();
            throw t;
        }
    }

    private static int writeIdentity(ByteBuf buf, MessagePayload payload) throws Exception {
        int start = buf.writerIndex();
        payload.writeTo(buf);
        return buf.writerIndex() - start;
    }

    private static int writeCompressed(ByteBuf buf, MessagePayload payload, Compressor compressor) throws Exception {
        try (LazyCompressingStream out = new LazyCompressingStream(compressor, new ByteBufOutputStream(buf))) {
            payload.writeTo(out);
            return out.written;
        }
    }

    /**
     * Opens the compressor on the first byte. An empty message then stays empty on the wire, as it does when the
     * whole array is compressed: a compressor would otherwise add a header and a trailer to nothing.
     */
    private static final class LazyCompressingStream extends OutputStream {
        private final Compressor compressor;
        private final OutputStream sink;
        private OutputStream compressing;
        private int written;

        LazyCompressingStream(Compressor compressor, OutputStream sink) {
            this.compressor = compressor;
            this.sink = sink;
        }

        private OutputStream open() {
            if (compressing == null) {
                compressing = compressor.compressInto(sink);
            }
            return compressing;
        }

        @Override
        public void write(int b) throws IOException {
            open().write(b);
            written++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len > 0) {
                open().write(b, off, len);
                written += len;
            }
        }

        @Override
        public void flush() throws IOException {
            if (compressing != null) {
                compressing.flush();
            }
        }

        @Override
        public void close() throws IOException {
            if (compressing != null) {
                compressing.close();
            }
        }
    }
}

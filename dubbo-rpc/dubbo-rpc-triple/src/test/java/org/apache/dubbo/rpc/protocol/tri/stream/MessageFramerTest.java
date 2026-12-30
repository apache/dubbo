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
import org.apache.dubbo.rpc.protocol.tri.compressor.Gzip;
import org.apache.dubbo.rpc.protocol.tri.compressor.Identity;
import org.apache.dubbo.rpc.protocol.tri.compressor.Snappy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The frame length field holds the payload length after compression. A wrong value corrupts every later
 * frame on the connection, so each encoding is checked against the bytes a peer would decode.
 */
class MessageFramerTest {

    private static final byte[] PAYLOAD =
            "hello zero copy hello zero copy hello zero copy".getBytes(StandardCharsets.UTF_8);

    private static final ByteBufAllocator ALLOC = UnpooledByteBufAllocator.DEFAULT;

    private static byte[] bytes(ByteBuf buf) {
        byte[] out = new byte[buf.readableBytes()];
        buf.readBytes(out);
        return out;
    }

    private static MessageFramer.Framed frame(byte[] payload, Compressor compressor, boolean grpc) throws Exception {
        MessagePayload message = MessagePayloads.bytes(payload);
        return grpc
                ? MessageFramer.frameGrpc(ALLOC, message, compressor)
                : MessageFramer.frameHttpBody(ALLOC, message, compressor);
    }

    @Test
    void identityFrameIsFlagLengthAndPayload() throws Exception {
        MessageFramer.Framed framed = frame(PAYLOAD, Identity.IDENTITY, true);
        ByteBuf buf = framed.buf();
        assertEquals(PAYLOAD.length, framed.uncompressedSize());
        assertEquals(0, buf.readByte());
        assertEquals(PAYLOAD.length, buf.readInt());
        assertArrayEquals(PAYLOAD, bytes(buf));
        buf.release();
    }

    @Test
    void gzipLengthIsTheCompressedLengthAndPayloadSizeIsTheRawLength() throws Exception {
        MessageFramer.Framed framed = frame(PAYLOAD, new Gzip(), true);
        ByteBuf buf = framed.buf();
        assertEquals(PAYLOAD.length, framed.uncompressedSize());
        assertEquals(1, buf.readByte());
        int length = buf.readInt();
        assertEquals(length, buf.readableBytes());
        assertArrayEquals(PAYLOAD, StreamUtils.readBytes(new GZIPInputStream(new ByteArrayInputStream(bytes(buf)))));
        buf.release();
    }

    @Test
    void snappyKeepsTheRawBlockFormatOfCompress() throws Exception {
        MessageFramer.Framed framed = frame(PAYLOAD, new Snappy(), true);
        ByteBuf buf = framed.buf();
        buf.skipBytes(MessageFramer.HEADER_LENGTH);
        assertArrayEquals(PAYLOAD, org.xerial.snappy.Snappy.uncompress(bytes(buf)));
        buf.release();
    }

    @Test
    void emptyMessageStaysEmptyEvenWhenCompressed() throws Exception {
        MessageFramer.Framed framed = frame(new byte[0], new Gzip(), true);
        ByteBuf buf = framed.buf();
        assertEquals(0, framed.uncompressedSize());
        assertEquals(MessageFramer.HEADER_LENGTH, buf.readableBytes());
        assertEquals(1, buf.readByte());
        assertEquals(0, buf.readInt());
        buf.release();
    }

    @Test
    void httpBodyHasNoHeader() throws Exception {
        ByteBuf plain = frame(PAYLOAD, Identity.IDENTITY, false).buf();
        assertArrayEquals(PAYLOAD, bytes(plain));
        plain.release();

        ByteBuf gzip = frame(PAYLOAD, new Gzip(), false).buf();
        assertArrayEquals(PAYLOAD, StreamUtils.readBytes(new GZIPInputStream(new ByteArrayInputStream(bytes(gzip)))));
        gzip.release();
    }

    @Test
    void bufferGrowsWhenTheHintIsTooSmall() throws Exception {
        byte[] big = new byte[100_000];
        for (int i = 0; i < big.length; i++) {
            big[i] = (byte) i;
        }
        MessagePayload lying = new MessagePayload() {
            @Override
            public int sizeHint() {
                return 16;
            }

            @Override
            public void writeTo(ByteBuf out) {
                out.writeBytes(big);
            }

            @Override
            public void writeTo(OutputStream out) throws IOException {
                out.write(big);
            }
        };
        ByteBuf buf = MessageFramer.frameGrpc(ALLOC, lying, Identity.IDENTITY).buf();
        buf.skipBytes(MessageFramer.HEADER_LENGTH);
        assertArrayEquals(big, bytes(buf));
        buf.release();
    }

    @Test
    void identityWritesIntoTheFrameWithoutAnotherCopy() throws Exception {
        // The payload must see the very buffer that is sent, not a staging array.
        AtomicReference<ByteBuf> seen = new AtomicReference<>();
        MessagePayload payload = new MessagePayload() {
            @Override
            public int sizeHint() {
                return 4;
            }

            @Override
            public void writeTo(ByteBuf out) {
                seen.set(out);
                out.writeInt(7);
            }

            @Override
            public void writeTo(OutputStream out) {
                throw new AssertionError("an identity frame must not take the stream path");
            }
        };
        MessageFramer.Framed framed = MessageFramer.frameGrpc(ALLOC, payload, Identity.IDENTITY);
        assertEquals(framed.buf(), seen.get());
        framed.buf().release();
    }

    @Test
    void failingPayloadReleasesTheBuffer() {
        AtomicReference<ByteBuf> allocated = new AtomicReference<>();
        ByteBufAllocator alloc = mock(ByteBufAllocator.class);
        when(alloc.buffer(anyInt())).thenAnswer(invocation -> {
            allocated.set(Unpooled.buffer((int) invocation.getArgument(0)));
            return allocated.get();
        });
        MessagePayload failing = new MessagePayload() {
            @Override
            public int sizeHint() {
                return 8;
            }

            @Override
            public void writeTo(ByteBuf out) throws IOException {
                throw new IOException("boom");
            }

            @Override
            public void writeTo(OutputStream out) throws IOException {
                throw new IOException("boom");
            }
        };
        assertThrows(IOException.class, () -> MessageFramer.frameGrpc(alloc, failing, Identity.IDENTITY));
        assertEquals(0, allocated.get().refCnt());
    }

    @Test
    void failingCompressorReleasesTheBuffer() {
        AtomicReference<ByteBuf> allocated = new AtomicReference<>();
        ByteBufAllocator alloc = mock(ByteBufAllocator.class);
        when(alloc.buffer(anyInt())).thenAnswer(invocation -> {
            allocated.set(Unpooled.buffer((int) invocation.getArgument(0)));
            return allocated.get();
        });
        Compressor failing = new Identity() {
            @Override
            public String getMessageEncoding() {
                return "failing";
            }

            @Override
            public OutputStream decorate(OutputStream outputStream) {
                return new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        throw new IOException("boom");
                    }
                };
            }
        };
        assertThrows(IOException.class, () -> MessageFramer.frameGrpc(alloc, MessagePayloads.bytes(PAYLOAD), failing));
        assertEquals(0, allocated.get().refCnt());
    }
}

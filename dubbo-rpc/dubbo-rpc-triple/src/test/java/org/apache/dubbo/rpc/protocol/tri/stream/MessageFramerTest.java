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
import org.apache.dubbo.common.io.UnsafeByteArrayInputStream;
import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;
import org.apache.dubbo.rpc.protocol.tri.compressor.Gzip;
import org.apache.dubbo.rpc.protocol.tri.compressor.Identity;
import org.apache.dubbo.rpc.protocol.tri.compressor.Snappy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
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

    @Test
    void identityFrameHasZeroFlagAndPayloadLength() throws IOException {
        ByteBuf buf = MessageFramer.frame(
                ALLOC, new UnsafeByteArrayInputStream(PAYLOAD), PAYLOAD.length, Identity.IDENTITY, true);
        assertEquals(0, buf.readByte());
        assertEquals(PAYLOAD.length, buf.readInt());
        assertArrayEquals(PAYLOAD, bytes(buf));
    }

    @Test
    void gzipFrameLengthIsTheCompressedLength() throws IOException {
        ByteBuf buf = MessageFramer.frame(ALLOC, new ByteArrayInputStream(PAYLOAD), PAYLOAD.length, new Gzip(), true);
        assertEquals(1, buf.readByte());
        int length = buf.readInt();
        assertEquals(length, buf.readableBytes());
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(bytes(buf)))) {
            assertArrayEquals(PAYLOAD, StreamUtils.readBytes(in));
        }
    }

    @Test
    void snappyFrameKeepsTheBlockFormatThePeerDecompressorExpects() throws IOException {
        ByteBuf buf = MessageFramer.frame(ALLOC, new ByteArrayInputStream(PAYLOAD), PAYLOAD.length, new Snappy(), true);
        assertEquals(1, buf.readByte());
        int length = buf.readInt();
        assertEquals(length, buf.readableBytes());
        assertArrayEquals(PAYLOAD, new Snappy().decompress(bytes(buf)));
    }

    @Test
    void emptyIdentityMessageIsAHeaderOnly() throws IOException {
        ByteBuf buf = MessageFramer.frame(ALLOC, new ByteArrayInputStream(new byte[0]), 0, Identity.IDENTITY, true);
        assertEquals(MessageFramer.HEADER_LENGTH, buf.readableBytes());
        assertEquals(0, buf.getByte(0));
        assertEquals(0, buf.getInt(1));
    }

    @Test
    void httpBodyHasNoFrameHeader() throws IOException {
        ByteBuf buf =
                MessageFramer.frame(ALLOC, new ByteArrayInputStream(PAYLOAD), PAYLOAD.length, Identity.IDENTITY, false);
        assertArrayEquals(PAYLOAD, bytes(buf));
    }

    @Test
    void sourceStreamIsClosed() throws IOException {
        boolean[] closed = new boolean[1];
        InputStream source = new ByteArrayInputStream(PAYLOAD) {
            @Override
            public void close() {
                closed[0] = true;
            }
        };
        MessageFramer.frame(ALLOC, source, PAYLOAD.length, Identity.IDENTITY, true);
        assertTrue(closed[0]);
    }

    @Test
    void compressionFailureReleasesTheBuffer() {
        ByteBuf held = Unpooled.buffer();
        ByteBufAllocator alloc = mock(ByteBufAllocator.class);
        when(alloc.buffer()).thenReturn(held);
        when(alloc.buffer(anyInt())).thenReturn(held);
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
        assertThrows(
                IOException.class,
                () -> MessageFramer.frame(alloc, new ByteArrayInputStream(PAYLOAD), PAYLOAD.length, failing, true));
        assertEquals(0, held.refCnt());
    }

    @Test
    void emptyCompressedMessageStaysAnEmptyPayload() throws IOException {
        // peers decoded this as a zero-length compressed frame before; a gzip header would change the bytes
        for (Compressor compressor : new Compressor[] {new Gzip(), new Snappy()}) {
            ByteBuf buf = MessageFramer.frame(ALLOC, new ByteArrayInputStream(new byte[0]), 0, compressor, true);
            assertEquals(MessageFramer.HEADER_LENGTH, buf.readableBytes());
            assertEquals(1, buf.getByte(0));
            assertEquals(0, buf.getInt(1));
        }
    }

    @Test
    void sourceStreamIsClosedWhenTheAllocatorFails() {
        boolean[] closed = new boolean[1];
        InputStream source = new ByteArrayInputStream(PAYLOAD) {
            @Override
            public void close() {
                closed[0] = true;
            }
        };
        ByteBufAllocator alloc = mock(ByteBufAllocator.class);
        when(alloc.buffer(anyInt())).thenThrow(new OutOfMemoryError("test"));
        assertThrows(
                OutOfMemoryError.class,
                () -> MessageFramer.frame(alloc, source, PAYLOAD.length, Identity.IDENTITY, true));
        assertTrue(closed[0]);
    }
}

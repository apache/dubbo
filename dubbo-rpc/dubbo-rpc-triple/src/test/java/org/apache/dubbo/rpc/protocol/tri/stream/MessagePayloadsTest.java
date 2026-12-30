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

import org.apache.dubbo.rpc.model.Pack;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.UnPack;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A custom codec that writes into a stream is written into the frame as it is. One that made its own array, or
 * only has an array, keeps that array: it is the only way to honour what its author wrote.
 */
class MessagePayloadsTest {

    private static final byte[] BYTES = {1, 2, 3, 4};

    /** A Pack that only writes into a stream. The array variant must never be asked for. */
    private static final class StreamOnlyPack implements Pack {
        @Override
        public byte[] pack(Object obj) {
            throw new AssertionError("the array was not needed");
        }

        @Override
        public void pack(Object obj, OutputStream out) throws IOException {
            out.write(BYTES, 0, 2);
            out.write(BYTES, 2, 2);
        }
    }

    private abstract static class BaseMethod implements PackableMethod {
        @Override
        public Pack getResponsePack() {
            return null;
        }

        @Override
        public UnPack getResponseUnpack() {
            return null;
        }

        @Override
        public UnPack getRequestUnpack() {
            return null;
        }
    }

    private static byte[] readable(ByteBuf buf) {
        byte[] out = new byte[buf.readableBytes()];
        buf.readBytes(out);
        return out;
    }

    @Test
    void aPackThatWritesIntoAStreamIsStreamedIntoTheFrame() throws Exception {
        PackableMethod method = new BaseMethod() {
            @Override
            public Pack getRequestPack() {
                return new StreamOnlyPack();
            }
        };
        MessagePayload payload = MessagePayloads.of(method, "request");

        ByteBuf buf = Unpooled.buffer();
        payload.writeTo(buf);
        assertArrayEquals(BYTES, readable(buf));

        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        payload.writeTo(sink);
        assertArrayEquals(BYTES, sink.toByteArray());
        buf.release();
    }

    @Test
    void aMethodThatWritesIntoAStreamItselfIsStreamed() throws Exception {
        PackableMethod method = new BaseMethod() {
            @Override
            public void packRequest(Object request, OutputStream out) throws Exception {
                out.write(BYTES);
            }

            @Override
            public Pack getRequestPack() {
                throw new AssertionError("the method packs itself");
            }
        };
        ByteBuf buf = Unpooled.buffer();
        MessagePayloads.of(method, "request").writeTo(buf);
        assertArrayEquals(BYTES, readable(buf));
        buf.release();
    }

    @Test
    void aMethodWithItsOwnArrayPackingKeepsIt() throws Exception {
        // Its Pack also streams, but the author overrode packRequest(Object) and that is the contract.
        PackableMethod method = new BaseMethod() {
            @Override
            public byte[] packRequest(Object request) {
                return new byte[] {9, 9};
            }

            @Override
            public Pack getRequestPack() {
                return new StreamOnlyPack();
            }
        };
        MessagePayload payload = MessagePayloads.of(method, "request");
        assertEquals(2, payload.sizeHint());
        ByteBuf buf = Unpooled.buffer();
        payload.writeTo(buf);
        assertArrayEquals(new byte[] {9, 9}, readable(buf));
        buf.release();
    }

    @Test
    void aPackWithOnlyAnArrayKeepsTheArrayPath() throws Exception {
        PackableMethod method = new BaseMethod() {
            @Override
            public Pack getRequestPack() {
                return obj -> BYTES;
            }
        };
        MessagePayload payload = MessagePayloads.of(method, "request");
        assertEquals(BYTES.length, payload.sizeHint());
        ByteBuf buf = Unpooled.buffer();
        payload.writeTo(buf);
        assertArrayEquals(BYTES, readable(buf));
        buf.release();
    }
}

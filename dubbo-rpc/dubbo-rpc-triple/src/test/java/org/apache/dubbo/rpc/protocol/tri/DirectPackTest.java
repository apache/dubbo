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
package org.apache.dubbo.rpc.protocol.tri;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.ReflectionMethodDescriptor;
import org.apache.dubbo.rpc.protocol.tri.stream.MessagePayload;
import org.apache.dubbo.rpc.protocol.tri.stream.MessagePayloads;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.StringValue;
import com.google.protobuf.UnknownFieldSet;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The direct packers write the same bytes as the array packers, into the memory of the frame buffer. */
class DirectPackTest {

    public interface Echo {
        String echo(String text, int times);
    }

    private static byte[] readable(ByteBuf buf) {
        byte[] out = new byte[buf.readableBytes()];
        buf.getBytes(buf.readerIndex(), out);
        return out;
    }

    private static StringValue text(int length) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < length; i++) {
            sb.append((char) ('a' + i % 26));
        }
        return StringValue.of(sb.toString());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 100, 5000, 300_000})
    void protobufIsWrittenIntoDirectHeapAndCompositeBuffers(int length) throws Exception {
        StringValue message = text(length);
        CompositeByteBuf composite = Unpooled.compositeBuffer();
        composite.addComponent(true, Unpooled.buffer(4));
        for (ByteBuf buf : new ByteBuf[] {
            PooledByteBufAllocator.DEFAULT.directBuffer(8), Unpooled.buffer(8), composite,
        }) {
            buf.writeBytes(new byte[] {9, 9, 9}); // the bytes before the message stay as they are
            ProtobufWriter.write(message, buf);
            assertEquals(3 + message.getSerializedSize(), buf.readableBytes());
            byte[] wire = readable(buf);
            assertArrayEquals(new byte[] {9, 9, 9}, java.util.Arrays.copyOf(wire, 3));
            assertArrayEquals(message.toByteArray(), java.util.Arrays.copyOfRange(wire, 3, wire.length));
            buf.release();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {15, 16})
    void stringFieldMatchesProtobufAcrossTagSizeBoundary(int field) throws Exception {
        String value = "abc";
        byte[] expected = new byte[CodedOutputStream.computeStringSize(field, value)];
        CodedOutputStream encoder = CodedOutputStream.newInstance(expected);
        encoder.writeString(field, value);
        encoder.checkNoSpaceLeft();

        ByteBuf buf = Unpooled.buffer();
        try {
            ProtobufWriter.writeString(buf, field, value);
            assertArrayEquals(expected, readable(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void pbArrayPackerMatchesItsArrayForSingleAndWrappedArguments() throws Exception {
        StringValue message = text(1000);
        PbArrayPacker single = new PbArrayPacker(true);
        ByteBuf buf = PooledByteBufAllocator.DEFAULT.directBuffer();
        single.packTo(message, buf);
        assertArrayEquals(single.pack(message), readable(buf));
        assertEquals(message.getSerializedSize(), single.sizeHint(message));
        buf.release();

        PbArrayPacker first = new PbArrayPacker(false);
        ByteBuf other = Unpooled.buffer();
        first.packTo(new Object[] {message}, other);
        assertArrayEquals(message.toByteArray(), readable(other));
        other.release();
    }

    private PackableMethod echoMethod() throws Exception {
        MethodDescriptor descriptor =
                new ReflectionMethodDescriptor(Echo.class.getMethod("echo", String.class, int.class));
        URL url = URL.valueOf("tri://127.0.0.1:1/" + Echo.class.getName());
        return new ReflectionPackableMethod(descriptor, url, "hessian2", Collections.singleton("hessian2"));
    }

    @Test
    void wrapperIsWrittenIntoTheFrameAndEveryParserReadsIt() throws Exception {
        PackableMethod method = echoMethod();
        Object[] arguments = {text(3000).getValue(), 7};
        MessagePayload payload = MessagePayloads.of(method, arguments);

        ByteBuf buf = PooledByteBufAllocator.DEFAULT.directBuffer(8);
        payload.writeTo(buf);
        byte[] direct = readable(buf);
        byte[] reference = method.packRequest(arguments);

        TripleCustomerProtocolWrapper.TripleRequestWrapper parsed =
                TripleCustomerProtocolWrapper.TripleRequestWrapper.parseFrom(direct);
        TripleCustomerProtocolWrapper.TripleRequestWrapper expected =
                TripleCustomerProtocolWrapper.TripleRequestWrapper.parseFrom(reference);
        assertEquals(expected.getSerializeType(), parsed.getSerializeType());
        assertEquals(expected.getArgTypes(), parsed.getArgTypes());
        assertEquals(expected.getArgs().size(), parsed.getArgs().size());
        for (int i = 0; i < expected.getArgs().size(); i++) {
            assertArrayEquals(expected.getArgs().get(i), parsed.getArgs().get(i));
        }

        // A stock protobuf parser (other languages use one) reads the fixed width length slots as well.
        UnknownFieldSet fields = UnknownFieldSet.parseFrom(direct);
        List<ByteString> args = fields.getField(2).getLengthDelimitedList();
        assertEquals(2, args.size());
        assertArrayEquals(expected.getArgs().get(0), args.get(0).toByteArray());
        assertEquals(
                "hessian4", fields.getField(1).getLengthDelimitedList().get(0).toString(StandardCharsets.UTF_8.name()));
        // the only difference to the array encoding is that every argument length takes 5 bytes
        int padding = 0;
        for (byte[] arg : expected.getArgs()) {
            padding += 5 - CodedOutputStream.computeUInt32SizeNoTag(arg.length);
        }
        assertEquals(reference.length + padding, direct.length);
        buf.release();
    }

    @Test
    void wrapperStreamedToACompressorParsesToTheSameMessage() throws Exception {
        PackableMethod method = echoMethod();
        Object[] arguments = {text(3000).getValue(), 7};
        java.io.ByteArrayOutputStream sink = new java.io.ByteArrayOutputStream();
        MessagePayloads.of(method, arguments).writeTo(sink);

        TripleCustomerProtocolWrapper.TripleRequestWrapper parsed =
                TripleCustomerProtocolWrapper.TripleRequestWrapper.parseFrom(sink.toByteArray());
        TripleCustomerProtocolWrapper.TripleRequestWrapper expected =
                TripleCustomerProtocolWrapper.TripleRequestWrapper.parseFrom(method.packRequest(arguments));
        assertEquals(expected.getArgTypes(), parsed.getArgTypes());
        assertEquals(expected.getArgs().size(), parsed.getArgs().size());
        for (int i = 0; i < expected.getArgs().size(); i++) {
            assertArrayEquals(expected.getArgs().get(i), parsed.getArgs().get(i));
        }
    }

    @Test
    void wrapperBufferIsSizedFromThePreviousRequest() throws Exception {
        PackableMethod method = echoMethod();
        Object[] arguments = {text(500).getValue(), 1};
        MessagePayload payload = MessagePayloads.of(method, arguments);
        assertTrue(payload.sizeHint() < 0, "the first request has no estimate");
        ByteBuf buf = Unpooled.buffer();
        payload.writeTo(buf);
        int size = buf.readableBytes();
        assertTrue(MessagePayloads.of(method, arguments).sizeHint() >= size, "the next one is sized from it");
        buf.release();
    }

    @Test
    void customMethodsKeepTheArrayPath() throws Exception {
        PackableMethod custom = new PackableMethodStub();
        MessagePayload payload = MessagePayloads.of(custom, "anything");
        ByteBuf buf = Unpooled.buffer();
        payload.writeTo(buf);
        assertArrayEquals(new byte[] {1, 2, 3}, readable(buf));
        assertEquals(3, payload.sizeHint());
        buf.release();
    }

    private static final class PackableMethodStub implements PackableMethod {
        @Override
        public byte[] packRequest(Object request) {
            return new byte[] {1, 2, 3};
        }

        @Override
        public org.apache.dubbo.rpc.model.Pack getRequestPack() {
            throw new AssertionError("a custom method is asked only for packRequest");
        }

        @Override
        public org.apache.dubbo.rpc.model.Pack getResponsePack() {
            return null;
        }

        @Override
        public org.apache.dubbo.rpc.model.UnPack getResponseUnpack() {
            return null;
        }

        @Override
        public org.apache.dubbo.rpc.model.UnPack getRequestUnpack() {
            return null;
        }
    }
}

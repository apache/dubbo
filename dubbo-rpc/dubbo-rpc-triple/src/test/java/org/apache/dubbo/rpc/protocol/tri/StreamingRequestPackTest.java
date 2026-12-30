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

import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.ReflectionMethodDescriptor;
import org.apache.dubbo.rpc.protocol.tri.h12.grpc.ProtoJsonPackableMethod;
import org.apache.dubbo.rpc.protocol.tri.stream.MessagePayloads;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import com.google.protobuf.StringValue;
import com.google.protobuf.util.JsonFormat;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Codecs that write into a stream give the sender that stream, so the body reaches the frame without being
 * collected in an array first. The bytes must be the ones the array variant returns.
 */
class StreamingRequestPackTest {

    public interface Echo {
        StringValue call(StringValue value);
    }

    private static byte[] written(PackableMethod method, Object request) throws Exception {
        ByteBuf buf = Unpooled.buffer();
        try {
            MessagePayloads.of(method, request).writeTo(buf);
            byte[] bytes = new byte[buf.readableBytes()];
            buf.readBytes(bytes);
            return bytes;
        } finally {
            buf.release();
        }
    }

    @Test
    void protoJsonWritesTheSameBytesAsItsArray() throws Exception {
        MethodDescriptor descriptor = new ReflectionMethodDescriptor(Echo.class.getMethod("call", StringValue.class));
        ProtoJsonPackableMethod method = new ProtoJsonPackableMethod(descriptor);
        // multi-byte characters, so a wrong charset or a lost surrogate pair shows
        StringValue message =
                StringValue.of("héllo \u4e16\u754c \uD83D\uDE00 " + new String(new char[5000]).replace('\0', 'x'));

        byte[] expected = JsonFormat.printer()
                .omittingInsignificantWhitespace()
                .print(message)
                .getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(expected, written(method, new Object[] {message}));
        assertArrayEquals(expected, method.packRequest(new Object[] {message}));
        assertArrayEquals(expected, written(method, message)); // a generated stub passes the message itself
    }

    @Test
    void tripleCodecMethodHandsTheFrameStreamToTheCodec() throws Exception {
        TripleCodec codec = mock(TripleCodec.class);
        doAnswer(args -> {
                    ((OutputStream) args.getArgument(0)).write("{\"a\":1}".getBytes(StandardCharsets.UTF_8));
                    return null;
                })
                .when(codec)
                .encode(any(OutputStream.class), eq("request"), eq(StandardCharsets.UTF_8));
        PackableMethod method = new TripleCodecMethod(codec, mock(MethodDescriptor.class));

        byte[] expected = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(expected, written(method, new Object[] {"request"}));
        assertArrayEquals(expected, method.packRequest("request"));
        assertEquals(expected.length, written(method, "request").length);
    }
}

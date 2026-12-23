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
package org.apache.dubbo.remoting.http12.message.codec;

import org.apache.dubbo.remoting.http12.exception.DecodeException;
import org.apache.dubbo.remoting.http12.exception.EncodeException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import com.google.protobuf.StringValue;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProtobufCodecTest {
    private final ProtobufCodec codec = ProtobufCodec.INSTANCE;

    @Test
    void encodesOneMessageWithNoLengthPrefix() {
        StringValue value = StringValue.of("你好");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        codec.encode(output, value, null);
        assertArrayEquals(value.toByteArray(), output.toByteArray());
        assertEquals(value, codec.decode(new ByteArrayInputStream(output.toByteArray()), StringValue.class, null));
        assertEquals(
                StringValue.getDefaultInstance(),
                codec.decode(new ByteArrayInputStream(new byte[0]), StringValue.class, null));
    }

    @Test
    void rejectsOtherContractsAndMalformedInputs() {
        assertThrows(EncodeException.class, () -> codec.encode(new ByteArrayOutputStream(), "hello", null));
        assertThrows(
                DecodeException.class, () -> codec.decode(new ByteArrayInputStream(new byte[0]), String.class, null));
        assertThrows(
                DecodeException.class,
                () -> codec.decode(new ByteArrayInputStream(new byte[] {0, 0, 0, 0, 0}), StringValue.class, null));
    }
}

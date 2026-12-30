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

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Message;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufOutputStream;

/** Writes protobuf wire format into a {@link ByteBuf}, with no staging array. */
public final class ProtobufWriter {
    /**
     * Width of a length slot. A length-delimited field needs its length before its bytes, but the length of a
     * serializer's output is known only after the serializer ran. So the length gets a fixed width varint slot that
     * {@link #setPaddedVarint} fills in later. Every protobuf parser reads a padded varint.
     */
    public static final int LENGTH_SLOT = 5;

    private ProtobufWriter() {}

    /** The tag of a length-delimited field (wire type 2). */
    public static int lengthDelimitedTag(int field) {
        return (field << 3) | 2;
    }

    /** Write a string field: tag, length, UTF-8 bytes. */
    public static void writeString(ByteBuf out, int field, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeVarint(out, lengthDelimitedTag(field));
        writeVarint(out, bytes.length);
        out.writeBytes(bytes);
    }

    public static void writeVarint(ByteBuf out, int value) {
        while ((value & ~0x7F) != 0) {
            out.writeByte((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.writeByte(value);
    }

    /** Fill the {@link #LENGTH_SLOT} bytes at {@code index} with {@code value} as a varint of exactly that width. */
    public static void setPaddedVarint(ByteBuf out, int index, int value) {
        for (int i = 0; i < LENGTH_SLOT - 1; i++) {
            out.setByte(index + i, (value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.setByte(index + LENGTH_SLOT - 1, value);
    }

    public static void write(Message message, ByteBuf out) throws IOException {
        int size = message.getSerializedSize();
        out.ensureWritable(size);
        if (out.nioBufferCount() != 1) {
            // A composite buffer has no single memory window; the stream encoder stages through a small array.
            message.writeTo(new ByteBufOutputStream(out));
            return;
        }
        int index = out.writerIndex();
        CodedOutputStream encoder = CodedOutputStream.newInstance(out.nioBuffer(index, size));
        message.writeTo(encoder);
        encoder.flush();
        encoder.checkNoSpaceLeft();
        out.writerIndex(index + size);
    }
}

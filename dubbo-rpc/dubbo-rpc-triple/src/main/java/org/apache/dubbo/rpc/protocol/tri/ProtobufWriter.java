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

import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Message;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufOutputStream;

/** Serializes a protobuf message into the memory of a {@link ByteBuf}, with no staging array. */
public final class ProtobufWriter {
    private ProtobufWriter() {}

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

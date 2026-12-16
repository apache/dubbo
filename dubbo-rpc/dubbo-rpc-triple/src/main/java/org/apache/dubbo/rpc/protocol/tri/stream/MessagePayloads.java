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
import org.apache.dubbo.rpc.model.StubMethodDescriptor;
import org.apache.dubbo.rpc.protocol.tri.DirectPack;
import org.apache.dubbo.rpc.protocol.tri.PbArrayPacker;
import org.apache.dubbo.rpc.protocol.tri.ReflectionPackableMethod;
import org.apache.dubbo.rpc.protocol.tri.call.SerializedRequest;

import java.io.IOException;
import java.io.OutputStream;

import com.google.protobuf.Message;
import io.netty.buffer.ByteBuf;

/** The ways a request message reaches a frame. {@link DirectPackPayload} writes the object into the frame. */
public final class MessagePayloads {
    // a generated stub passes the message itself, so it is the single argument
    private static final PbArrayPacker SINGLE_MESSAGE = new PbArrayPacker(true);

    private MessagePayloads() {}

    /**
     * Pick the cheapest source for {@code message}:
     * <ul>
     *   <li>a {@link DirectPack} of the built-in reflection codec: serialize into the frame</li>
     *   <li>a protobuf message of a generated stub: serialize into the frame</li>
     *   <li>anything else, including every custom {@link PackableMethod}: the packed array</li>
     * </ul>
     */
    public static MessagePayload of(PackableMethod method, Object message) throws Exception {
        if (method.getClass() == ReflectionPackableMethod.class) {
            Pack pack = method.getRequestPack();
            return pack instanceof DirectPack
                    ? new DirectPackPayload((DirectPack) pack, message)
                    : bytes(method.packRequest(message));
        }
        if (isGeneratedProtobuf(method, message)) {
            return new DirectPackPayload(SINGLE_MESSAGE, message);
        }
        return bytes(method.packRequest(message));
    }

    public static MessagePayload bytes(byte[] bytes) {
        return new ArrayPayload(bytes);
    }

    public static MessagePayload serialized(SerializedRequest request) {
        return new ChunkedPayload(request);
    }

    /**
     * Generated IDL stubs pack with {@code Message::toByteArray}, which is the protobuf wire format.
     * ceiling: a hand-written stub with another codec for a Message would be mistaken for it. The deferred
     * encoder in {@code TripleRequestPacker#writeBounded} makes the same assumption.
     */
    private static boolean isGeneratedProtobuf(PackableMethod method, Object message) {
        if (method.getClass() != StubMethodDescriptor.class || !(message instanceof Message)) {
            return false;
        }
        Pack pack = method.getRequestPack();
        return pack != null && DEFAULT_STREAM_PACK.get(pack.getClass());
    }

    // Whether a Pack class leaves Pack#pack(Object, OutputStream) alone. Reflection is costly, so once per class.
    private static final ClassValue<Boolean> DEFAULT_STREAM_PACK = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("pack", Object.class, OutputStream.class).getDeclaringClass() == Pack.class;
            } catch (NoSuchMethodException e) {
                return false;
            }
        }
    };

    private static final class ArrayPayload implements MessagePayload {
        private final byte[] bytes;

        ArrayPayload(byte[] bytes) {
            this.bytes = bytes;
        }

        @Override
        public int sizeHint() {
            return bytes.length;
        }

        @Override
        public void writeTo(ByteBuf out) {
            out.writeBytes(bytes);
        }

        @Override
        public void writeTo(OutputStream out) throws IOException {
            out.write(bytes);
        }
    }

    private static final class DirectPackPayload implements MessagePayload {
        private final DirectPack pack;
        private final Object message;

        DirectPackPayload(DirectPack pack, Object message) {
            this.pack = pack;
            this.message = message;
        }

        @Override
        public int sizeHint() {
            return pack.sizeHint(message);
        }

        @Override
        public void writeTo(ByteBuf out) throws Exception {
            pack.packTo(message, out);
        }

        @Override
        public void writeTo(OutputStream out) throws Exception {
            pack.packTo(message, out);
        }
    }

    private static final class ChunkedPayload implements MessagePayload {
        private final SerializedRequest request;

        ChunkedPayload(SerializedRequest request) {
            this.request = request;
        }

        @Override
        public int sizeHint() {
            return request.size();
        }

        @Override
        public void writeTo(ByteBuf out) {
            request.writeTo(out);
        }

        @Override
        public void writeTo(OutputStream out) throws IOException {
            request.writeTo(out);
        }
    }
}

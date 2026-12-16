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
import io.netty.buffer.ByteBufOutputStream;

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
     *   <li>a {@link PackableMethod} that packs into a stream and leaves {@link PackableMethod#packRequest(Object)}
     *       alone: stream into the frame</li>
     *   <li>anything else: the packed array</li>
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
        if (packsToStream(method)) {
            return new StreamPayload(method, message);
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

    /**
     * Whether the method writes its request into a stream and has no array packing of its own. A method that
     * overrides {@code packRequest(Object)} chose how its array is made, so it keeps that path.
     */
    private static boolean packsToStream(PackableMethod method) {
        Class<?> type = method.getClass();
        if (!LEAVES_ARRAY_PACKING.get(type)) {
            return false;
        }
        if (OVERRIDES_STREAM_PACKING.get(type)) {
            return true;
        }
        Pack pack = method.getRequestPack();
        return pack != null && !DEFAULT_STREAM_PACK.get(pack.getClass());
    }

    private static boolean declaredBy(Class<?> type, Class<?> owner, String name, Class<?>... parameters) {
        try {
            return type.getMethod(name, parameters).getDeclaringClass() == owner;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static final ClassValue<Boolean> LEAVES_ARRAY_PACKING = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return declaredBy(type, PackableMethod.class, "packRequest", Object.class);
        }
    };

    private static final ClassValue<Boolean> OVERRIDES_STREAM_PACKING = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return !declaredBy(type, PackableMethod.class, "packRequest", Object.class, OutputStream.class);
        }
    };

    // Whether a Pack class leaves Pack#pack(Object, OutputStream) alone. Reflection is costly, so once per class.
    private static final ClassValue<Boolean> DEFAULT_STREAM_PACK = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return declaredBy(type, Pack.class, "pack", Object.class, OutputStream.class);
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

    private static final class StreamPayload implements MessagePayload {
        private final PackableMethod method;
        private final Object message;

        StreamPayload(PackableMethod method, Object message) {
            this.method = method;
            this.message = message;
        }

        @Override
        public int sizeHint() {
            return -1; // a stream codec does not know its size ahead
        }

        @Override
        public void writeTo(ByteBuf out) throws Exception {
            method.packRequest(message, new ByteBufOutputStream(out));
        }

        @Override
        public void writeTo(OutputStream out) throws Exception {
            method.packRequest(message, out);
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

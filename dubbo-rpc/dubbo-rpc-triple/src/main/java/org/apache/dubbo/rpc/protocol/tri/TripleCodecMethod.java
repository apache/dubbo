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
import org.apache.dubbo.rpc.model.Pack;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.UnPack;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** Bind a configured HTTP entity codec to the request and response types of one unary call. */
final class TripleCodecMethod implements PackableMethod {
    private final TripleCodec codec;
    private final MethodDescriptor method;

    TripleCodecMethod(TripleCodec codec, MethodDescriptor method) {
        this.codec = codec;
        this.method = method;
    }

    private byte[] encode(Object value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        codec.encode(bytes, value, StandardCharsets.UTF_8);
        return bytes.toByteArray();
    }

    private UnPack decoder(Class<?> type) {
        return new UnPack() {
            @Override
            public Object unpack(byte[] bytes) {
                return unpack(new ByteArrayInputStream(bytes));
            }

            @Override
            public Object unpack(InputStream stream) {
                Object value = codec.decode(stream, type, StandardCharsets.UTF_8);
                if (!type.isInstance(value)) throw new IllegalArgumentException("Incompatible Triple codec result");
                return value;
            }
        };
    }

    /** Reflection supplies an argument array. Generated stubs pass the message itself. */
    private static Object message(Object value) {
        return value instanceof Object[] ? ((Object[]) value)[0] : value;
    }

    // The codec writes into a stream. Overriding the stream variant lets the sender give it the frame buffer, so
    // the body is not collected in an array and copied into the frame afterwards.
    private final Pack requestPack = new Pack() {
        @Override
        public byte[] pack(Object value) {
            return encode(message(value));
        }

        @Override
        public void pack(Object value, OutputStream out) {
            codec.encode(out, message(value), StandardCharsets.UTF_8);
        }
    };

    @Override
    public Pack getRequestPack() {
        return requestPack;
    }

    @Override
    public Pack getResponsePack() {
        return this::encode;
    }

    @Override
    public UnPack getRequestUnpack() {
        return decoder(method.getParameterClasses()[0]);
    }

    @Override
    public UnPack getResponseUnpack() {
        return decoder((Class<?>) method.getReturnTypes()[0]);
    }
}

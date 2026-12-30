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
package org.apache.dubbo.rpc.protocol.tri.h12.grpc;

import org.apache.dubbo.remoting.http12.message.codec.JsonPbCodec;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.Pack;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.UnPack;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;

import com.google.protobuf.Message;
import com.google.protobuf.util.JsonFormat;

/** ProtoJSON for one already deframed IDL message. Never interpret Java interface arguments as IDL. */
public final class ProtoJsonPackableMethod implements PackableMethod {
    private static final JsonFormat.Printer PRINTER = JsonFormat.printer().omittingInsignificantWhitespace();

    private final UnPack request;
    private final UnPack response;

    public ProtoJsonPackableMethod(MethodDescriptor descriptor) {
        boolean unary = descriptor.getRpcType() == MethodDescriptor.RpcType.UNARY;
        Class<?>[] inputs = unary ? descriptor.getParameterClasses() : descriptor.getActualRequestTypes();
        Class<?> output = unary ? (Class<?>) descriptor.getReturnTypes()[0] : descriptor.getActualResponseType();
        boolean hasObserver = descriptor.getRpcType() == MethodDescriptor.RpcType.SERVER_STREAM
                && inputs != null
                && inputs.length == 2;
        if (inputs == null
                || (!hasObserver && inputs.length != 1)
                || !Message.class.isAssignableFrom(inputs[0])
                || output == null
                || !Message.class.isAssignableFrom(output)) {
            throw new IllegalArgumentException("gRPC JSON requires a Protobuf request and response");
        }
        request = decoder(inputs[0]);
        response = decoder(output);
    }

    private static UnPack decoder(Class<?> type) {
        return new UnPack() {
            @Override
            public Object unpack(byte[] bytes) {
                return unpack(new ByteArrayInputStream(bytes));
            }

            @Override
            public Object unpack(InputStream stream) {
                return JsonPbCodec.INSTANCE.decode(stream, type, StandardCharsets.UTF_8);
            }
        };
    }

    private static byte[] encode(Object message) throws Exception {
        return PRINTER.print((Message) message).getBytes(StandardCharsets.UTF_8);
    }

    // Reflection supplies an argument array. Generated stubs pass the message itself.
    private static Message message(Object value) {
        return (Message) (value instanceof Object[] ? ((Object[]) value)[0] : value);
    }

    // The printer can append to a writer, so a sender that gives a stream gets the JSON without the whole text
    // and its UTF-8 array being built first. The bytes are the same as encode returns.
    private static final Pack REQUEST_PACK = new Pack() {
        @Override
        public byte[] pack(Object value) throws Exception {
            return encode(message(value));
        }

        @Override
        public void pack(Object value, OutputStream out) throws Exception {
            Writer writer = new OutputStreamWriter(out, StandardCharsets.UTF_8);
            PRINTER.appendTo(message(value), writer);
            writer.flush();
        }
    };

    @Override
    public Pack getRequestPack() {
        return REQUEST_PACK;
    }

    @Override
    public Pack getResponsePack() {
        return ProtoJsonPackableMethod::encode;
    }

    @Override
    public UnPack getRequestUnpack() {
        return request;
    }

    @Override
    public UnPack getResponseUnpack() {
        return response;
    }
}

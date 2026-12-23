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

import org.apache.dubbo.remoting.http12.HttpJsonUtils;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.Pack;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.UnPack;
import org.apache.dubbo.rpc.protocol.tri.TripleContentType;

import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** A Java interface uses its declared argument types, never a type supplied in the JSON body. */
public final class JavaJsonPackableMethod implements PackableMethod {
    private final Type[] parameters;
    private final Type result;
    private final HttpJsonUtils json;

    public static PackableMethod create(MethodDescriptor method, FrameworkModel model) {
        if (method.getRpcType() != MethodDescriptor.RpcType.UNARY || TripleContentType.unaryMessage(method)) {
            return new ProtoJsonPackableMethod(method);
        }
        return new JavaJsonPackableMethod(method, model);
    }

    private JavaJsonPackableMethod(MethodDescriptor method, FrameworkModel model) {
        if (method.getMethod() == null) throw new IllegalArgumentException("JSON requires a declared Java method");
        parameters = method.getMethod().getGenericParameterTypes();
        Type[] types = method.getReturnTypes();
        result = types == null || types.length == 0 ? void.class : types[types.length - 1];
        json = model.getBeanFactory().getOrRegisterBean(HttpJsonUtils.class);
    }

    private static String text(byte[] data) throws CharacterCodingException {
        String value = StandardCharsets.UTF_8
                .newDecoder()
                .decode(ByteBuffer.wrap(data))
                .toString();
        if (value.trim().isEmpty()) throw new IllegalArgumentException("Expected a JSON value");
        return value;
    }

    private byte[] encode(Object value) {
        return (value == null ? "null" : json.toJson(value)).getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public Pack getRequestPack() {
        return value -> {
            Object[] args = (Object[]) value;
            if (args.length != parameters.length) throw new IllegalArgumentException("Invalid JSON argument count");
            return encode(args.length == 1 ? args[0] : args);
        };
    }

    @Override
    public UnPack getRequestUnpack() {
        return bytes -> {
            String body = text(bytes);
            Object[] args = new Object[parameters.length];
            if (args.length == 1) {
                args[0] = json.toJavaObject(body, parameters[0]);
            } else {
                Object parsed = json.toJavaObject(body, Object.class);
                if (!(parsed instanceof List) || ((List<?>) parsed).size() != args.length) {
                    throw new IllegalArgumentException("Expected a JSON array matching the argument count");
                }
                List<?> values = (List<?>) parsed;
                for (int i = 0; i < args.length; i++) {
                    Object value = values.get(i);
                    args[i] = value == null ? null : json.convertObject(value, parameters[i]);
                }
            }
            return args;
        };
    }

    @Override
    public Pack getResponsePack() {
        return this::encode;
    }

    @Override
    public UnPack getResponseUnpack() {
        return bytes -> {
            String value = text(bytes);
            if (result == void.class || result == Void.class) {
                if (!"null".equals(value.trim())) throw new IllegalArgumentException("Expected void JSON response");
                return null;
            }
            return json.toJavaObject(value, result);
        };
    }
}

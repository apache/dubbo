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
import org.apache.dubbo.remoting.http12.message.HttpMessageCodec;
import org.apache.dubbo.remoting.http12.message.MediaType;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;

import com.google.protobuf.Message;
import com.google.protobuf.Parser;

/** One Protobuf message per HTTP entity, without a gRPC envelope. */
public final class ProtobufCodec implements HttpMessageCodec {
    public static final ProtobufCodec INSTANCE = new ProtobufCodec();
    private static final ClassValue<Parser<?>> PARSERS = new ClassValue<Parser<?>>() {
        @Override
        protected Parser<?> computeValue(Class<?> type) {
            try {
                Message instance =
                        (Message) type.getMethod("getDefaultInstance").invoke(null);
                return instance.getParserForType();
            } catch (ReflectiveOperationException e) {
                throw new DecodeException(e);
            }
        }
    };

    private ProtobufCodec() {}

    @Override
    public void encode(OutputStream os, Object data, Charset charset) {
        if (!(data instanceof Message)) {
            throw new EncodeException("application/proto requires a Protobuf message");
        }
        try {
            ((Message) data).writeTo(os);
        } catch (IOException e) {
            throw new EncodeException(e);
        }
    }

    @Override
    public Object decode(InputStream is, Class<?> targetType, Charset charset) {
        if (targetType == null || !Message.class.isAssignableFrom(targetType)) {
            throw new DecodeException("application/proto requires a Protobuf message");
        }
        try {
            return PARSERS.get(targetType).parseFrom(is);
        } catch (IOException e) {
            throw new DecodeException(e);
        }
    }

    @Override
    public MediaType mediaType() {
        return MediaType.APPLICATION_PROTO;
    }
}

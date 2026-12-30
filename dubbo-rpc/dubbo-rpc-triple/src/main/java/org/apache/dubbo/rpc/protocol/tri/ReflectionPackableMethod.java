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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.serialize.MultipleSerialization;
import org.apache.dubbo.common.stream.StreamObserver;
import org.apache.dubbo.config.Constants;
import org.apache.dubbo.remoting.transport.CodecSupport;
import org.apache.dubbo.remoting.utils.UrlUtils;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.Pack;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.UnPack;
import org.apache.dubbo.rpc.model.WrapperUnPack;
import org.apache.dubbo.rpc.protocol.tri.call.SerializedRequest;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.stream.Stream;

import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Message;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;

import static org.apache.dubbo.common.constants.CommonConstants.$ECHO;
import static org.apache.dubbo.common.utils.ProtobufUtils.isProtobufClass;

public class ReflectionPackableMethod implements PackableMethod {

    private static final String GRPC_ASYNC_RETURN_CLASS = "com.google.common.util.concurrent.ListenableFuture";
    private static final String TRI_ASYNC_RETURN_CLASS = "java.util.concurrent.CompletableFuture";
    private static final String REACTOR_RETURN_CLASS = "reactor.core.publisher.Mono";
    private static final String RX_RETURN_CLASS = "io.reactivex.Single";
    private static final String GRPC_STREAM_CLASS = "io.grpc.stub.StreamObserver";
    private static final Pack PB_PACK = o -> ((Message) o).toByteArray();

    private final Pack requestPack;
    private final Pack responsePack;
    private final UnPack requestUnpack;
    private final UnPack responseUnpack;

    private final boolean needWrapper;

    private final Collection<String> allSerialize;

    @Override
    public boolean needWrapper() {
        return this.needWrapper;
    }

    public ReflectionPackableMethod(
            MethodDescriptor method, URL url, String serializeName, Collection<String> allSerialize) {
        Class<?>[] actualRequestTypes;
        Class<?> actualResponseType;
        switch (method.getRpcType()) {
            case CLIENT_STREAM:
            case BI_STREAM:
            case SERVER_STREAM:
                actualRequestTypes = method.getActualRequestTypes();
                actualResponseType = method.getActualResponseType();
                break;
            case UNARY:
                actualRequestTypes = method.getParameterClasses();
                actualResponseType = (Class<?>) method.getReturnTypes()[0];
                break;
            default:
                throw new IllegalStateException("Can not reach here");
        }

        boolean singleArgument = method.getRpcType() != MethodDescriptor.RpcType.UNARY;
        this.needWrapper = needWrap(method, actualRequestTypes, actualResponseType);
        if (!needWrapper) {
            requestPack = new PbArrayPacker(singleArgument);
            responsePack = PB_PACK;
            requestUnpack = new PbUnpack<>(actualRequestTypes[0]);
            responseUnpack = new PbUnpack<>(actualResponseType);
        } else {
            final MultipleSerialization serialization = url.getOrDefaultFrameworkModel()
                    .getExtensionLoader(MultipleSerialization.class)
                    .getExtension(url.getParameter(Constants.MULTI_SERIALIZATION_KEY, CommonConstants.DEFAULT_KEY));

            // client
            this.requestPack =
                    new WrapRequestPack(serialization, url, serializeName, actualRequestTypes, singleArgument);
            this.responseUnpack = new WrapResponseUnpack(serialization, url, allSerialize, actualResponseType);

            // server
            this.responsePack = new WrapResponsePack(serialization, url, serializeName, actualResponseType);
            this.requestUnpack = new WrapRequestUnpack(serialization, url, allSerialize, actualRequestTypes);
        }
        this.allSerialize = allSerialize;
    }

    // The request serializer determines the reply serializer. An HTTP/2 stream owns that
    // decision, even when its response is produced asynchronously after another call.
    public ReflectionPackableMethod forProviderCall() {
        return needWrapper ? new ReflectionPackableMethod(this) : this;
    }

    private ReflectionPackableMethod(ReflectionPackableMethod template) {
        needWrapper = true;
        allSerialize = template.allSerialize;
        requestPack = template.requestPack;
        responseUnpack = template.responseUnpack;
        WrapResponsePack pack = (WrapResponsePack) template.responsePack;
        WrapRequestUnpack unpack = (WrapRequestUnpack) template.requestUnpack;
        responsePack = new WrapResponsePack(
                pack.multipleSerialization, pack.url, pack.requestSerialize, pack.actualResponseType);
        requestUnpack =
                new WrapRequestUnpack(unpack.serialization, unpack.url, allSerialize, unpack.actualRequestTypes);
    }

    public static ReflectionPackableMethod init(MethodDescriptor methodDescriptor, URL url) {
        String serializeName = UrlUtils.serializationOrDefault(url);
        Collection<String> allSerialize = UrlUtils.allSerializations(url);
        return new ReflectionPackableMethod(methodDescriptor, url, serializeName, allSerialize);
    }

    /** Explicit Wrapper is a unary Java contract with a locally enabled Hessian2 codec. */
    public static ReflectionPackableMethod explicitWrapper(MethodDescriptor method, URL url) {
        if (method.getRpcType() != MethodDescriptor.RpcType.UNARY
                || TripleContentType.unaryMessage(method)
                || !UrlUtils.allSerializations(url).contains(TripleConstants.HESSIAN2)) {
            throw new IllegalArgumentException("Triple Wrapper requires a unary Java method with Hessian2 enabled");
        }
        ReflectionPackableMethod result = new ReflectionPackableMethod(
                method, url, TripleConstants.HESSIAN2, Collections.singleton(TripleConstants.HESSIAN2));
        if (!result.needWrapper) throw new IllegalArgumentException("Not a Triple Wrapper contract");
        ((WrapRequestUnpack) result.requestUnpack).explicit = true;
        ((WrapResponseUnpack) result.responseUnpack).explicit = true;
        return result;
    }

    public static boolean isStreamType(Class<?> type) {
        return StreamObserver.class.isAssignableFrom(type) || GRPC_STREAM_CLASS.equalsIgnoreCase(type.getName());
    }

    /**
     * Determine if the request and response instance should be wrapped in Protobuf wrapper object
     *
     * @return true if the request and response object is not generated by protobuf
     */
    public static boolean needWrap(
            MethodDescriptor methodDescriptor, Class<?>[] parameterClasses, Class<?> returnClass) {
        String methodName = methodDescriptor.getMethodName();
        // generic call must be wrapped
        if (CommonConstants.$INVOKE.equals(methodName) || CommonConstants.$INVOKE_ASYNC.equals(methodName)) {
            return true;
        }
        // echo must be wrapped
        if ($ECHO.equals(methodName)) {
            return true;
        }
        boolean returnClassProtobuf = isProtobufClass(returnClass);
        // Response foo()
        if (parameterClasses.length == 0) {
            return !returnClassProtobuf;
        }
        int protobufParameterCount = 0;
        int javaParameterCount = 0;
        int streamParameterCount = 0;
        boolean secondParameterStream = false;
        // count normal and protobuf param
        for (int i = 0; i < parameterClasses.length; i++) {
            Class<?> parameterClass = parameterClasses[i];
            if (isProtobufClass(parameterClass)) {
                protobufParameterCount++;
            } else {
                if (isStreamType(parameterClass)) {
                    if (i == 1) {
                        secondParameterStream = true;
                    }
                    streamParameterCount++;
                } else {
                    javaParameterCount++;
                }
            }
        }
        // more than one stream param
        if (streamParameterCount > 1) {
            throw new IllegalStateException("method params error: more than one Stream params. method=" + methodName);
        }
        // protobuf only support one param
        if (protobufParameterCount >= 2) {
            throw new IllegalStateException("method params error: more than one protobuf params. method=" + methodName);
        }
        // server stream support one normal param and one stream param
        if (streamParameterCount == 1) {
            if (javaParameterCount + protobufParameterCount > 1) {
                throw new IllegalStateException(
                        "method params error: server stream does not support more than one normal param." + " method="
                                + methodName);
            }
            // server stream: void foo(Request, StreamObserver<Response>)
            if (!secondParameterStream) {
                throw new IllegalStateException(
                        "method params error: server stream's second param must be StreamObserver." + " method="
                                + methodName);
            }
        }
        if (methodDescriptor.getRpcType() != MethodDescriptor.RpcType.UNARY) {
            if (MethodDescriptor.RpcType.SERVER_STREAM == methodDescriptor.getRpcType()) {
                if (!secondParameterStream) {
                    throw new IllegalStateException(
                            "method params error:server stream's second param must be StreamObserver." + " method="
                                    + methodName);
                }
            }
            // param type must be consistent
            if (returnClassProtobuf) {
                if (javaParameterCount > 0) {
                    throw new IllegalStateException(
                            "method params error: both normal and protobuf param found. method=" + methodName);
                }
            } else {
                if (protobufParameterCount > 0) {
                    throw new IllegalStateException("method params error method=" + methodName);
                }
            }
        } else {
            if (streamParameterCount > 0) {
                throw new IllegalStateException(
                        "method params error: unary method should not contain any StreamObserver." + " method="
                                + methodName);
            }
            if (protobufParameterCount > 0 && returnClassProtobuf) {
                return false;
            }
            // handler reactor or rxjava only consider gen by proto
            if (isMono(returnClass) || isRx(returnClass)) {
                return false;
            }
            if (protobufParameterCount <= 0 && !returnClassProtobuf) {
                return true;
            }
            // handle grpc stub only consider gen by proto
            if (GRPC_ASYNC_RETURN_CLASS.equalsIgnoreCase(returnClass.getName()) && protobufParameterCount == 1) {
                return false;
            }
            // handle dubbo generated method
            if (TRI_ASYNC_RETURN_CLASS.equalsIgnoreCase(returnClass.getName())) {
                Class<?> actualReturnClass = (Class<?>)
                        ((ParameterizedType) methodDescriptor.getMethod().getGenericReturnType())
                                .getActualTypeArguments()[0];
                boolean actualReturnClassProtobuf = isProtobufClass(actualReturnClass);
                if (actualReturnClassProtobuf && protobufParameterCount == 1) {
                    return false;
                }
                if (!actualReturnClassProtobuf && protobufParameterCount == 0) {
                    return true;
                }
            }
            // todo remove this in future
            boolean ignore = checkNeedIgnore(returnClass);
            if (ignore) {
                return protobufParameterCount != 1;
            }
            throw new IllegalStateException("method params error method=" + methodName);
        }
        // java param should be wrapped
        return javaParameterCount > 0;
    }

    /**
     * fixme will produce error on grpc. but is harmless so ignore now
     */
    static boolean checkNeedIgnore(Class<?> returnClass) {
        return Iterator.class.isAssignableFrom(returnClass);
    }

    static boolean isMono(Class<?> clz) {
        return REACTOR_RETURN_CLASS.equalsIgnoreCase(clz.getName());
    }

    static boolean isRx(Class<?> clz) {
        return RX_RETURN_CLASS.equalsIgnoreCase(clz.getName());
    }

    private static String convertHessianFromWrapper(String serializeType) {
        if (TripleConstants.HESSIAN4.equals(serializeType)) {
            return TripleConstants.HESSIAN2;
        }
        return serializeType;
    }

    static Class<?> obtainActualTypeInStreamObserver(Type typeInStreamObserver) {
        return (Class<?>)
                (typeInStreamObserver instanceof ParameterizedType
                        ? ((ParameterizedType) typeInStreamObserver).getRawType()
                        : typeInStreamObserver);
    }

    @Override
    public Pack getRequestPack() {
        return requestPack;
    }

    @Override
    public Pack getResponsePack() {
        return responsePack;
    }

    @Override
    public UnPack getResponseUnpack() {
        return responseUnpack;
    }

    @Override
    public UnPack getRequestUnpack() {
        return requestUnpack;
    }

    private static class WrapResponsePack implements Pack {

        private final MultipleSerialization multipleSerialization;
        private final URL url;

        private final Class<?> actualResponseType;
        // wrapper request set serialize type
        private String requestSerialize;

        private WrapResponsePack(
                MultipleSerialization multipleSerialization,
                URL url,
                String defaultSerialize,
                Class<?> actualResponseType) {
            this.multipleSerialization = multipleSerialization;
            this.url = url;
            this.actualResponseType = actualResponseType;
            this.requestSerialize = defaultSerialize;
        }

        @Override
        public byte[] pack(Object obj) throws IOException {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            multipleSerialization.serialize(url, requestSerialize, actualResponseType, obj, bos);
            return TripleCustomerProtocolWrapper.TripleResponseWrapper.Builder.newBuilder()
                    .setSerializeType(requestSerialize)
                    .setType(actualResponseType.getName())
                    .setData(bos.toByteArray())
                    .build()
                    .toByteArray();
        }

        @Override
        public void pack(Object obj, OutputStream out) throws IOException {
            ByteArrayOutputStream dataBos = new ByteArrayOutputStream();
            multipleSerialization.serialize(url, requestSerialize, actualResponseType, obj, dataBos);
            TripleCustomerProtocolWrapper.TripleResponseWrapper.Builder.newBuilder()
                    .setSerializeType(requestSerialize)
                    .setType(actualResponseType.getName())
                    .setData(dataBos.toByteArray())
                    .build()
                    .writeTo(out);
        }
    }

    private static class WrapResponseUnpack implements WrapperUnPack {

        private final MultipleSerialization serialization;
        private final URL url;
        private final Class<?> returnClass;
        private boolean explicit;

        private final Collection<String> allSerialize;

        private WrapResponseUnpack(
                MultipleSerialization serialization, URL url, Collection<String> allSerialize, Class<?> returnClass) {
            this.serialization = serialization;
            this.url = url;
            this.returnClass = returnClass;
            this.allSerialize = allSerialize;
        }

        @Override
        public Object unpack(byte[] data) throws IOException, ClassNotFoundException {
            return unpack(data, false);
        }

        @Override
        public Object unpack(byte[] data, boolean isReturnTriException) throws IOException, ClassNotFoundException {
            TripleCustomerProtocolWrapper.TripleResponseWrapper wrapper =
                    TripleCustomerProtocolWrapper.TripleResponseWrapper.parseFrom(data);
            return deserializeFromWrapper(wrapper, isReturnTriException);
        }

        @Override
        public Object unpack(InputStream inputStream, boolean isReturnTriException) throws Exception {
            TripleCustomerProtocolWrapper.TripleResponseWrapper wrapper =
                    TripleCustomerProtocolWrapper.TripleResponseWrapper.parseFrom(inputStream);
            return deserializeFromWrapper(wrapper, isReturnTriException);
        }

        private Object deserializeFromWrapper(
                TripleCustomerProtocolWrapper.TripleResponseWrapper wrapper, boolean isReturnTriException)
                throws IOException, ClassNotFoundException {
            final String serializeType = convertHessianFromWrapper(wrapper.getSerializeType());
            if (explicit && !TripleConstants.HESSIAN2.equals(serializeType)) {
                throw new IllegalArgumentException("Incompatible Triple Wrapper response serializer");
            }

            CodecSupport.checkSerialization(serializeType, allSerialize);

            ByteArrayInputStream bais = new ByteArrayInputStream(wrapper.getData());
            if (isReturnTriException) {
                return serialization.deserialize(url, serializeType, Exception.class, bais);
            }
            return serialization.deserialize(url, serializeType, returnClass, bais);
        }
    }

    /**
     * Encodes a TripleRequestWrapper three ways, for three needs: {@link #pack(Object)} as an array,
     * {@link #pack(Object, OutputStream)} in bounded chunks for deferred encoding, and {@link #packTo} straight into
     * a frame. {@code DirectPackTest} checks that they decode to the same message.
     */
    private static class WrapRequestPack implements DirectPack {

        private static final int ARGUMENT_TAG = ProtobufWriter.lengthDelimitedTag(2);
        private static final int STAGING_START = 256;
        // ceiling: one huge request raises the size hint of the next calls, up to MAX_HINT, and each of them
        // reserves that much. A better estimate needs the size of this call, which only the serializer knows.
        // 1MB is the cap grpc-java puts on one buffer. A request above it grows the buffer by doubling.
        private static final int MAX_HINT = 1024 * 1024;

        // The fixed parts of the wrapper, encoded once: field 1 (serialize type) and the field 3 entries (argument
        // types) that follow the arguments.
        private final byte[] serializeTypeField;
        private final byte[] argumentTypeFields;

        // Packed size of the last request: the next one is expected to be about as big, so its buffer does not
        // grow. Written by packTo, read by sizeHint. Not volatile: it only sizes a buffer, and a stale value is fine.
        private int lastPackedSize;

        private final String serialize;
        private final MultipleSerialization multipleSerialization;
        private final String[] argumentsType;
        private final Class<?>[] actualRequestTypes;
        private final URL url;
        private final boolean singleArgument;

        private WrapRequestPack(
                MultipleSerialization multipleSerialization,
                URL url,
                String serialize,
                Class<?>[] actualRequestTypes,
                boolean singleArgument) {
            this.url = url;
            this.serialize = convertHessianToWrapper(serialize);
            this.multipleSerialization = multipleSerialization;
            this.actualRequestTypes = actualRequestTypes;
            this.argumentsType =
                    Stream.of(actualRequestTypes).map(Class::getName).toArray(String[]::new);
            this.singleArgument = singleArgument;
            this.serializeTypeField = stringFields(1, this.serialize);
            this.argumentTypeFields = stringFields(3, argumentsType);
        }

        private static byte[] stringFields(int field, String... values) {
            ByteBuf buf = Unpooled.buffer();
            try {
                for (String value : values) {
                    ProtobufWriter.writeString(buf, field, value);
                }
                return ByteBufUtil.getBytes(buf);
            } finally {
                buf.release();
            }
        }

        @Override
        public byte[] pack(Object obj) throws IOException {
            return buildWrapper(obj).toByteArray();
        }

        @Override
        public int sizeHint(Object obj) {
            int last = lastPackedSize;
            return last == 0 ? -1 : Math.min(MAX_HINT, last + (last >> 3));
        }

        @Override
        public void packTo(Object obj, ByteBuf out) throws IOException {
            int start = out.writerIndex();
            out.writeBytes(serializeTypeField);
            if (actualRequestTypes != null && actualRequestTypes.length > 0) {
                // no array of the arguments for the common single argument: this runs on every call
                Object[] arguments = singleArgument ? null : (Object[]) obj;
                int count = singleArgument ? 1 : arguments.length;
                ByteBufOutputStream argumentOut = new ByteBufOutputStream(out);
                for (int i = 0; i < count; i++) {
                    out.writeByte(ARGUMENT_TAG);
                    int slot = out.writerIndex();
                    out.writeZero(ProtobufWriter.LENGTH_SLOT);
                    multipleSerialization.serialize(
                            url, serialize, actualRequestTypes[i], singleArgument ? obj : arguments[i], argumentOut);
                    ProtobufWriter.setPaddedVarint(out, slot, out.writerIndex() - slot - ProtobufWriter.LENGTH_SLOT);
                }
            }
            out.writeBytes(argumentTypeFields);
            lastPackedSize = out.writerIndex() - start;
        }

        @Override
        public void packTo(Object obj, OutputStream out) throws IOException {
            // A compressor reads from an array, so stage the packed bytes once in a pooled one. The stream variant
            // of pack would grow an array, copy it, and wrap that in a second array first.
            ByteBuf staged = PooledByteBufAllocator.DEFAULT.heapBuffer(Math.max(sizeHint(obj), STAGING_START));
            try {
                packTo(obj, staged);
                out.write(staged.array(), staged.arrayOffset() + staged.readerIndex(), staged.readableBytes());
            } finally {
                staged.release();
            }
        }

        @Override
        public void pack(Object obj, OutputStream out) throws IOException {
            if (out instanceof SerializedRequest.Buffer) {
                // The ordinary wrapper builder materializes every argument plus several full copies.
                // Deferred encoding instead budgets argument staging and the final wire chunks together.
                // JSONB and other byte-array serializers may allocate the whole object before writing.
                // Only the streaming Hessian codec has a bounded staging path here.
                if (!TripleConstants.HESSIAN4.equals(serialize)) {
                    throw org.apache.dubbo.rpc.TriRpcStatus.fromCode(
                                    org.apache.dubbo.rpc.TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                            .withDescription("Deferred Triple wrapper requires streaming hessian2 serialization")
                            .asException();
                }
                SerializedRequest.Buffer output = (SerializedRequest.Buffer) out;
                Object[] arguments = argumentsOf(obj);
                CodedOutputStream wire = CodedOutputStream.newInstance(out, 256);
                wire.writeString(1, serialize);
                wire.flush();
                for (int i = 0; i < arguments.length; i++) {
                    try (SerializedRequest.Buffer argument = output.child()) {
                        multipleSerialization.serialize(url, serialize, actualRequestTypes[i], arguments[i], argument);
                        wire.writeTag(2, 2);
                        wire.writeUInt32NoTag(argument.size());
                        wire.flush();
                        argument.writeTo(out);
                    }
                }
                for (String type : argumentsType) wire.writeString(3, type);
                wire.flush();
            } else {
                buildWrapper(obj).writeTo(out);
            }
        }

        private Object[] argumentsOf(Object obj) {
            return singleArgument ? new Object[] {obj} : (Object[]) obj;
        }

        private TripleCustomerProtocolWrapper.TripleRequestWrapper buildWrapper(Object obj) throws IOException {
            Object[] arguments = argumentsOf(obj);
            TripleCustomerProtocolWrapper.TripleRequestWrapper.Builder builder =
                    TripleCustomerProtocolWrapper.TripleRequestWrapper.Builder.newBuilder();
            builder.setSerializeType(serialize);
            for (String type : argumentsType) {
                builder.addArgTypes(type);
            }
            if (actualRequestTypes == null || actualRequestTypes.length == 0) {
                return builder.build();
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            for (int i = 0; i < arguments.length; i++) {
                Object argument = arguments[i];
                multipleSerialization.serialize(url, serialize, actualRequestTypes[i], argument, bos);
                builder.addArgs(bos.toByteArray());
                bos.reset();
            }
            return builder.build();
        }

        /**
         * Convert hessian version from Dubbo's SPI version(hessian2) to wrapper API version
         * (hessian4)
         *
         * @param serializeType literal type
         * @return hessian4 if the param is hessian2, otherwise return the param
         */
        private String convertHessianToWrapper(String serializeType) {
            if (TripleConstants.HESSIAN2.equals(serializeType)) {
                return TripleConstants.HESSIAN4;
            }
            return serializeType;
        }
    }

    private class WrapRequestUnpack implements WrapperUnPack {

        private final MultipleSerialization serialization;
        private final URL url;

        private final Class<?>[] actualRequestTypes;

        private final Collection<String> allSerialize;

        private boolean explicit;

        private WrapRequestUnpack(
                MultipleSerialization serialization,
                URL url,
                Collection<String> allSerialize,
                Class<?>[] actualRequestTypes) {
            this.serialization = serialization;
            this.url = url;
            this.actualRequestTypes = actualRequestTypes;
            this.allSerialize = allSerialize;
        }

        @Override
        public Object unpack(byte[] data, boolean isReturnTriException) throws IOException, ClassNotFoundException {
            TripleCustomerProtocolWrapper.TripleRequestWrapper wrapper =
                    TripleCustomerProtocolWrapper.TripleRequestWrapper.parseFrom(data);
            return deserializeFromWrapper(wrapper);
        }

        @Override
        public Object unpack(InputStream inputStream, boolean isReturnTriException) throws Exception {
            TripleCustomerProtocolWrapper.TripleRequestWrapper wrapper =
                    TripleCustomerProtocolWrapper.TripleRequestWrapper.parseFrom(inputStream);
            return deserializeFromWrapper(wrapper);
        }

        private Object[] deserializeFromWrapper(TripleCustomerProtocolWrapper.TripleRequestWrapper wrapper)
                throws IOException, ClassNotFoundException {
            String wrapperSerializeType = convertHessianFromWrapper(wrapper.getSerializeType());
            if (explicit) {
                if (!TripleConstants.HESSIAN2.equals(wrapperSerializeType)
                        || wrapper.getArgs().size() != actualRequestTypes.length
                        || wrapper.getArgTypes().size() != actualRequestTypes.length) {
                    throw new IllegalArgumentException("Incompatible Triple Wrapper serializer or argument count");
                }
                for (int i = 0; i < actualRequestTypes.length; i++) {
                    if (!actualRequestTypes[i]
                            .getName()
                            .equals(wrapper.getArgTypes().get(i))) {
                        throw new IllegalArgumentException("Triple Wrapper parameter type mismatch");
                    }
                }
            }
            CodecSupport.checkSerialization(wrapperSerializeType, allSerialize);

            Object[] ret = new Object[wrapper.getArgs().size()];
            ((WrapResponsePack) responsePack).requestSerialize = wrapper.getSerializeType();
            for (int i = 0; i < wrapper.getArgs().size(); i++) {
                ByteArrayInputStream bais =
                        new ByteArrayInputStream(wrapper.getArgs().get(i));
                ret[i] = serialization.deserialize(url, wrapper.getSerializeType(), actualRequestTypes[i], bais);
            }
            return ret;
        }
    }
}

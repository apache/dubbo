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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.config.ConfigurationUtils;
import org.apache.dubbo.common.diagnostics.DiagnosticSpan;
import org.apache.dubbo.common.utils.ArrayUtils;
import org.apache.dubbo.common.utils.ConcurrentHashMapUtils;
import org.apache.dubbo.common.utils.UrlUtils;
import org.apache.dubbo.remoting.http12.exception.DecodeException;
import org.apache.dubbo.remoting.http12.exception.EncodeException;
import org.apache.dubbo.remoting.http12.exception.HttpStatusException;
import org.apache.dubbo.remoting.http12.message.HttpMessageCodec;
import org.apache.dubbo.remoting.http12.message.MediaType;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.PackableMethodFactory;
import org.apache.dubbo.rpc.protocol.tri.ReflectionPackableMethod;
import org.apache.dubbo.rpc.protocol.tri.TripleContentType;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.apache.dubbo.common.constants.CommonConstants.DEFAULT_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.DUBBO_PACKABLE_METHOD_FACTORY;

public class GrpcCompositeCodec implements HttpMessageCodec {

    private static final String PACKABLE_METHOD_CACHE = "PACKABLE_METHOD_CACHE";

    private final URL url;

    private final FrameworkModel frameworkModel;

    private final String mediaType;

    private PackableMethod packableMethod;
    private TripleContentType selected;
    private DiagnosticSpan diagnosticSpan;

    public void setDiagnosticSpan(DiagnosticSpan span) {
        diagnosticSpan = span;
    }

    public GrpcCompositeCodec(URL url, FrameworkModel frameworkModel, String mediaType) {
        this.url = url;
        this.frameworkModel = frameworkModel;
        this.mediaType = mediaType;
    }

    public void loadPackableMethod(MethodDescriptor methodDescriptor) {
        selected = url == null
                ? TripleContentType.PROTO
                : TripleContentType.inbound(url, methodDescriptor.getJavaMethodName(), mediaType);
        if (TripleContentType.isWrapper(selected)) {
            packableMethod = ReflectionPackableMethod.explicitWrapper(methodDescriptor, url);
            return;
        }
        if (selected == TripleContentType.JSON) {
            // A generated stub is itself a binary PackableMethod. JSON must be selected first.
            Map<MethodDescriptor, PackableMethod> codecs = UrlUtils.computeServiceAttribute(
                    url, PACKABLE_METHOD_CACHE + ".json", k -> new ConcurrentHashMap<>());
            packableMethod = codecs == null
                    ? JavaJsonPackableMethod.create(methodDescriptor, frameworkModel)
                    : codecs.computeIfAbsent(methodDescriptor, md -> JavaJsonPackableMethod.create(md, frameworkModel));
            return;
        }
        if (methodDescriptor instanceof PackableMethod) {
            packableMethod = (PackableMethod) methodDescriptor;
            return;
        }

        packableMethod = ConcurrentHashMapUtils.computeIfAbsent(
                UrlUtils.computeServiceAttribute(
                        url, PACKABLE_METHOD_CACHE, k -> new ConcurrentHashMap<MethodDescriptor, PackableMethod>()),
                methodDescriptor,
                md -> frameworkModel
                        .getExtensionLoader(PackableMethodFactory.class)
                        .getExtension(ConfigurationUtils.getGlobalConfiguration(url.getApplicationModel())
                                .getString(DUBBO_PACKABLE_METHOD_FACTORY, DEFAULT_KEY))
                        .create(methodDescriptor, url, mediaType));
        if (packableMethod.getClass() == ReflectionPackableMethod.class) {
            packableMethod = ((ReflectionPackableMethod) packableMethod).forProviderCall();
        }
    }

    @Override
    public void encode(OutputStream outputStream, Object data, Charset charset) throws EncodeException {
        // protobuf
        // TODO int compressed = Identity.MESSAGE_ENCODING.equals(requestMetadata.compressor.getMessageEncoding()) ? 0 :
        // 1;
        try {
            int compressed = 0;
            outputStream.write(compressed);
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            packableMethod.packResponse(data, buffer);
            writeLength(outputStream, buffer.size());
            buffer.writeTo(outputStream);
            diagnostic(
                    "codec.provider.encode",
                    "success",
                    "",
                    RpcDiagnostics.fields("protocol", "tri", "messageLength", buffer.size()));
        } catch (HttpStatusException e) {
            diagnostic(
                    "codec.provider.encode",
                    "failure",
                    "SERIALIZATION",
                    RpcDiagnostics.fields(
                            "protocol", "tri", "exceptionType", e.getClass().getName()));
            throw e;
        } catch (Exception e) {
            diagnostic(
                    "codec.provider.encode",
                    "failure",
                    "SERIALIZATION",
                    RpcDiagnostics.fields(
                            "protocol", "tri", "exceptionType", e.getClass().getName()));
            throw new EncodeException(e);
        }
    }

    @Override
    public Object decode(InputStream inputStream, Class<?> targetType, Charset charset) throws DecodeException {
        try {
            Object request = packableMethod.parseRequest(inputStream);
            diagnostic("codec.provider.decode", "success", "", RpcDiagnostics.fields("protocol", "tri"));
            return request;
        } catch (HttpStatusException e) {
            diagnostic(
                    "codec.provider.decode",
                    "failure",
                    "SERIALIZATION",
                    RpcDiagnostics.fields(
                            "protocol", "tri", "exceptionType", e.getClass().getName()));
            throw e;
        } catch (Exception e) {
            diagnostic(
                    "codec.provider.decode",
                    "failure",
                    "SERIALIZATION",
                    RpcDiagnostics.fields(
                            "protocol", "tri", "exceptionType", e.getClass().getName()));
            throw new DecodeException(e);
        }
    }

    @Override
    public Object[] decode(InputStream inputStream, Class<?>[] targetTypes, Charset charset) throws DecodeException {
        Object message = decode(inputStream, ArrayUtils.isEmpty(targetTypes) ? null : targetTypes[0], charset);
        if (message instanceof Object[]) {
            return (Object[]) message;
        }
        return new Object[] {message};
    }

    private void writeLength(OutputStream outputStream, int length) {
        try {
            outputStream.write(((length >> 24) & 0xFF));
            outputStream.write(((length >> 16) & 0xFF));
            outputStream.write(((length >> 8) & 0xFF));
            outputStream.write((length & 0xFF));
        } catch (IOException e) {
            throw new EncodeException(e);
        }
    }

    private void diagnostic(String phase, String outcome, String reason, Map<String, ?> details) {
        DiagnosticSpan.observe(diagnosticSpan, phase, outcome, reason, details);
    }

    boolean rejectedWrapper() {
        return selected == null && TripleContentType.isWrapper(TripleContentType.parseGrpc(mediaType));
    }

    @Override
    public MediaType mediaType() {
        return selected == TripleContentType.JSON || TripleContentType.isWrapper(selected)
                ? selected.mediaType()
                : MediaType.APPLICATION_GRPC;
    }
}

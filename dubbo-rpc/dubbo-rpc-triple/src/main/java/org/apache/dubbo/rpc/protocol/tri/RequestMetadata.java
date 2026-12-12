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

import org.apache.dubbo.common.diagnostics.DiagnosticSpan;
import org.apache.dubbo.remoting.http12.HttpHeaderNames;
import org.apache.dubbo.rpc.CancellationContext;
import org.apache.dubbo.rpc.TimeoutCountDown;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;
import org.apache.dubbo.rpc.protocol.tri.compressor.Identity;
import org.apache.dubbo.rpc.protocol.tri.stream.Http1TripleClient;
import org.apache.dubbo.rpc.protocol.tri.stream.StreamUtils;

import java.util.Map;

import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.util.AsciiString;

public class RequestMetadata {

    public transient DiagnosticSpan diagnosticSpan;
    public AsciiString scheme;
    public String application;
    public String service;
    public String version;
    public String group;
    public String address;
    public String acceptEncoding;
    public String timeout;
    public int maxResponseBodySize;
    public int maxBodySize;
    public TimeoutCountDown deadline;
    public UnaryRetryState.Attempt retryAttempt;
    public Compressor compressor;
    public CancellationContext cancellationContext;
    public CancellationContext streamCancellation;
    public MethodDescriptor method;
    public PackableMethod packableMethod;
    public Http1TripleClient http1;
    public TripleContentType contentType = TripleContentType.LEGACY;
    public Map<String, Object> attachments;
    public boolean convertNoLowerHeader;
    public boolean ignoreDefaultVersion;

    public DefaultHttp2Headers toHeaders() {
        DefaultHttp2Headers header = new DefaultHttp2Headers(false);
        header.scheme(scheme)
                .authority(address)
                .method(HttpMethod.POST.asciiName())
                .path(RequestPath.toFullPath(service, method.getMethodName()))
                .set(
                        HttpHeaderNames.CONTENT_TYPE.getKey(),
                        contentType.mediaType().getName())
                .set(HttpHeaderNames.TE.getKey(), HttpHeaderValues.TRAILERS);
        setIfNotNull(
                header,
                contentType.isHttp() ? TripleHeaderEnum.SERVICE_TIMEOUT.getKey() : TripleHeaderEnum.TIMEOUT.getKey(),
                timeout);
        if (!ignoreDefaultVersion || !TripleConstants.DEFAULT_VERSION.equals(version)) {
            setIfNotNull(header, TripleHeaderEnum.SERVICE_VERSION.getKey(), version);
        }
        setIfNotNull(header, TripleHeaderEnum.SERVICE_GROUP.getKey(), group);
        setIfNotNull(header, TripleHeaderEnum.CONSUMER_APP_NAME_KEY.getKey(), application);
        setIfNotNull(header, TripleHeaderEnum.GRPC_ACCEPT_ENCODING.getKey(), acceptEncoding);
        if (!Identity.MESSAGE_ENCODING.equals(compressor.getMessageEncoding())) {
            setIfNotNull(header, TripleHeaderEnum.GRPC_ENCODING.getKey(), compressor.getMessageEncoding());
        }
        StreamUtils.putHeaders(header, attachments, convertNoLowerHeader);
        if (contentType != TripleContentType.LEGACY) {
            header.set(
                    HttpHeaderNames.CONTENT_TYPE.getKey(),
                    contentType.mediaType().getName());
        }
        if (contentType.isHttp()) {
            header.remove(HttpHeaderNames.TE.getKey());
            header.remove(TripleHeaderEnum.GRPC_ACCEPT_ENCODING.getKey());
            header.remove(TripleHeaderEnum.GRPC_ENCODING.getKey());
            header.remove("content-length");
            header.remove("transfer-encoding");
            header.set("tri-protocol-version", "1");
            header.set("accept", contentType.mediaType().getName());
            header.set("accept-encoding", "identity");
        }
        return header;
    }

    private void setIfNotNull(DefaultHttp2Headers headers, CharSequence key, CharSequence value) {
        if (value == null) {
            return;
        }
        headers.set(key, value);
    }
}

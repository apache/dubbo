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

import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.protocol.tri.TripleContentType;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import io.netty.buffer.ByteBuf;

/** A single bounded HTTP entity. Never feed HTTP error bodies to the message parser. */
public final class HttpUnaryResponse {
    private final ClientStream.Listener listener;
    private final int limit;
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private TriRpcStatus failure;
    private boolean started;

    public HttpUnaryResponse(ClientStream.Listener listener) {
        this.listener = listener;
        limit = listener.maxResponseBodySize();
    }

    public void start(int status, String type, String encoding) {
        if (started) {
            failure = TriRpcStatus.INTERNAL.withDescription("Repeated HTTP status");
            return;
        }
        started = true;
        if (status != 200) {
            TriRpcStatus.Code code;
            switch (status) {
                case 400:
                case 406:
                case 415:
                    code = TriRpcStatus.Code.INVALID_ARGUMENT;
                    break;
                case 404:
                    code = TriRpcStatus.Code.NOT_FOUND;
                    break;
                case 408:
                case 504:
                    code = TriRpcStatus.Code.DEADLINE_EXCEEDED;
                    break;
                case 413:
                case 429:
                    code = TriRpcStatus.Code.RESOURCE_EXHAUSTED;
                    break;
                default:
                    code = TriRpcStatus.httpStatusToGrpcCode(status);
            }
            failure = TriRpcStatus.fromCode(code).withDescription("Triple HTTP status " + status);
        } else if (!listener.expectedContentType().equals(TripleContentType.parse(type))) {
            failure = TriRpcStatus.INTERNAL.withDescription("Unexpected Triple HTTP response Content-Type");
        } else if (encoding != null && !"identity".equalsIgnoreCase(encoding)) {
            failure = TriRpcStatus.UNIMPLEMENTED.withDescription("Unexpected Triple HTTP response encoding");
        }
        listener.onStart();
    }

    public boolean append(ByteBuf data) {
        if (!started) failure = TriRpcStatus.INTERNAL.withDescription("Missing Triple HTTP response status");
        if (failure != null) return false;
        int length = data.readableBytes();
        if (length > limit - body.size()) {
            failure = TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                    .withDescription("Triple HTTP response exceeds the configured limit");
            return false;
        }
        try {
            data.readBytes(body, length);
            return true;
        } catch (IOException e) {
            failure = TriRpcStatus.INTERNAL.withCause(e);
            return false;
        }
    }

    public TriRpcStatus finish() {
        if (failure != null) return failure;
        if (!started) return TriRpcStatus.INTERNAL.withDescription("Missing Triple HTTP response status");
        listener.onMessage(new ByteArrayInputStream(body.toByteArray()), body.size(), false);
        return TriRpcStatus.OK;
    }
}

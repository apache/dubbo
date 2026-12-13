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

import java.io.InputStream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HttpUnaryResponseTest {
    private final ClientStream.Listener listener = mock(ClientStream.Listener.class);

    private HttpUnaryResponse response(int status, String type) {
        when(listener.expectedContentType()).thenReturn(TripleContentType.HTTP_PROTO);
        when(listener.maxResponseBodySize()).thenReturn(3);
        HttpUnaryResponse response = new HttpUnaryResponse(listener);
        response.start(status, type, null);
        return response;
    }

    @Test
    void acceptsAnEmptyMessageOrASplitBodyWithoutTrailers() {
        HttpUnaryResponse empty = response(200, "application/proto");
        assertTrue(empty.finish().isOk());
        verify(listener).onMessage(any(InputStream.class), eq(0), eq(false));
        HttpUnaryResponse split = response(200, "application/proto");
        ByteBuf fragment = Unpooled.wrappedBuffer(new byte[] {1, 2, 3});
        try {
            split.append(fragment.readSlice(1));
            split.append(fragment);
            assertTrue(split.finish().isOk());
            verify(listener).onMessage(any(InputStream.class), eq(3), eq(false));
        } finally {
            fragment.release();
        }
    }

    @Test
    void rejectsMalformedOrOversizedSuccessAndPreservesHttpErrorsBeforeParsing() {
        assertEquals(TriRpcStatus.Code.INTERNAL, response(200, null).finish().code);
        assertEquals(
                TriRpcStatus.Code.INTERNAL, response(200, "application/json").finish().code);
        assertEquals(
                TriRpcStatus.Code.INVALID_ARGUMENT, response(415, "text/plain").finish().code);
        assertEquals(TriRpcStatus.Code.DEADLINE_EXCEEDED, response(504, null).finish().code);
        HttpUnaryResponse oversized = response(200, "application/proto");
        ByteBuf fragment = Unpooled.wrappedBuffer(new byte[] {1, 2, 3, 4});
        try {
            oversized.append(fragment.readSlice(2));
            oversized.append(fragment);
            assertEquals(TriRpcStatus.Code.RESOURCE_EXHAUSTED, oversized.finish().code);
        } finally {
            fragment.release();
        }
        verify(listener, never()).onMessage(any(), anyInt(), anyBoolean());
    }
}

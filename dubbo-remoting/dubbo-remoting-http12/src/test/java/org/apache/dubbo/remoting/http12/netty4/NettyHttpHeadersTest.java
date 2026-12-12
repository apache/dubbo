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
package org.apache.dubbo.remoting.http12.netty4;

import java.util.Arrays;
import java.util.Collections;

import io.netty.handler.codec.http2.Http2Headers;
import io.netty.util.AsciiString;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NettyHttpHeadersTest {
    @Test
    void readsImmutableMediaTypeValuesWithoutChangingTheNettyList() {
        Http2Headers headers = mock(Http2Headers.class);
        String name = "content-type";
        NettyHttpHeaders<Http2Headers> view = new NettyHttpHeaders<>(headers);
        when(headers.getAll(name)).thenReturn(Collections.singletonList(AsciiString.of("application/grpc")));
        assertEquals(Collections.singletonList("application/grpc"), view.get(name));
        when(headers.getAll(name))
                .thenReturn(Collections.unmodifiableList(
                        Arrays.asList(AsciiString.of("application/json"), AsciiString.of("application/proto"))));
        assertEquals(Arrays.asList("application/json", "application/proto"), view.get(name));
    }
}

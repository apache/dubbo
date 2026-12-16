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

import org.apache.dubbo.rpc.model.Pack;

import io.netty.buffer.ByteBuf;

/**
 * A {@link Pack} that can serialize straight into the outbound {@link ByteBuf}. The request frame then holds the only
 * copy of the payload: there is no intermediate array and no copy from one into the other.
 */
public interface DirectPack extends Pack {

    /**
     * Expected size of the packed bytes. It only sizes the buffer, which still grows when the guess is too small.
     *
     * @return the expected size, or a negative number when there is no estimate
     */
    int sizeHint(Object obj) throws Exception;

    /**
     * Append the packed bytes at the writer index of {@code out}. The same bytes as {@link #pack(Object)} returns.
     */
    void packTo(Object obj, ByteBuf out) throws Exception;
}

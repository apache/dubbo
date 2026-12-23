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

import java.io.OutputStream;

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
    int sizeHint(Object obj);

    /**
     * Append the packed bytes at the writer index of {@code out}. A peer parses them to the same message as the bytes
     * of {@link #pack(Object)}, though the encoding need not be byte for byte the same.
     */
    void packTo(Object obj, ByteBuf out) throws Exception;

    /**
     * Write the packed bytes to a stream, such as a compressor, that reads them in order. The bytes are equivalent
     * to those of {@link #packTo(Object, ByteBuf)}; an implementation may stage them to avoid copies on the way.
     */
    default void packTo(Object obj, OutputStream out) throws Exception {
        pack(obj, out);
    }
}

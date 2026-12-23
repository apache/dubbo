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

import java.io.OutputStream;

import io.netty.buffer.ByteBuf;

/** One request message, ready to be written into a frame. See {@link MessagePayloads} for the sources. */
public interface MessagePayload {

    /**
     * @return the expected size in bytes, or a negative number if unknown. It only sizes the frame buffer.
     */
    int sizeHint();

    /** Append the message at the writer index of {@code out}. Used when the message is not compressed. */
    void writeTo(ByteBuf out) throws Exception;

    /** Write the message into a stream, which compresses it. */
    void writeTo(OutputStream out) throws Exception;
}

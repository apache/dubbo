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

import java.util.Map;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.util.concurrent.Future;

/**
 * ClientStream is used to send request to server and receive response from server. Response is
 * received by {@link ClientStream.Listener} Requests are sent by {@link ClientStream} directly.
 */
public interface ClientStream extends Stream {

    interface Listener extends Stream.Listener {

        /** Legacy clients tolerate historical binary response aliases. */
        default int maxResponseBodySize() {
            return 8 * 1024 * 1024;
        }

        default TripleContentType expectedContentType() {
            return TripleContentType.LEGACY;
        }

        /**
         * Callback when stream started.
         */
        void onStart();

        /**
         * Callback when stream completed.
         *
         * @param attachments received from remote peer
         */
        default void onComplete(TriRpcStatus status, Map<String, Object> attachments) {}

        /**
         * Callback when request completed.
         *
         * @param status      response status
         * @param attachments attachments received from remote peer
         * @param reserved    triple protocol reserved data
         */
        default void onComplete(
                TriRpcStatus status,
                Map<String, Object> attachments,
                Map<CharSequence, String> reserved,
                boolean isReturnTriException) {
            onComplete(status, attachments);
        }

        void onClose();

        /**
         * Called when the stream becomes ready for writing after previously returning false from
         * {@link Stream#isReady()}. This callback is invoked by the transport layer when
         * backpressure is relieved and more messages can be sent.
         */
        default void onReady() {}
    }

    /**
     * Initialize the stream
     */
    void initStream();

    /**
     * The allocator for the frames passed to {@link #sendMessage(ByteBuf)}. A frame is built on the calling thread
     * and written by the event loop, so it should come from the allocator of the channel that writes it.
     */
    ByteBufAllocator allocator();

    /**
     * Send message to remote peer.
     *
     * @param frame the finished message, with its gRPC header if the content type has one. This stream owns it
     *              from the call on and releases it on every outcome, including a thrown exception.
     * @return future to callback when send message is done
     */
    Future<?> sendMessage(ByteBuf frame);

    /**
     * No more data will be sent, half close this stream to wait server response.
     *
     * @return a future of send result
     */
    Future<?> halfClose();
}

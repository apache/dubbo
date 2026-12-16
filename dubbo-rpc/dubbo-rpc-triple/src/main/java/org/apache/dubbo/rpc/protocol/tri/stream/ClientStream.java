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
import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;

import java.io.InputStream;
import java.util.Map;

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
     * Send message to remote peer. The calling thread frames the message and compresses it with
     * {@code compressor} straight into the outbound buffer, so no compressed copy of the payload is
     * materialized and no compression runs on the event loop.
     *
     * @param message     raw (uncompressed) message stream, closed by this call
     * @param messageSize exact size of the raw message in bytes
     * @param compressor  compressor to apply to the message
     * @return future to callback when send message is done
     * @throws RuntimeException if the message cannot be framed or compressed; nothing is queued then
     */
    Future<?> sendMessage(InputStream message, int messageSize, Compressor compressor);

    /**
     * No more data will be sent, half close this stream to wait server response.
     *
     * @return a future of send result
     */
    Future<?> halfClose();
}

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
package org.apache.dubbo.remoting.transport.netty4;

import org.apache.dubbo.remoting.transport.netty4.ssl.SslClientTlsHandler;

import javax.net.ssl.SSLException;

import io.netty.channel.Channel;
import io.netty.util.concurrent.Future;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

/** Enforces the remaining connection budget after the TCP connection completes. */
final class TlsConnectBudget {
    private TlsConnectBudget() {}

    static void await(Channel channel, long deadline) throws SSLException {
        Future<Channel> handshake = SslClientTlsHandler.handshakeFuture(channel);
        if (handshake == null) {
            return;
        }
        if (!handshake.awaitUninterruptibly(remaining(deadline), NANOSECONDS)) {
            throw new SSLException("TLS handshake did not complete within connect.timeout");
        }
        if (!handshake.isSuccess()) {
            throw new SSLException("TLS handshake failed", handshake.cause());
        }
    }

    static boolean isReady(Channel channel) {
        Future<Channel> handshake = SslClientTlsHandler.handshakeFuture(channel);
        return handshake == null || handshake.isSuccess();
    }

    static long remaining(long deadline) {
        return Math.max(0L, deadline - System.nanoTime());
    }
}

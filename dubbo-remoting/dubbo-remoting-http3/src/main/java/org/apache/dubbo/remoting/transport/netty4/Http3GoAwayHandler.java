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

import org.apache.dubbo.remoting.api.connection.ConnectionHandler;

import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http3.Http3GoAwayFrame;
import io.netty.util.ReferenceCountUtil;

/**
 * Reads the frames of the server's HTTP/3 control stream, where a GOAWAY arrives, and passes a GOAWAY to the
 * {@link ConnectionHandler} of the connection, as for HTTP/2.
 */
@Sharable
final class Http3GoAwayHandler extends ChannelInboundHandlerAdapter {

    private final ConnectionHandler connectionHandler;

    Http3GoAwayHandler(ConnectionHandler connectionHandler) {
        this.connectionHandler = connectionHandler;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        try {
            if (msg instanceof Http3GoAwayFrame) {
                // the parent of the control stream is the QUIC connection
                connectionHandler.onGoAway(ctx.channel().parent());
            }
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }
}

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
package org.apache.dubbo.remoting.websocket.netty4;

import java.util.Collection;
import java.util.Collections;
import java.util.List;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpServerUpgradeHandler;
import io.netty.handler.timeout.IdleStateEvent;

public class WebSocketServerUpgradeCodec implements HttpServerUpgradeHandler.UpgradeCodec {

    private final List<Class<? extends ChannelHandler>> shouldRemoveChannelHandlers;

    private final ChannelHandler[] channelHandlers;

    public WebSocketServerUpgradeCodec(
            List<Class<? extends ChannelHandler>> shouldRemoveChannelHandlers, ChannelHandler... channelHandlers) {
        this.shouldRemoveChannelHandlers = shouldRemoveChannelHandlers;
        this.channelHandlers = channelHandlers;
    }

    @Override
    public Collection<CharSequence> requiredUpgradeHeaders() {
        return Collections.emptyList();
    }

    @Override
    public boolean prepareUpgradeResponse(
            ChannelHandlerContext ctx, FullHttpRequest upgradeRequest, HttpHeaders upgradeHeaders) {
        // The handlers added below end up behind NettyServerHandler, which closes the connection on an idle event.
        // Added first, while ctx (the HttpServerUpgradeHandler, itself an HttpObjectAggregator) is still there.
        ctx.pipeline().addAfter(ctx.name(), null, new IdleEventFilter());
        if (shouldRemoveChannelHandlers != null) {
            for (Class<? extends ChannelHandler> shouldRemoveChannelHandler : shouldRemoveChannelHandlers) {
                ctx.pipeline().remove(shouldRemoveChannelHandler);
            }
        }
        if (channelHandlers != null) {
            for (ChannelHandler channelHandler : channelHandlers) {
                ctx.pipeline().addLast(channelHandler);
            }
        }
        return false;
    }

    @Override
    public void upgradeTo(ChannelHandlerContext ctx, FullHttpRequest upgradeRequest) {}

    /**
     * A WebSocket connection carries one call for its whole life, so it is kept open however long the call stays
     * quiet instead of being closed as idle.
     */
    private static final class IdleEventFilter extends ChannelInboundHandlerAdapter {

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (!(evt instanceof IdleStateEvent)) {
                super.userEventTriggered(ctx, evt);
            }
        }
    }
}

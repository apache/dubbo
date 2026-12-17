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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerUpgradeHandler;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.timeout.IdleStateEvent;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class WebSocketServerUpgradeCodecTest {

    @Test
    void upgradedConnectionIsNotClosedWhenIdle() {
        List<Object> events = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel();
        // the HTTP/1 handlers of the Triple server; the recorder stands in for NettyServerHandler, which closes the
        // connection on an idle event and sits in front of the handlers the codec appends
        HttpServerCodec sourceCodec = new HttpServerCodec();
        channel.pipeline().addLast(sourceCodec);
        channel.pipeline().addLast("upgrade", new HttpServerUpgradeHandler(sourceCodec, protocol -> null));
        channel.pipeline().addLast(new HttpObjectAggregator(1024));
        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                events.add(evt);
            }
        });
        DefaultFullHttpRequest request =
                new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/service/watch");

        // TripleHttp2Protocol removes HttpObjectAggregator (among others), which also matches HttpServerUpgradeHandler
        new WebSocketServerUpgradeCodec(Collections.singletonList(HttpObjectAggregator.class))
                .prepareUpgradeResponse(channel.pipeline().context("upgrade"), request, new DefaultHttpHeaders());
        Object otherEvent = new Object();
        channel.pipeline().fireUserEventTriggered(IdleStateEvent.ALL_IDLE_STATE_EVENT);
        channel.pipeline().fireUserEventTriggered(otherEvent);

        Assertions.assertEquals(Collections.singletonList(otherEvent), events);
        request.release();
        channel.finishAndReleaseAll();
    }
}

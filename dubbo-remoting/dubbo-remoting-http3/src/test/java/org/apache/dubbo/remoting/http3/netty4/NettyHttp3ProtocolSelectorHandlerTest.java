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
package org.apache.dubbo.remoting.http3.netty4;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.remoting.http12.HttpMetadata;
import org.apache.dubbo.remoting.http12.netty4.h2.NettyHttp2FrameHandler;
import org.apache.dubbo.remoting.http3.Http3ServerTransportListenerFactory;
import org.apache.dubbo.remoting.http3.Http3TransportListener;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.Collections;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.DefaultChannelPromise;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NettyHttp3ProtocolSelectorHandlerTest {

    @Test
    void shouldCloseTransportListenerWhenStreamChannelCloses() throws Exception {
        URL url = URL.valueOf("tri://127.0.0.1:50051/test");
        FrameworkModel frameworkModel = mock(FrameworkModel.class);
        Http3ServerTransportListenerFactory factory = mock(Http3ServerTransportListenerFactory.class);
        Http3TransportListener transportListener = mock(Http3TransportListener.class);
        when(frameworkModel.getActivateExtensions(Http3ServerTransportListenerFactory.class))
                .thenReturn(Collections.singletonList(factory));
        when(factory.supportContentType("application/json")).thenReturn(true);
        when(factory.newInstance(any(), any(), any())).thenReturn(transportListener);

        QuicStreamChannel channel = mock(QuicStreamChannel.class);
        when(channel.pipeline()).thenReturn(mock(ChannelPipeline.class));
        DefaultChannelPromise closeFuture = new DefaultChannelPromise(channel, ImmediateEventExecutor.INSTANCE);
        when(channel.closeFuture()).thenReturn(closeFuture);

        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        ChannelPipeline pipeline = mock(ChannelPipeline.class);
        when(ctx.channel()).thenReturn(channel);
        when(ctx.pipeline()).thenReturn(pipeline);

        HttpMetadata metadata = mock(HttpMetadata.class);
        when(metadata.contentType()).thenReturn("application/json");

        NettyHttp3ProtocolSelectorHandler handler = new NettyHttp3ProtocolSelectorHandler(url, frameworkModel);
        handler.channelRead(ctx, metadata);

        // the frame handler must be installed and the listener must stay open until the stream closes
        verify(pipeline).addLast(any(NettyHttp2FrameHandler.class));
        verify(pipeline).remove(handler);
        verify(ctx).fireChannelRead(metadata);

        verify(transportListener, never()).close();
        closeFuture.setSuccess(null);
        verify(transportListener).close();
    }
}

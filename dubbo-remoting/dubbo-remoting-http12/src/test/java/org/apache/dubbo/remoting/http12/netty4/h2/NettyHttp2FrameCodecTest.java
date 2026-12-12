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
package org.apache.dubbo.remoting.http12.netty4.h2;

import org.apache.dubbo.remoting.http12.h2.Http2InputMessage;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2FrameStream;
import io.netty.handler.codec.http2.Http2LocalFlowController;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NettyHttp2FrameCodecTest {
    @ParameterizedTest
    @CsvSource({"3,0,false", "3,7,true", "0,0,true", "0,7,false", "0,256,true"})
    void capturesDataAndPaddingWithoutChangingBufferOwnership(int dataLength, int padding, boolean endStream)
            throws Exception {
        ByteBuf content = Unpooled.buffer(1).writeZero(dataLength);
        Http2FrameStream stream = mock(Http2FrameStream.class);
        when(stream.id()).thenReturn(3);
        DefaultHttp2DataFrame frame = new DefaultHttp2DataFrame(content, endStream, padding).stream(stream);
        EmbeddedChannel channel = new EmbeddedChannel(new NettyHttp2FrameCodec(new NettyHttp2SettingsHandler()));
        try {
            assertTrue(channel.writeInbound(frame));
            Http2InputMessage message = channel.readInbound();
            assertEquals(3, message.id());
            assertEquals(endStream, message.isEndStream());
            assertEquals(dataLength, message.getDataLength());
            assertEquals(dataLength + padding, message.getFlowControlledBytes());
            assertEquals(1, content.refCnt());
            assertEquals(dataLength, message.getBody().available());
            if (dataLength != 0) assertEquals(dataLength, message.getBody().read(new byte[dataLength]));
            assertEquals(-1, message.getBody().read());
            assertEquals(dataLength, message.getDataLength());
            assertEquals(dataLength + padding, message.getFlowControlledBytes());
            message.close();
            message.close();
            assertEquals(0, content.refCnt());
        } finally {
            channel.finishAndReleaseAll();
            if (content.refCnt() != 0) content.release();
        }
    }

    @Test
    void capturesReadableDataSeparatelyFromInitialFlowControlledBytes() throws Exception {
        ByteBuf content = Unpooled.buffer().writeZero(5);
        Http2FrameStream stream = mock(Http2FrameStream.class);
        DefaultHttp2DataFrame frame = new DefaultHttp2DataFrame(content, false, 7).stream(stream);
        content.readByte();
        EmbeddedChannel channel = new EmbeddedChannel(new NettyHttp2FrameCodec(new NettyHttp2SettingsHandler()));
        try {
            channel.writeInbound(frame);
            Http2InputMessage message = channel.readInbound();
            assertEquals(4, message.getDataLength());
            assertEquals(12, message.getFlowControlledBytes());
            message.getBody().close();
            assertEquals(0, content.refCnt());
        } finally {
            channel.finishAndReleaseAll();
            if (content.refCnt() != 0) content.release();
        }
    }

    @ParameterizedTest
    @CsvSource({"3,0", "3,7", "0,0", "0,7", "0,256"})
    void realWireDataHasNoPaddingInBodyAndMultiplexConsumesOnlyOnce(int dataLength, int padding) throws Exception {
        Http2FrameCodec serverCodec = Http2FrameCodecBuilder.forServer().build();
        Http2LocalFlowController flowController =
                spy(serverCodec.connection().local().flowController());
        serverCodec.connection().local().flowController(flowController);
        Queue<Http2InputMessage> messages = new ArrayDeque<>();
        AtomicReference<Http2StreamChannel> inboundStream = new AtomicReference<>();
        AtomicReference<ByteBuf> dataBuffer = new AtomicReference<>();
        AtomicInteger unconsumedAtReceipt = new AtomicInteger();
        EmbeddedChannel server = new EmbeddedChannel(
                serverCodec, new Http2MultiplexHandler(new ChannelInitializer<Http2StreamChannel>() {
                    @Override
                    protected void initChannel(Http2StreamChannel channel) {
                        inboundStream.set(channel);
                        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object message) {
                                if (message instanceof io.netty.handler.codec.http2.Http2DataFrame) {
                                    dataBuffer.set(((io.netty.handler.codec.http2.Http2DataFrame) message).content());
                                }
                                ctx.fireChannelRead(message);
                            }
                        });
                        channel.pipeline().addLast(new NettyHttp2FrameCodec(new NettyHttp2SettingsHandler()));
                        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object message) {
                                if (message instanceof Http2InputMessage) {
                                    Http2Stream stream = serverCodec.connection().stream(
                                            channel.stream().id());
                                    unconsumedAtReceipt.set(flowController.unconsumedBytes(stream));
                                    messages.add((Http2InputMessage) message);
                                }
                            }
                        });
                    }
                }));
        EmbeddedChannel client = new EmbeddedChannel(
                Http2FrameCodecBuilder.forClient().build(),
                new Http2MultiplexHandler(new ChannelInitializer<Http2StreamChannel>() {
                    @Override
                    protected void initChannel(Http2StreamChannel channel) {}
                }));
        try {
            exchange(client, server);
            Http2StreamChannel outbound =
                    new Http2StreamChannelBootstrap(client).open().sync().getNow();
            outbound.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()
                            .method("POST")
                            .scheme("http")
                            .authority("localhost")
                            .path("/evidence")))
                    .sync();
            exchange(client, server);
            Http2Stream stream =
                    serverCodec.connection().stream(inboundStream.get().stream().id());
            clearInvocations(flowController);
            // Netty's connection encoder suppresses empty non-terminal DATA, even with padding.
            // Feed a real wire frame so the decoder/multiplexer also sees those legal inputs.
            ByteBuf wire = Unpooled.buffer(9 + dataLength + padding);
            wire.writeMedium(dataLength + padding)
                    .writeByte(0)
                    .writeByte(padding == 0 ? 0 : 8)
                    .writeInt(outbound.stream().id());
            if (padding != 0) wire.writeByte(padding - 1);
            wire.writeZero(dataLength);
            if (padding != 0) wire.writeZero(padding - 1);
            server.writeInbound(wire);
            exchange(client, server);
            Http2InputMessage message = messages.remove();
            ByteBuf content = dataBuffer.get();
            assertEquals(dataLength, content.readableBytes());
            assertEquals(dataLength, message.getDataLength());
            assertEquals(dataLength + padding, message.getFlowControlledBytes());
            assertEquals(dataLength + padding, unconsumedAtReceipt.get());
            // Default auto-read returns the full DATA + padding before the application closes its body.
            assertEquals(0, flowController.unconsumedBytes(stream));
            if (dataLength + padding != 0) verify(flowController, times(1)).consumeBytes(stream, dataLength + padding);
            else verify(flowController, never()).consumeBytes(any(), intThat(bytes -> bytes > 0));
            int references = content.refCnt();
            assertTrue(references > 0);
            clearInvocations(flowController);
            assertEquals(dataLength, message.getBody().available());
            message.close();
            message.close();
            assertEquals(references - 1, content.refCnt());
            verify(flowController, never()).consumeBytes(any(), anyInt());
            if (dataLength + padding != 0) {
                // Evidence is not outstanding credit: explicitly returning it again is rejected.
                NettyH2StreamChannel transport =
                        new NettyH2StreamChannel(inboundStream.get(), null, serverCodec.connection());
                assertThrows(
                        io.netty.handler.codec.http2.Http2Exception.class,
                        () -> transport.consumeBytes(message.getFlowControlledBytes()));
            }
            assertTrue(messages.isEmpty());
            client.checkException();
            server.checkException();
        } finally {
            for (Http2InputMessage message : messages) message.getBody().close();
            client.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
    }

    private static void exchange(EmbeddedChannel client, EmbeddedChannel server) {
        for (int i = 0; i < 20; i++) {
            client.runPendingTasks();
            server.runPendingTasks();
            boolean transferred = transfer(client, server);
            transferred |= transfer(server, client);
            if (!transferred) return;
        }
        fail("HTTP/2 exchange did not settle");
    }

    private static boolean transfer(EmbeddedChannel from, EmbeddedChannel to) {
        boolean transferred = false;
        Object message;
        while ((message = from.readOutbound()) != null) {
            assertInstanceOf(ByteBuf.class, message);
            to.writeInbound(message);
            transferred = true;
        }
        return transferred;
    }
}

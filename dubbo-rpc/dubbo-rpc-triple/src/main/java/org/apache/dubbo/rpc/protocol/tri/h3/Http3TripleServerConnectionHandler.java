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
package org.apache.dubbo.rpc.protocol.tri.h3;

import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http3.DefaultHttp3GoAwayFrame;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.http3.Http3ErrorCode;
import io.netty.handler.codec.http3.Http3GoAwayFrame;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.util.ReferenceCountUtil;

public class Http3TripleServerConnectionHandler extends ChannelDuplexHandler {

    private static final ErrorTypeAwareLogger logger =
            LoggerFactory.getErrorTypeAwareLogger(Http3TripleServerConnectionHandler.class);

    // The largest client-initiated bidirectional stream ID. A GOAWAY with it stops new requests but keeps all
    // the requests in progress, see RFC 9114 section 5.2.
    private static final long MAX_REQUEST_STREAM_ID = (1L << 62) - 4;

    private final long maxConnectionAge;

    private final long maxConnectionAgeGrace;

    private ScheduledFuture<?> maxConnectionAgeFuture;

    private ScheduledFuture<?> maxConnectionAgeGraceFuture;

    public Http3TripleServerConnectionHandler() {
        this(-1L, 10_000L);
    }

    public Http3TripleServerConnectionHandler(long maxConnectionAge, long maxConnectionAgeGrace) {
        this.maxConnectionAge = maxConnectionAge;
        this.maxConnectionAgeGrace = maxConnectionAgeGrace;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        super.channelActive(ctx);
        // The QUIC server adds this handler when the connection is created, before the handshake is done, so
        // channelActive is always called.
        scheduleMaxConnectionAge(ctx);
    }

    private void scheduleMaxConnectionAge(ChannelHandlerContext ctx) {
        if (maxConnectionAge > 0) {
            // Apply +/-10% jitter, as for HTTP/2.
            long jitteredAge = maxConnectionAge
                    + ThreadLocalRandom.current().nextLong(-maxConnectionAge / 10, maxConnectionAge / 10 + 1);
            maxConnectionAgeFuture =
                    ctx.executor().schedule(() -> onMaxConnectionAgeReached(ctx), jitteredAge, TimeUnit.MILLISECONDS);
        }
    }

    private void onMaxConnectionAgeReached(ChannelHandlerContext ctx) {
        if (!ctx.channel().isActive()) {
            return;
        }
        if (logger.isInfoEnabled()) {
            logger.info(
                    "Connection {} reached max connection age {}ms, sending GOAWAY to trigger client migration",
                    ctx.channel(),
                    maxConnectionAge);
        }
        QuicStreamChannel controlStream = Http3.getLocalControlStream(ctx.channel());
        if (controlStream != null) {
            controlStream.writeAndFlush(new DefaultHttp3GoAwayFrame(MAX_REQUEST_STREAM_ID));
        }
        maxConnectionAgeGraceFuture = ctx.executor()
                .schedule(
                        () -> {
                            if (!ctx.channel().isActive()) {
                                return;
                            }
                            if (logger.isDebugEnabled()) {
                                logger.debug(
                                        "Connection age grace period ({}ms) elapsed, closing connection {}",
                                        maxConnectionAgeGrace,
                                        ctx.channel());
                            }
                            ((QuicChannel) ctx.channel())
                                    .close(true, Http3ErrorCode.H3_NO_ERROR.code(), Unpooled.EMPTY_BUFFER);
                        },
                        maxConnectionAgeGrace,
                        TimeUnit.MILLISECONDS);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (msg instanceof Http3GoAwayFrame) {
            ReferenceCountUtil.release(msg);
            return;
        }
        super.channelRead(ctx, msg);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        cancelMaxConnectionAgeTasks();
        super.channelInactive(ctx);
    }

    private void cancelMaxConnectionAgeTasks() {
        if (maxConnectionAgeFuture != null) {
            maxConnectionAgeFuture.cancel(false);
        }
        if (maxConnectionAgeGraceFuture != null) {
            maxConnectionAgeGraceFuture.cancel(false);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        super.exceptionCaught(ctx, cause);
    }

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) throws Exception {
        super.close(ctx, promise);
    }
}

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
package org.apache.dubbo.rpc.protocol.tri;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.ProxyFactory;
import org.apache.dubbo.rpc.StatusRpcException;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ConsumerModel;
import org.apache.dubbo.rpc.model.ModuleServiceRepository;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.apache.dubbo.rpc.protocol.tri.support.IGreeter;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2GoAwayFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Verifies the behavior of pending Triple client calls when the underlying HTTP/2 connection is
 * lost or GOAWAY is received.
 *
 * <p>Pending calls must fail as soon as the connection closes (well before the request timeout),
 * and the reported status must be UNAVAILABLE carrying the disconnection reason, matching gRPC
 * semantics (see grpc-java NettyClientHandler#channelInactive and GrpcUtil.Http2Error, and
 * RFC 7540 section 6.8 for GOAWAY stream semantics). See
 * <a href="https://github.com/apache/dubbo/issues/16663">#16663</a>.
 */
class TripleClientConnectionLossTest {

    private static final EventLoopGroup SERVER_GROUP = new NioEventLoopGroup(1);
    private static final long CLIENT_TIMEOUT_MILLIS = 6000L;
    /** How long the GOAWAY-only server keeps the connection open after sending GOAWAY. */
    private static final long GOAWAY_HOLD_MILLIS = 3000L;

    @AfterAll
    static void tearDownAll() {
        SERVER_GROUP.shutdownGracefully();
    }

    /**
     * Starts a raw HTTP/2 (prior-knowledge, h2c) server that performs {@code onFirstRequest} on
     * the connection (parent channel) as soon as the client's first request HEADERS arrive, and
     * never answers the request.
     */
    private static int startEvilServer(Consumer<Channel> onFirstRequest) throws Exception {
        ServerBootstrap bootstrap = new ServerBootstrap();
        bootstrap
                .group(SERVER_GROUP)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast(Http2FrameCodecBuilder.forServer().build())
                                .addLast(new Http2MultiplexHandler(new ChannelInboundHandlerAdapter() {
                                    boolean fired;

                                    @Override
                                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                        if (msg instanceof Http2HeadersFrame && !fired) {
                                            fired = true;
                                            onFirstRequest.accept(ctx.channel().parent());
                                        }
                                        ReferenceCountUtil.release(msg);
                                    }
                                }));
                    }
                });
        int port = NetUtils.getAvailablePort();
        ChannelFuture future = bootstrap.bind(port).sync();
        Assertions.assertTrue(future.isSuccess());
        return port;
    }

    private Result callAgainstEvilServer(Consumer<Channel> onFirstRequest, String label) throws Exception {
        int port = startEvilServer(onFirstRequest);
        ApplicationModel applicationModel = ApplicationModel.defaultModel();
        Protocol protocol = applicationModel.getExtensionLoader(Protocol.class).getExtension("tri");
        try {
            URL consumerUrl = URL.valueOf(
                    "tri://127.0.0.1:" + port + "/" + IGreeter.class.getName() + "?timeout=" + CLIENT_TIMEOUT_MILLIS);
            ModuleServiceRepository serviceRepository =
                    applicationModel.getDefaultModule().getServiceRepository();
            ServiceDescriptor serviceDescriptor = serviceRepository.registerService(IGreeter.class);
            ConsumerModel consumerModel =
                    new ConsumerModel(consumerUrl.getServiceKey(), null, serviceDescriptor, null, null, null);
            consumerUrl = consumerUrl.setServiceModel(consumerModel);

            Invoker<IGreeter> invoker = protocol.refer(IGreeter.class, consumerUrl);
            ProxyFactory proxy =
                    applicationModel.getExtensionLoader(ProxyFactory.class).getAdaptiveExtension();
            IGreeter greeter = proxy.getProxy(invoker);
            Thread.sleep(1000);

            long start = System.nanoTime();
            AtomicReference<Throwable> error = new AtomicReference<>();
            CompletableFuture<Void> done = new CompletableFuture<>();
            Thread caller = new Thread(() -> {
                try {
                    greeter.echo("hello");
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.complete(null);
                }
            });
            caller.start();
            done.get(30, TimeUnit.SECONDS);
            long costMillis = (System.nanoTime() - start) / 1_000_000;
            System.out.println("[" + label + "] cost=" + costMillis + "ms error=" + error.get());
            return new Result(costMillis, error.get());
        } finally {
            protocol.destroy();
        }
    }

    private static StatusRpcException findStatusRpcException(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof StatusRpcException) {
                return (StatusRpcException) c;
            }
        }
        return null;
    }

    private static void assertFastUnavailable(Result result) {
        Assertions.assertNotNull(result.error, "expected an error");
        StatusRpcException statusRpcException = findStatusRpcException(result.error);
        Assertions.assertNotNull(statusRpcException, () -> "no StatusRpcException in chain: " + result.error);
        Assertions.assertEquals(
                TriRpcStatus.Code.UNAVAILABLE,
                statusRpcException.getStatus().code,
                () -> "unexpected status: " + statusRpcException.getStatus());
        Assertions.assertTrue(
                statusRpcException.getStatus().description.contains("Connection closed"),
                () -> "description should carry the disconnection reason: "
                        + statusRpcException.getStatus().description);
        Assertions.assertTrue(
                result.costMillis < CLIENT_TIMEOUT_MILLIS - 1000,
                () -> "call waited until (near) request timeout: " + result.costMillis + "ms");
    }

    @Test
    void connectionClosedMidCallFailsFastWithUnavailable() throws Exception {
        Result result = callAgainstEvilServer(parent -> parent.close(), "close");
        assertFastUnavailable(result);
    }

    @Test
    void goAwayThenCloseFailsFastWithUnavailable() throws Exception {
        Result result = callAgainstEvilServer(
                parent -> parent.writeAndFlush(new DefaultHttp2GoAwayFrame(Http2Error.NO_ERROR.code()))
                        .addListener(f -> parent.close()),
                "goaway+close");
        assertFastUnavailable(result);
    }

    /**
     * Per RFC 7540 section 6.8, streams with id &lt;= GOAWAY last-stream-id may still be
     * processed by the server, so a pending call is allowed to wait; but it must not wait for
     * the request timeout once the connection actually closes (see {@link #GOAWAY_HOLD_MILLIS}),
     * and it must report UNAVAILABLE.
     */
    @Test
    void goAwayOnlyFailsAtConnectionCloseWithUnavailable() throws Exception {
        Result result = callAgainstEvilServer(
                parent -> {
                    parent.writeAndFlush(new DefaultHttp2GoAwayFrame(Http2Error.NO_ERROR.code()));
                    parent.eventLoop().schedule((Runnable) parent::close, GOAWAY_HOLD_MILLIS, TimeUnit.MILLISECONDS);
                },
                "goaway-only");
        assertFastUnavailable(result);
    }

    private static final class Result {
        final long costMillis;
        final Throwable error;

        Result(long costMillis, Throwable error) {
            this.costMillis = costMillis;
            this.error = error;
        }
    }
}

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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.remoting.transport.ChannelHandlerAdapter;
import org.apache.dubbo.remoting.transport.netty4.NettyHttp3ConnectionClient;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.io.File;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.http3.Http3ClientConnectionHandler;
import io.netty.handler.codec.http3.Http3ErrorCode;
import io.netty.handler.codec.http3.Http3GoAwayFrame;
import io.netty.handler.codec.http3.Http3ServerConnectionHandler;
import io.netty.handler.codec.quic.InsecureQuicTokenHandler;
import io.netty.handler.codec.quic.Quic;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicConnectionCloseEvent;
import io.netty.handler.codec.quic.QuicSslContextBuilder;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.remoting.http3.netty4.Constants.PIPELINE_CONFIGURATOR_KEY;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class Http3TripleServerConnectionHandlerTest {

    // the largest client-initiated bidirectional stream ID, 2^62 - 4
    private static final long MAX_REQUEST_STREAM_ID = 4611686018427387900L;

    private final List<Channel> channels = new ArrayList<>();

    private final BlockingQueue<QuicChannel> serverConnections = new LinkedBlockingQueue<>();

    private EventLoopGroup group;

    @BeforeEach
    void setUp() {
        assumeTrue(Quic.isAvailable(), "QUIC native unavailable: " + Quic.unavailabilityCause());
        group = new NioEventLoopGroup(1);
    }

    @AfterEach
    void tearDown() {
        for (Channel channel : channels) {
            channel.close().awaitUninterruptibly(3, TimeUnit.SECONDS);
        }
        if (group != null) {
            group.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).awaitUninterruptibly(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void testGoAwaySentAtMaxConnectionAge() throws Exception {
        InetSocketAddress server = startServer(500L, 30_000L);
        Connection connection = connect(server);

        Long id = connection.goAways.poll(5, TimeUnit.SECONDS);

        assertNotNull(id, "no GOAWAY");
        assertEquals(MAX_REQUEST_STREAM_ID, id);
        long age = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - connection.connectedAt);
        assertTrue(age >= 450, "GOAWAY before the jitter window: " + age + "ms");
        // the requests in progress have the grace period to finish
        assertTrue(connection.channel.isActive());
    }

    @Test
    void testConnectionClosedWithNoErrorAfterGracePeriod() throws Exception {
        InetSocketAddress server = startServer(200L, 500L);
        Connection connection = connect(server);

        assertNotNull(connection.goAways.poll(5, TimeUnit.SECONDS), "no GOAWAY");
        long goAwayAt = System.nanoTime();
        QuicConnectionCloseEvent close = connection.closes.poll(5, TimeUnit.SECONDS);

        assertNotNull(close, "connection not closed");
        long grace = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - goAwayAt);
        assertTrue(grace >= 400, "closed " + grace + "ms after the GOAWAY");
        assertTrue(close.isApplicationClose());
        assertEquals(Http3ErrorCode.H3_NO_ERROR.code(), close.error());
    }

    @Test
    void testNoGoAwayWhenMaxConnectionAgeDisabled() throws Exception {
        InetSocketAddress server = startServer(-1L, 10_000L);
        Connection connection = connect(server);

        assertNull(connection.goAways.poll(1, TimeUnit.SECONDS));
        assertTrue(connection.channel.isActive());
    }

    @Test
    void testDubboClientMovesToNewConnectionOnGoAway() throws Exception {
        // The grace period is longer than the test, so only the GOAWAY can make the client reconnect.
        InetSocketAddress server = startServer(500L, 30_000L);
        FrameworkModel framework = new FrameworkModel();
        NettyHttp3ConnectionClient client = null;
        try {
            URL url = URL.valueOf("tri://127.0.0.1:" + server.getPort())
                    .setScopeModel(framework.newApplication().getDefaultModule())
                    .putAttribute(PIPELINE_CONFIGURATOR_KEY, (Consumer<ChannelPipeline>) pipeline -> {});
            client = new NettyHttp3ConnectionClient(url, new ChannelHandlerAdapter());
            QuicChannel first = serverConnections.poll(5, TimeUnit.SECONDS);
            assertNotNull(first, "client did not connect");

            QuicChannel second = serverConnections.poll(5, TimeUnit.SECONDS);

            assertNotNull(second, "client did not move to a new connection");
            // the client closed the old connection
            first.closeFuture().await(5, TimeUnit.SECONDS);
            assertTrue(first.closeFuture().isDone());
            NettyHttp3ConnectionClient connectionClient = client;
            await().atMost(5, TimeUnit.SECONDS).until(connectionClient::isConnected);
        } finally {
            if (client != null) {
                client.close();
            }
            framework.destroy();
        }
    }

    private InetSocketAddress startServer(long maxConnectionAge, long maxConnectionAgeGrace) throws Exception {
        ChannelHandler codec = Http3.newQuicServerCodecBuilder()
                .sslContext(QuicSslContextBuilder.forServer(
                                resource("/certs/server.key"), null, resource("/certs/server.pem"))
                        .applicationProtocols(Http3.supportedApplicationProtocols())
                        .build())
                .maxIdleTimeout(30, TimeUnit.SECONDS)
                .initialMaxData(1_000_000)
                .initialMaxStreamDataBidirectionalRemote(100_000)
                .initialMaxStreamsBidirectional(100)
                .tokenHandler(InsecureQuicTokenHandler.INSTANCE)
                .handler(new ChannelInitializer<QuicChannel>() {
                    @Override
                    protected void initChannel(QuicChannel ch) {
                        serverConnections.add(ch);
                        ch.pipeline()
                                .addLast(new Http3ServerConnectionHandler(new ChannelInboundHandlerAdapter()))
                                .addLast(new Http3TripleServerConnectionHandler(
                                        maxConnectionAge, maxConnectionAgeGrace));
                    }
                })
                .build();
        Channel channel = new Bootstrap()
                .group(group)
                .channel(NioDatagramChannel.class)
                .handler(codec)
                .bind("127.0.0.1", 0)
                .sync()
                .channel();
        channels.add(channel);
        return (InetSocketAddress) channel.localAddress();
    }

    private Connection connect(InetSocketAddress server) throws Exception {
        ChannelHandler codec = Http3.newQuicClientCodecBuilder()
                .sslContext(QuicSslContextBuilder.forClient()
                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                        .applicationProtocols(Http3.supportedApplicationProtocols())
                        .build())
                .maxIdleTimeout(30, TimeUnit.SECONDS)
                .initialMaxData(1_000_000)
                .initialMaxStreamDataBidirectionalLocal(100_000)
                .build();
        Channel udp = new Bootstrap()
                .group(group)
                .channel(NioDatagramChannel.class)
                .handler(codec)
                .bind(0)
                .sync()
                .channel();
        channels.add(udp);
        Connection connection = new Connection();
        connection.channel = QuicChannel.newBootstrap(udp)
                .handler(new ChannelInitializer<QuicChannel>() {
                    @Override
                    protected void initChannel(QuicChannel ch) {
                        ch.pipeline()
                                .addLast(new Http3ClientConnectionHandler(
                                        new ChannelInboundHandlerAdapter() {
                                            @Override
                                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                                if (msg instanceof Http3GoAwayFrame) {
                                                    connection.goAways.add(((Http3GoAwayFrame) msg).id());
                                                }
                                                ReferenceCountUtil.release(msg);
                                            }
                                        },
                                        null,
                                        null,
                                        null,
                                        true))
                                .addLast(new ChannelInboundHandlerAdapter() {
                                    @Override
                                    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                                        if (evt instanceof QuicConnectionCloseEvent) {
                                            connection.closes.add((QuicConnectionCloseEvent) evt);
                                        }
                                        ctx.fireUserEventTriggered(evt);
                                    }
                                });
                    }
                })
                .remoteAddress(server)
                .connect()
                .get(5, TimeUnit.SECONDS);
        connection.connectedAt = System.nanoTime();
        return connection;
    }

    private static File resource(String path) throws Exception {
        return new File(
                Http3TripleServerConnectionHandlerTest.class.getResource(path).toURI());
    }

    private static final class Connection {

        final BlockingQueue<Long> goAways = new LinkedBlockingQueue<>();

        final BlockingQueue<QuicConnectionCloseEvent> closes = new LinkedBlockingQueue<>();

        QuicChannel channel;

        long connectedAt;
    }
}

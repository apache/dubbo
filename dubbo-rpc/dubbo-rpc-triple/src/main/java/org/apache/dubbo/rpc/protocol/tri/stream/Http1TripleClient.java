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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.io.StreamUtils;
import org.apache.dubbo.remoting.transport.netty4.NettyEventLoopFactory;
import org.apache.dubbo.remoting.transport.netty4.ssl.SslClientTlsHandler;
import org.apache.dubbo.remoting.transport.netty4.ssl.SslContexts;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;

import javax.net.ssl.SSLSession;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.pool.AbstractChannelPoolHandler;
import io.netty.channel.pool.ChannelHealthChecker;
import io.netty.channel.pool.FixedChannelPool;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ImmediateEventExecutor;

/** One bounded pool per HTTP/1.1 reference. A channel handles one exchange at a time. */
public final class Http1TripleClient implements AutoCloseable {
    private final FixedChannelPool pool;
    private final InetSocketAddress peer;

    public Http1TripleClient(URL url, boolean tlsRequired) {
        int timeout = url.getPositiveParameter("connect.timeout", 3000);
        int port = url.getParameter("tri.http1.port", url.getPort());
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid Triple HTTP/1.1 port");
        peer = InetSocketAddress.createUnresolved(url.getHost(), port);
        Bootstrap bootstrap = new Bootstrap()
                .group(NettyEventLoopFactory.NIO_EVENT_LOOP_GROUP.get())
                .channel(NettyEventLoopFactory.socketChannelClass())
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, timeout)
                .option(ChannelOption.TCP_NODELAY, true)
                .remoteAddress(peer);
        Supplier<SslContext> contexts = SslContexts.clientSslContexts(url);
        pool = new FixedChannelPool(
                bootstrap,
                new AbstractChannelPoolHandler() {
                    @Override
                    public void channelCreated(Channel channel) {
                        SslContext context = contexts.get();
                        if (context != null) {
                            channel.pipeline().addLast(SslClientTlsHandler.forUrl(context, peer, url));
                        } else if (tlsRequired) {
                            throw new IllegalStateException("HTTP/1.1 TLS requires a client SSL context");
                        }
                        channel.pipeline().addLast(new HttpClientCodec());
                    }
                },
                ChannelHealthChecker.ACTIVE,
                FixedChannelPool.AcquireTimeoutAction.FAIL,
                timeout,
                url.getPositiveParameter("connections", 8),
                url.getPositiveParameter("tri.http.max-pending", 128));
    }

    public ClientStream open(ClientStream.Listener listener, Executor executor) {
        return new Exchange(listener, executor);
    }

    @Override
    public void close() {
        pool.closeAsync();
    }

    private final class Exchange extends SimpleChannelInboundHandler<HttpObject> implements ClientStream {
        private final Listener listener;
        private final Executor executor;
        private final HttpUnaryResponse response;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final Map<String, Object> attachments = new HashMap<>();
        private volatile Channel channel;
        private Http2Headers headers;
        private byte[] payload;
        private boolean reusable;

        Exchange(Listener listener, Executor executor) {
            this.listener = listener;
            this.executor = executor;
            response = new HttpUnaryResponse(listener);
        }

        @Override
        public void initStream() {}

        @Override
        public void request(int n) {}

        @Override
        public boolean isReady() {
            return !cancelled.get();
        }

        @Override
        public SocketAddress remoteAddress() {
            return peer;
        }

        @Override
        public SSLSession getSslSession() {
            Channel active = channel;
            SslHandler ssl = active == null ? null : active.pipeline().get(SslHandler.class);
            return ssl == null ? null : ssl.engine().getSession();
        }

        @Override
        public Future<?> sendHeader(Http2Headers headers) {
            this.headers = headers;
            return ImmediateEventExecutor.INSTANCE.newSucceededFuture(null);
        }

        @Override
        public Future<?> sendMessage(InputStream message, int messageSize, Compressor compressor) {
            ByteArrayOutputStream body = new ByteArrayOutputStream(Math.max(messageSize, 32));
            try (InputStream in = message) {
                // An empty message stays an empty body: compressors would add a header and trailer.
                if (messageSize > 0) {
                    try (OutputStream out = compressor.decorate(body)) {
                        StreamUtils.copy(in, out);
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to compress message", e);
            }
            payload = body.toByteArray();
            return ImmediateEventExecutor.INSTANCE.newSucceededFuture(null);
        }

        @Override
        public Future<?> halfClose() {
            Future<Channel> acquired = pool.acquire();
            acquired.addListener(f -> {
                if (f.isSuccess()) {
                    Channel ch = acquired.getNow();
                    ch.eventLoop().execute(() -> write(ch));
                } else if (!cancelled.get()) {
                    fail(f.cause());
                }
            });
            return ImmediateEventExecutor.INSTANCE.newSucceededFuture(null);
        }

        private void write(Channel ch) {
            channel = ch;
            if (cancelled.get()) {
                channel = null;
                pool.release(ch);
                return;
            }
            ch.pipeline().addLast(this);
            DefaultFullHttpRequest request = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.POST, headers.path().toString(), Unpooled.wrappedBuffer(payload));
            try {
                for (Map.Entry<CharSequence, CharSequence> entry : headers) {
                    String name = entry.getKey().toString();
                    if (!name.startsWith(":")
                            && !"connection".equalsIgnoreCase(name)
                            && !"host".equalsIgnoreCase(name)
                            && !"transfer-encoding".equalsIgnoreCase(name)
                            && !"content-length".equalsIgnoreCase(name)) {
                        request.headers().add(name, entry.getValue());
                    }
                }
                request.headers().set("host", headers.authority());
                HttpUtil.setContentLength(request, payload.length);
                ch.writeAndFlush(request).addListener(f -> {
                    if (!f.isSuccess() && channel != null) fail(f.cause());
                });
            } catch (RuntimeException error) {
                request.release();
                fail(error);
            }
        }

        @Override
        protected void channelRead0(ChannelHandlerContext context, HttpObject message) {
            if (!message.decoderResult().isSuccess()) {
                fail(message.decoderResult().cause());
                return;
            }
            if (message instanceof HttpResponse) {
                HttpResponse head = (HttpResponse) message;
                reusable = HttpUtil.isKeepAlive(head);
                head.headers().forEach(entry -> attachments.put(entry.getKey(), entry.getValue()));
                response.start(
                        head.status().code(),
                        head.headers().getAll("content-type").size() == 1
                                ? head.headers().get("content-type")
                                : null,
                        head.headers().get("content-encoding"));
            }
            if (message instanceof HttpContent) {
                boolean ok = response.append(((HttpContent) message).content());
                if (!ok || message instanceof LastHttpContent) {
                    release(reusable && message instanceof LastHttpContent);
                    executor.execute(() -> {
                        if (!cancelled.get()) listener.onComplete(response.finish(), attachments, null, false);
                    });
                }
            }
        }

        // All releases run on this channel's event loop. Never return a cancelled exchange
        // with an unread response to another call, or close a channel after it was reused.
        private void release(boolean keepAlive) {
            Channel active = channel;
            if (active == null) return;
            channel = null;
            active.pipeline().remove(this);
            if (!keepAlive) active.close();
            pool.release(active);
        }

        private void fail(Throwable error) {
            release(false);
            executor.execute(() -> listener.onComplete(
                    TriRpcStatus.UNAVAILABLE.withCause(error).withDescription("Triple HTTP/1.1 transport failed"),
                    null,
                    null,
                    false));
        }

        @Override
        public void channelInactive(ChannelHandlerContext context) {
            fail(null);
            context.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
            fail(cause);
        }

        @Override
        public Future<?> cancelByLocal(TriRpcStatus status) {
            cancelled.set(true);
            Channel active = channel;
            if (active != null) active.eventLoop().execute(() -> release(false));
            return ImmediateEventExecutor.INSTANCE.newSucceededFuture(null);
        }
    }
}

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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.config.ConfigurationUtils;
import org.apache.dubbo.common.threadpool.manager.ExecutorRepository;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.remoting.Channel;
import org.apache.dubbo.remoting.ChannelHandler;
import org.apache.dubbo.remoting.RemotingException;
import org.apache.dubbo.remoting.http3.Http3SslContexts;
import org.apache.dubbo.remoting.transport.AbstractServer;
import org.apache.dubbo.remoting.transport.dispatcher.ChannelHandlers;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.quic.InsecureQuicTokenHandler;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ImmediateEventExecutor;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.TRANSPORT_FAILED_CLOSE;
import static org.apache.dubbo.remoting.Constants.EVENT_LOOP_BOSS_POOL_NAME;
import static org.apache.dubbo.remoting.http3.netty4.Constants.PIPELINE_CONFIGURATOR_KEY;

public class NettyHttp3Server extends AbstractServer {

    private Map<String, Channel> channels;
    private Bootstrap bootstrap;
    private EventLoopGroup bossGroup;
    private io.netty.channel.Channel channel;
    private ChannelGroup quicChannels;
    // Retain native handles even if NettyServerHandler removes the Dubbo wrappers during close.
    private final Set<io.netty.channel.Channel> closingChannels = new HashSet<>();
    private final Set<ExecutorService> serverExecutors = new HashSet<>();
    private CompletableFuture<Void> closeAttempt;

    private Consumer<ChannelPipeline> pipelineConfigurator;
    private int serverShutdownTimeoutMills;

    public NettyHttp3Server(URL url, ChannelHandler handler) throws RemotingException {
        super(url, ChannelHandlers.wrap(handler, url));
        rememberExecutor();
    }

    @Override
    public synchronized void reset(URL url) {
        if (isClosing() || isClosed()) {
            return;
        }
        super.reset(url);
        rememberExecutor();
    }

    private void rememberExecutor() {
        ExecutorService executor = ExecutorRepository.getInstance(getUrl().getOrDefaultApplicationModel())
                .getExecutor(getUrl());
        if (executor != null) {
            serverExecutors.add(executor);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    protected void doOpen() throws Throwable {
        bootstrap = new Bootstrap();

        // initialize pipelineConfigurator and serverShutdownTimeoutMills before potential usage to avoid NPE.
        pipelineConfigurator = (Consumer<ChannelPipeline>) getUrl().getAttribute(PIPELINE_CONFIGURATOR_KEY);
        Objects.requireNonNull(pipelineConfigurator, "pipelineConfigurator should be set");
        serverShutdownTimeoutMills = ConfigurationUtils.getServerShutdownTimeout(getUrl().getOrDefaultModuleModel());

        bossGroup = NettyEventLoopFactory.eventLoopGroup(1, EVENT_LOOP_BOSS_POOL_NAME);
        quicChannels = new DefaultChannelGroup(ImmediateEventExecutor.INSTANCE);
        NettyServerHandler nettyServerHandler = new NettyServerHandler(getUrl(), this);
        channels = nettyServerHandler.getChannels();
        try {
            ChannelFuture channelFuture = bootstrap
                    .group(bossGroup)
                    .channel(NioDatagramChannel.class)
                    .handler(Http3Helper.configCodec(Http3.newQuicServerCodecBuilder(), getUrl())
                            .sslContext(Http3SslContexts.buildServerSslContext(getUrl()))
                            .tokenHandler(InsecureQuicTokenHandler.INSTANCE)
                            .handler(new ChannelInitializer<QuicChannel>() {
                                @Override
                                protected void initChannel(QuicChannel ch) {
                                    quicChannels.add(ch);
                                    if (isClosing()) {
                                        ch.close();
                                        return;
                                    }
                                    ChannelPipeline pipeline = ch.pipeline();
                                    pipelineConfigurator.accept(pipeline);
                                    pipeline.addLast(nettyServerHandler);
                                }
                            })
                            .build())
                    .bind(getBindAddress());
            channel = channelFuture.channel();
            channelFuture.syncUninterruptibly();
        } catch (Throwable t) {
            // Constructor failure must not wait indefinitely for an event loop to terminate.
            if (channel != null) {
                channel.close();
            }
            shutdownGroup(System.nanoTime() + MILLISECONDS.toNanos(Math.max(1, serverShutdownTimeoutMills)));
            throw t;
        }
    }

    @Override
    public void close() {
        close(ConfigurationUtils.reCalShutdownTime(serverShutdownTimeoutMills));
    }

    @Override
    public void close(int timeout) {
        long deadline = System.nanoTime() + MILLISECONDS.toNanos(Math.max(0, timeout));
        CompletableFuture<Void> attempt = beginClose(deadline);
        // A completion callback runs on Netty itself. Never block any of our event loops.
        if (inEventLoop()) {
            return;
        }
        try {
            attempt.get(Math.max(0, deadline - System.nanoTime()), NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            logger.warn(TRANSPORT_FAILED_CLOSE, "", "", "HTTP3 close incomplete; resources retained for retry", e);
        }
    }

    @Override
    protected void doClose() {
        close();
    }

    private synchronized CompletableFuture<Void> beginClose(long deadline) {
        if (isClosed()) {
            return CompletableFuture.completedFuture(null);
        }
        if (closeAttempt != null && !closeAttempt.isDone()) {
            return closeAttempt;
        }
        startClose();
        CompletableFuture<Void> attempt = new CompletableFuture<>();
        closeAttempt = attempt;
        try {
            // Same immediate executor shutdown as AbstractServer.close(), without its premature markClosed
            // or repeated per-executor waits. Keep original handles across reset and failed closes.
            for (ExecutorService executor : serverExecutors) {
                executor.shutdownNow();
            }
            rememberChannels();
            closeChannel(channel)
                    .thenCompose(ignored -> closeChildren())
                    .thenCompose(ignored -> shutdownGroup(deadline))
                    .whenComplete((ignored, failure) -> finishClose(attempt, failure));
        } catch (Throwable t) {
            attempt.completeExceptionally(t);
        }
        return attempt;
    }

    private void rememberChannels() {
        if (quicChannels != null) {
            closingChannels.addAll(quicChannels);
        }
        for (Channel child : getChannels()) {
            if (!(child instanceof NettyChannel)) {
                throw new IllegalStateException("Cannot confirm native HTTP3 child close: " + child);
            }
            closingChannels.add(((NettyChannel) child).getNioChannel());
        }
    }

    private synchronized CompletableFuture<Void> closeChildren() {
        rememberChannels();
        // Request every close before waiting, and never trust the Dubbo wrapper's closed flag.
        CompletableFuture<?>[] futures =
                closingChannels.stream().map(this::closeChannel).toArray(CompletableFuture<?>[]::new);
        return CompletableFuture.allOf(futures);
    }

    private CompletableFuture<Void> closeChannel(io.netty.channel.Channel nativeChannel) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        if (nativeChannel == null) {
            result.complete(null);
            return result;
        }
        if (actuallyClosed(nativeChannel)) {
            result.complete(null);
            return result;
        }
        try {
            nativeChannel.close().addListener(future -> {
                if (!future.isSuccess()) {
                    result.completeExceptionally(closeFailure("channel close failed", future.cause()));
                } else if (!actuallyClosed(nativeChannel)) {
                    result.completeExceptionally(
                            closeFailure("channel close succeeded but socket is still open", null));
                } else {
                    result.complete(null);
                }
            });
        } catch (Throwable t) {
            result.completeExceptionally(t);
        }
        return result;
    }

    private boolean actuallyClosed(io.netty.channel.Channel nativeChannel) {
        return !nativeChannel.isOpen() && nativeChannel.closeFuture().isSuccess();
    }

    private CompletableFuture<Void> shutdownGroup(long deadline) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        if (bossGroup == null || bossGroup.isTerminated()) {
            result.complete(null);
            return result;
        }
        try {
            long remaining = Math.max(1, deadline - System.nanoTime());
            Future<?> shutdown = bossGroup.shutdownGracefully(0, remaining, NANOSECONDS);
            shutdown.addListener(future -> {
                if (!future.isSuccess() || !bossGroup.isTerminated()) {
                    result.completeExceptionally(closeFailure("event loop shutdown not confirmed", future.cause()));
                } else {
                    result.complete(null);
                }
            });
        } catch (Throwable t) {
            result.completeExceptionally(t);
        }
        return result;
    }

    private synchronized void finishClose(CompletableFuture<Void> attempt, Throwable failure) {
        if (failure == null) {
            if (channel != null && !actuallyClosed(channel)
                    || closingChannels.stream().anyMatch(child -> !actuallyClosed(child))
                    || quicChannels != null && !quicChannels.isEmpty()
                    || bossGroup != null && !bossGroup.isTerminated()) {
                failure = closeFailure("HTTP3 resources are still open", null);
            }
        }
        if (failure != null) {
            attempt.completeExceptionally(failure);
            return;
        }
        if (channels != null) {
            channels.clear();
        }
        closingChannels.clear();
        serverExecutors.clear();
        markClosed();
        attempt.complete(null);
    }

    private synchronized boolean inEventLoop() {
        if (bossGroup != null) {
            for (io.netty.util.concurrent.EventExecutor executor : bossGroup) {
                if (executor.inEventLoop()) {
                    return true;
                }
            }
        }
        return closingChannels.stream().anyMatch(child -> child.eventLoop().inEventLoop());
    }

    private IllegalStateException closeFailure(String message, Throwable cause) {
        return new IllegalStateException(message + ": " + getLocalAddress(), cause);
    }

    @Override
    protected int getChannelsSize() {
        return channels == null ? 0 : channels.size();
    }

    @Override
    public Collection<Channel> getChannels() {
        return channels == null ? Collections.emptyList() : new ArrayList<>(channels.values());
    }

    @Override
    public Channel getChannel(InetSocketAddress remoteAddress) {
        return channels == null ? null : channels.get(NetUtils.toAddressString(remoteAddress));
    }

    @Override
    public boolean canHandleIdle() {
        return true;
    }

    @Override
    public boolean isBound() {
        return channel != null && channel.isActive();
    }
}

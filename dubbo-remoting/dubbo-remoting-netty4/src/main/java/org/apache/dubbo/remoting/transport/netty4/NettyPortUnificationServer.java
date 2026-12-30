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
import org.apache.dubbo.common.utils.CollectionUtils;
import org.apache.dubbo.common.utils.NamedThreadFactory;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.remoting.Channel;
import org.apache.dubbo.remoting.ChannelEvent;
import org.apache.dubbo.remoting.ChannelHandler;
import org.apache.dubbo.remoting.Constants;
import org.apache.dubbo.remoting.RemotingException;
import org.apache.dubbo.remoting.api.WireProtocol;
import org.apache.dubbo.remoting.api.pu.AbstractPortUnificationServer;
import org.apache.dubbo.remoting.transport.dispatcher.ChannelHandlers;
import org.apache.dubbo.remoting.transport.netty4.ssl.SslContexts;
import org.apache.dubbo.remoting.utils.UrlUtils;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.apache.dubbo.common.constants.CommonConstants.ANYHOST_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.ANYHOST_VALUE;
import static org.apache.dubbo.common.constants.CommonConstants.IO_THREADS_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.KEEP_ALIVE_KEY;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.TRANSPORT_FAILED_CLOSE;
import static org.apache.dubbo.remoting.Constants.EVENT_LOOP_BOSS_POOL_NAME;
import static org.apache.dubbo.remoting.Constants.EVENT_LOOP_WORKER_POOL_NAME;

/**
 * PortUnificationServer.
 */
public class NettyPortUnificationServer extends AbstractPortUnificationServer {

    // Shared across frameworks: destruction of one framework must not reject another server's cleanup.
    // Both threads and queued work are bounded; idle daemon threads retire, with no per-server executor to leak.
    private static final ThreadPoolExecutor CLOSE_EXECUTOR = new ThreadPoolExecutor(
            4,
            4,
            1000,
            MILLISECONDS,
            new ArrayBlockingQueue<>(64),
            new NamedThreadFactory("DubboPortUnificationClose", true),
            new ThreadPoolExecutor.AbortPolicy());

    static {
        CLOSE_EXECUTOR.allowCoreThreadTimeOut(true);
    }

    @SuppressWarnings("rawtypes")
    private static final AtomicReferenceFieldUpdater<NettyPortUnificationServer, Promise> CLOSE_FUTURE =
            AtomicReferenceFieldUpdater.newUpdater(NettyPortUnificationServer.class, Promise.class, "closeFuture");

    private int serverShutdownTimeoutMills;
    /**
     * netty server bootstrap.
     */
    private ServerBootstrap bootstrap;
    /**
     * the boss channel that receive connections and dispatch these to worker channel.
     */
    private volatile io.netty.channel.Channel channel;

    private volatile InetSocketAddress boundAddress;
    private volatile Promise<Void> closeFuture;
    private Future<?> bossShutdown;
    private Future<?> workerShutdown;
    // Created lazily: doOpen0 is called by the superclass constructor, including on failed binds.
    private Set<WireProtocol> closedProtocols;
    private Set<Channel> closingClients;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Map<String, Channel> dubboChannels;

    public NettyPortUnificationServer(URL url, ChannelHandler handler) throws RemotingException {
        super(url, ChannelHandlers.wrap(handler, url));
    }

    @Override
    public void addSupportedProtocol(URL url, ChannelHandler handler) {
        super.addSupportedProtocol(url, ChannelHandlers.wrap(handler, url));
    }

    @Override
    public void close() {
        doClose();
    }

    public synchronized void bind() throws Throwable {
        if (isClosing()) {
            throw new IllegalStateException("Cannot bind a closing server");
        }
        if (!isClosed()) {
            if (channel == null) doOpen();
            return;
        }
        // Exchanger registrations belong to the retired listener. Only its owner may replace it.
        if (!getSupportedUrls().isEmpty() || closeFuture == null || !closeFuture.isSuccess()) {
            throw new IllegalStateException("Cannot reopen a registered or incompletely closed server");
        }

        // A directly bound server can restart after all resources from the previous bind terminated.
        // Keep the completed close promise visible until the new generation has been initialized.
        channel = null;
        bossGroup = null;
        workerGroup = null;
        bossShutdown = null;
        workerShutdown = null;
        closedProtocols = null;
        closingClients = null;
        try {
            doOpen();
        } finally {
            markReopened();
            closeFuture = null;
            if (channel == null) doClose();
        }
    }

    @Override
    public void doOpen0() {
        SslContexts.prepareServerRefresh(getUrl());
        bootstrap = new ServerBootstrap();

        // initialize dubboChannels and serverShutdownTimeoutMills before potential usage to avoid NPE.
        dubboChannels = new ConcurrentHashMap<>();

        // you can customize name and type of client thread pool by THREAD_NAME_KEY and THREADPOOL_KEY in
        // CommonConstants.
        // the handler will be wrapped: MultiMessageHandler->HeartbeatHandler->handler
        // read config before destroy
        serverShutdownTimeoutMills = ConfigurationUtils.getServerShutdownTimeout(getUrl().getOrDefaultModuleModel());

        bossGroup = NettyEventLoopFactory.eventLoopGroup(1, EVENT_LOOP_BOSS_POOL_NAME);
        workerGroup = NettyEventLoopFactory.eventLoopGroup(
                getUrl().getPositiveParameter(IO_THREADS_KEY, Constants.DEFAULT_IO_THREADS),
                EVENT_LOOP_WORKER_POOL_NAME);

        boolean keepalive = getUrl().getParameter(KEEP_ALIVE_KEY, Boolean.FALSE);
        bootstrap
                .group(bossGroup, workerGroup)
                .channel(NettyEventLoopFactory.serverSocketChannelClass())
                .option(ChannelOption.SO_REUSEADDR, Boolean.TRUE)
                .childOption(ChannelOption.TCP_NODELAY, Boolean.TRUE)
                .childOption(ChannelOption.SO_KEEPALIVE, keepalive)
                .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) throws Exception {
                        // All-idle detection is required here: canHandleIdle() reports that this server
                        // closes its own idle connections, which suppresses HeaderExchangeServer's
                        // CloseTimerTask fallback. Without it, sockets that die without a TCP FIN (e.g. a
                        // dropped network path) are never reclaimed. Before the protocol is detected,
                        // NettyPortUnificationServerHandler closes an idle connection; afterwards the protocol's
                        // handlers decide (a connection with a call in progress is not closed for being quiet),
                        // and NettyServerHandler closes the connections they leave to it.
                        final ChannelPipeline p = ch.pipeline();
                        int closeTimeout = UrlUtils.getCloseTimeout(getUrl());
                        p.addLast("idle-state-handler", new IdleStateHandler(0, 0, closeTimeout, MILLISECONDS));
                        NettyChannelHandler nettyChannelHandler =
                                new NettyChannelHandler(dubboChannels, getUrl(), NettyPortUnificationServer.this);
                        NettyPortUnificationServerHandler puHandler = new NettyPortUnificationServerHandler(
                                getUrl(),
                                true,
                                getProtocols(),
                                NettyPortUnificationServer.this,
                                getSupportedUrls(),
                                getSupportedHandlers());
                        p.addLast("channel-handler", nettyChannelHandler);
                        p.addLast("negotiation-protocol", puHandler);
                    }
                });
        // bind

        String bindIp = getUrl().getParameter(Constants.BIND_IP_KEY, getUrl().getHost());
        int bindPort = getUrl().getParameter(Constants.BIND_PORT_KEY, getUrl().getPort());
        if (getUrl().getParameter(ANYHOST_KEY, false) || NetUtils.isInvalidLocalHost(bindIp)) {
            bindIp = ANYHOST_VALUE;
        }
        InetSocketAddress bindAddress = new InetSocketAddress(bindIp, bindPort);
        try {
            ChannelFuture channelFuture = bootstrap.bind(bindAddress);
            channelFuture.syncUninterruptibly();
            boundAddress = (InetSocketAddress) channelFuture.channel().localAddress();
            channel = channelFuture.channel();
        } catch (Throwable t) {
            // A failed rebind cleans up after publishing its new close state in bind().
            if (!isClosed()) doClose();
            throw t;
        }
    }

    private long shutdownTimeout() {
        return Math.max(1, ConfigurationUtils.reCalShutdownTime(serverShutdownTimeoutMills));
    }

    @Override
    public void close(int timeout) {
        closeWithin(Math.max(1, timeout));
    }

    @Override
    public void doClose() {
        closeWithin(shutdownTimeout());
    }

    private void closeWithin(long timeout) {
        long deadline = System.nanoTime() + MILLISECONDS.toNanos(timeout);
        Future<?> completion = initiateClose(timeout);
        // Initiation is lock-free and all potentially blocking cleanup is offloaded, including channel.close().
        if (!inEventLoop(bossGroup) && !inEventLoop(workerGroup)) {
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) {
                completion.awaitUninterruptibly(remaining, java.util.concurrent.TimeUnit.NANOSECONDS);
            }
        }
    }

    private boolean inEventLoop(EventLoopGroup group) {
        if (group != null) {
            for (EventExecutor executor : group) {
                if (executor.inEventLoop()) {
                    return true;
                }
            }
        }
        return false;
    }

    private Future<?> initiateClose(long timeout) {
        for (; ; ) {
            Promise<Void> previous = closeFuture;
            // A timeout only stops the caller's wait, not the shared attempt or its resource ownership.
            if (previous != null && (!previous.isDone() || previous.isSuccess())) {
                return previous;
            }
            Promise<Void> completion = ImmediateEventExecutor.INSTANCE.newPromise();
            if (CLOSE_FUTURE.compareAndSet(this, previous, completion)) {
                startClose();
                executeClose(completion, () -> closeListener(timeout, completion));
                return completion;
            }
        }
    }

    private void executeClose(Promise<Void> completion, Runnable task) {
        try {
            CLOSE_EXECUTOR.execute(() -> {
                try {
                    task.run();
                } catch (Throwable failure) {
                    failClose(completion, failure);
                }
            });
        } catch (RejectedExecutionException failure) {
            // Never run cleanup on the caller/event loop, even during saturation or executor shutdown.
            // No task was accepted: keep the handles and let the next close retry.
            completion.tryFailure(failure);
        }
    }

    private boolean listenerClosed() {
        io.netty.channel.Channel listener = channel;
        return listener == null || (!listener.isOpen() && listener.closeFuture().isSuccess());
    }

    private void closeListener(long timeout, Promise<Void> completion) {
        if (listenerClosed()) {
            // In particular, never enqueue another close/listener onto an already terminated boss loop.
            closeResources(timeout, completion);
            return;
        }
        channel.close()
                .addListener(closed -> executeClose(completion, () -> {
                    if (!closed.isSuccess()) {
                        failClose(completion, closed.cause());
                    } else if (!listenerClosed()) {
                        failClose(completion, new IllegalStateException("Listening channel close is not confirmed"));
                    } else {
                        closeResources(timeout, completion);
                    }
                }));
    }

    private void closeResources(long timeout, Promise<Void> completion) {
        if (closingClients == null) {
            closingClients = Collections.newSetFromMap(new IdentityHashMap<>());
            closedProtocols = Collections.newSetFromMap(new IdentityHashMap<>());
        }
        // Retain accepted sockets even if NettyChannel.close removes their wrappers from dubboChannels.
        closingClients.addAll(getChannels());
        Throwable failure = null;
        for (Channel client : closingClients) {
            if (!clientClosed(client)) {
                try {
                    client.close();
                } catch (Throwable t) {
                    failure = t;
                }
            }
        }
        Map<String, WireProtocol> protocols = getProtocols();
        if (protocols != null) {
            for (WireProtocol protocol : protocols.values()) {
                if (!closedProtocols.contains(protocol)) {
                    try {
                        protocol.close();
                        closedProtocols.add(protocol);
                    } catch (Throwable t) {
                        failure = t;
                    }
                }
            }
        }
        if (failure != null) {
            failClose(completion, failure);
            return;
        }
        closeBootstrap(timeout, completion);
    }

    private boolean clientClosed(Channel client) {
        if (client instanceof NettyChannel) {
            io.netty.channel.Channel socket = ((NettyChannel) client).getNioChannel();
            return !socket.isOpen() && socket.closeFuture().isSuccess();
        }
        return client.isClosed() && !client.isConnected();
    }

    private Future<?> shutdownGroup(EventLoopGroup group, Future<?> previous, long timeout) {
        if (group == null) {
            return ImmediateEventExecutor.INSTANCE.newSucceededFuture(null);
        }
        if (group.isTerminated()) {
            return group.terminationFuture();
        }
        if (previous != null && (!previous.isDone() || previous.isSuccess())) {
            return previous;
        }
        return group.shutdownGracefully(Math.min(2000L, timeout), timeout, MILLISECONDS);
    }

    private void closeBootstrap(long timeout, Promise<Void> completion) {
        Throwable failure = null;
        // Attempt both independently. Preserve each accepted shutdown so retries neither lose nor duplicate it.
        try {
            bossShutdown = shutdownGroup(bossGroup, bossShutdown, timeout);
        } catch (Throwable t) {
            failure = t;
        }
        try {
            workerShutdown = shutdownGroup(workerGroup, workerShutdown, timeout);
        } catch (Throwable t) {
            failure = t;
        }
        if (failure != null) {
            failClose(completion, failure);
            return;
        }
        Future<?> boss = bossShutdown;
        Future<?> worker = workerShutdown;
        AtomicBoolean confirmed = new AtomicBoolean();
        Runnable check = () -> {
            if ((boss.isDone() && !boss.isSuccess())
                    || (worker.isDone() && !worker.isSuccess())
                    || (boss.isSuccess() && worker.isSuccess())) {
                if (confirmed.compareAndSet(false, true)) {
                    try {
                        completeShutdown(boss, worker, completion);
                    } catch (Throwable t) {
                        failClose(completion, t);
                    }
                }
            }
        };
        boss.addListener(ignored -> check.run());
        worker.addListener(ignored -> check.run());
    }

    private boolean groupTerminated(EventLoopGroup group) {
        return group == null
                || (group.isTerminated() && group.terminationFuture().isSuccess());
    }

    private void completeShutdown(Future<?> boss, Future<?> worker, Promise<Void> completion) {
        if (completion.isDone()) {
            return;
        }
        if (boss.isDone() && !boss.isSuccess()) {
            failClose(completion, boss.cause());
        } else if (worker.isDone() && !worker.isSuccess()) {
            failClose(completion, worker.cause());
        } else if (boss.isSuccess() && worker.isSuccess()) {
            if (!listenerClosed()
                    || !groupTerminated(bossGroup)
                    || !groupTerminated(workerGroup)
                    || closingClients.stream().anyMatch(client -> !clientClosed(client))) {
                failClose(completion, new IllegalStateException("Server resources are not confirmed closed"));
                return;
            }
            // Publish closure only after sockets, protocols and both groups have actually completed.
            markClosed();
            completion.trySuccess(null);
        }
    }

    private void failClose(Promise<Void> completion, Throwable failure) {
        Throwable cause = failure == null ? new IllegalStateException("Server close was not confirmed") : failure;
        logger.warn(TRANSPORT_FAILED_CLOSE, "", "", cause.getMessage(), cause);
        completion.tryFailure(cause);
    }

    @Override
    protected int getChannelsSize() {
        return dubboChannels == null ? 0 : dubboChannels.size();
    }

    public boolean isBound() {
        io.netty.channel.Channel boundChannel = channel;
        return boundChannel != null && boundChannel.isActive();
    }

    @Override
    public Collection<Channel> getChannels() {
        Map<String, Channel> clients = dubboChannels;
        return clients == null ? Collections.emptyList() : new ArrayList<>(clients.values());
    }

    @Override
    public Channel getChannel(InetSocketAddress remoteAddress) {
        return dubboChannels == null ? null : dubboChannels.get(NetUtils.toAddressString(remoteAddress));
    }

    public InetSocketAddress getLocalAddress() {
        InetSocketAddress address = boundAddress;
        return address == null ? super.getLocalAddress() : address;
    }

    @Override
    public boolean canHandleIdle() {
        return true;
    }

    @Override
    public void fireChannelEvent(ChannelEvent event) {
        Collection<Channel> channels = getChannels();
        if (CollectionUtils.isEmpty(channels)) {
            return;
        }
        for (Channel channel : channels) {
            try {
                if (channel.isConnected()) {
                    fireChannelEventToChannel(channel, event);
                }
            } catch (Throwable e) {
                logger.warn(
                        TRANSPORT_FAILED_CLOSE,
                        "",
                        "",
                        "Failed to fire channel event to channel: " + channel + ", event: " + event,
                        e);
            }
        }
    }

    /**
     * Fire ChannelEvent to the channel.
     * The event will be handled by protocol-specific handlers (e.g., TripleServerConnectionHandler).
     *
     * @param channel the Dubbo channel
     * @param event the channel event to fire
     */
    private void fireChannelEventToChannel(Channel channel, ChannelEvent event) {
        // Get the underlying netty channel and fire the user event
        if (channel instanceof NettyChannel) {
            io.netty.channel.Channel nettyChannel = ((NettyChannel) channel).getNioChannel();
            if (nettyChannel != null && nettyChannel.isActive()) {
                nettyChannel.pipeline().fireUserEventTriggered(event);
            }
        }
    }
}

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
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.remoting.api.pu.DefaultPuHandler;
import org.apache.dubbo.remoting.utils.UrlUtils;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.net.Socket;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.apache.dubbo.common.constants.CommonConstants.EXT_PROTOCOL;

/**
 * Regression coverage for issue #16558: the Triple (port unification) server never cleans up half-open
 * connections, because it reports {@code canHandleIdle() == true} while installing no idle detection.
 * <p>
 * The former behavior suppresses {@code HeaderExchangeServer}'s CloseTimerTask fallback and leaves dead
 * sockets in ESTABLISHED forever. An accepted child channel must carry an {@link IdleStateHandler}. Before the
 * protocol is detected an all-idle event closes the channel; afterwards the protocol's handlers decide.
 */
class NettyPortUnificationServerIdleTest {

    @Test
    void forwardsNonIdleEventsWithoutClosingChannel() throws Exception {
        NettyChannelHandler handler = new NettyChannelHandler(null, null, null);
        ChannelHandlerContext context = Mockito.mock(ChannelHandlerContext.class);
        Object event = new Object();

        handler.userEventTriggered(context, event);

        Mockito.verify(context).fireUserEventTriggered(event);
        Mockito.verify(context, Mockito.never()).close();
    }

    @Test
    void closesIdleChannelBeforeProtocolDetected() {
        EmbeddedChannel channel = new EmbeddedChannel(new NettyPortUnificationServerHandler(
                null, true, Collections.emptyMap(), null, Collections.emptyMap(), Collections.emptyMap()));

        channel.pipeline().fireUserEventTriggered(IdleStateEvent.FIRST_ALL_IDLE_STATE_EVENT);
        channel.runPendingTasks();

        Assertions.assertFalse(channel.isOpen(), "a connection that never picked a protocol should be closed");
        channel.finishAndReleaseAll();
    }

    @Test
    void forwardsIdleEventsWithoutClosingChannel() throws Exception {
        // Once the protocol is detected its handlers decide what to do with an idle connection: an HTTP/2
        // connection with a quiet open stream must not be closed here.
        NettyChannelHandler handler = new NettyChannelHandler(null, null, null);
        ChannelHandlerContext context = Mockito.mock(ChannelHandlerContext.class);

        handler.userEventTriggered(context, IdleStateEvent.ALL_IDLE_STATE_EVENT);

        Mockito.verify(context).fireUserEventTriggered(IdleStateEvent.ALL_IDLE_STATE_EVENT);
        Mockito.verify(context, Mockito.never()).close();
    }

    @Test
    void acceptedChannelInstallsIdleDetectionAndClosesOnAllIdle() throws Throwable {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("idle-test"));
        URL url = URL.valueOf(
                        "empty://127.0.0.1:" + NetUtils.getAvailablePort() + "?iothreads=1&" + EXT_PROTOCOL + "=tri")
                .setScopeModel(application.getDefaultModule());

        NettyPortUnificationServer server = new NettyPortUnificationServer(url, new DefaultPuHandler());
        try {
            server.bind();
            Assertions.assertTrue(server.isBound());

            Socket client = new Socket();
            client.connect(server.getLocalAddress(), 3000);
            Awaitility.await()
                    .atMost(10, TimeUnit.SECONDS)
                    .untilAsserted(() ->
                            Assertions.assertEquals(1, server.getChannels().size()));

            io.netty.channel.Channel clientChannel =
                    ((NettyChannel) server.getChannels().iterator().next()).getNioChannel();
            Assertions.assertNotNull(clientChannel);

            // The server must actually detect idle connections on its accepted channels.
            Assertions.assertNotNull(
                    clientChannel.pipeline().get(IdleStateHandler.class),
                    "accepted channel has no IdleStateHandler, so half-open sockets are never reclaimed");

            // Firing the all-idle event must close the socket and unregister the Dubbo channel. The client has not
            // sent anything, so the protocol is not detected yet and NettyPortUnificationServerHandler closes it.
            clientChannel.pipeline().fireUserEventTriggered(IdleStateEvent.ALL_IDLE_STATE_EVENT);

            Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
                Assertions.assertTrue(server.getChannels().isEmpty(), "idle channel was not closed");
                Assertions.assertFalse(clientChannel.isOpen(), "idle channel socket is still open");
            });

            client.close();
        } finally {
            server.close();
            framework.destroy();
        }
    }

    @Test
    void idleTimeoutIsResolvedFromCloseTimeoutConfiguration() throws Throwable {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("idle-timeout-test"));
        URL url = URL.valueOf("empty://127.0.0.1:" + NetUtils.getAvailablePort() + "?iothreads=1&" + EXT_PROTOCOL
                        + "=tri&heartbeat=60000&close.timeout=200000")
                .setScopeModel(application.getDefaultModule());

        // The server must derive the idle timeout from the same resolved value HeaderExchangeServer and
        // TripleHttp2Protocol use, so a configured close.timeout is honored instead of a hard-coded constant.
        Assertions.assertEquals(200000, UrlUtils.getCloseTimeout(url));

        NettyPortUnificationServer server = new NettyPortUnificationServer(url, new DefaultPuHandler());
        try {
            server.bind();
            Socket client = new Socket();
            client.connect(server.getLocalAddress(), 3000);
            Awaitility.await()
                    .atMost(10, TimeUnit.SECONDS)
                    .untilAsserted(() ->
                            Assertions.assertEquals(1, server.getChannels().size()));

            io.netty.channel.Channel clientChannel =
                    ((NettyChannel) server.getChannels().iterator().next()).getNioChannel();
            IdleStateHandler idleHandler = clientChannel.pipeline().get(IdleStateHandler.class);
            Assertions.assertNotNull(idleHandler);
            Assertions.assertEquals(200000, idleHandler.getAllIdleTimeInMillis());

            client.close();
        } finally {
            server.close();
            framework.destroy();
        }
    }
}

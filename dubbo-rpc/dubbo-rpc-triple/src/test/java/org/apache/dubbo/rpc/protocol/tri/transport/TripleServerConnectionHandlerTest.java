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
package org.apache.dubbo.rpc.protocol.tri.transport;

import org.apache.dubbo.remoting.event.ReadOnlyEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2GoAwayFrame;
import io.netty.handler.codec.http2.Http2PingFrame;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Ticker;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class TripleServerConnectionHandlerTest {

    private static final long AGE_MS = 1000L;
    private static final long GRACE_MS = 500L;

    /** Intercepts outbound frames written by the handler before the codec encodes them. */
    private static class FrameCapture extends ChannelOutboundHandlerAdapter {
        final List<Object> frames = new ArrayList<>();

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            frames.add(msg);
            promise.setSuccess();
        }

        Http2GoAwayFrame pollGoAway() {
            for (int i = 0; i < frames.size(); i++) {
                if (frames.get(i) instanceof Http2GoAwayFrame) {
                    return (Http2GoAwayFrame) frames.remove(i);
                }
            }
            return null;
        }

        Http2PingFrame pollPing() {
            for (int i = 0; i < frames.size(); i++) {
                if (frames.get(i) instanceof Http2PingFrame) {
                    Http2PingFrame frame = (Http2PingFrame) frames.remove(i);
                    ReferenceCountUtil.release(frame);
                    return frame;
                }
            }
            return null;
        }

        void releaseAll() {
            frames.forEach(ReferenceCountUtil::release);
            frames.clear();
        }
    }

    private static EmbeddedChannel newChannel(
            TripleServerConnectionHandler handler, FrameCapture capture, MockTicker ticker) {
        // Http2FrameCodec must precede the handler in the pipeline (mirrors the
        // production Triple server pipeline); the capture sits between them so
        // raw frame objects can be asserted without HTTP/2 encoding.
        // A MockTicker is injected so the channel clock is fully virtual: the default
        // FreezableTicker follows real System.nanoTime() until frozen, so any real time
        // that passes between channelActive (task scheduling) and the test's time advance
        // leaks into the virtual clock and makes deadline assertions flaky on CI.
        Http2FrameCodec codec = Http2FrameCodecBuilder.forServer().build();
        return EmbeddedChannel.builder()
                .ticker(ticker)
                .handlers(codec, capture, handler)
                .build();
    }

    private static void drainChannelOutbound(EmbeddedChannel channel) {
        Object msg;
        while ((msg = channel.readOutbound()) != null) {
            ReferenceCountUtil.release(msg);
        }
    }

    @Test
    void testReadOnlyEventSendsGoAwayAndDefersShutdownUntilClose() {
        FrameCapture capture = new FrameCapture();
        MockTicker ticker = Ticker.newMockTicker();
        EmbeddedChannel channel = newChannel(new TripleServerConnectionHandler(), capture, ticker);
        try {
            channel.pipeline().fireUserEventTriggered(ReadOnlyEvent.INSTANCE);
            channel.checkException();

            Assertions.assertEquals(1, capture.frames.size(), "read-only mode should send only GOAWAY");
            Http2GoAwayFrame goAway = Assertions.assertInstanceOf(Http2GoAwayFrame.class, capture.frames.get(0));
            Assertions.assertEquals(Http2Error.NO_ERROR.code(), goAway.errorCode());
            Assertions.assertEquals(Integer.MAX_VALUE, goAway.extraStreamIds());

            // Let the full shutdown timeout elapse to catch a premature close without waiting in real time.
            ticker.advance(1, TimeUnit.MINUTES);
            channel.runScheduledPendingTasks();
            channel.checkException();
            Assertions.assertTrue(channel.isActive(), "existing streams need an open connection");
            Assertions.assertEquals(1, capture.frames.size(), "read-only mode should not schedule a final GOAWAY");

            channel.close();
            channel.checkException();
            Assertions.assertNotNull(capture.pollPing(), "explicit close should start the shutdown handshake");
        } finally {
            channel.finishAndReleaseAll();
            capture.releaseAll();
        }
    }

    @Test
    void testGoAwaySentWhenMaxConnectionAgeReached() {
        MockTicker ticker = Ticker.newMockTicker();
        FrameCapture capture = new FrameCapture();
        EmbeddedChannel channel = newChannel(new TripleServerConnectionHandler(AGE_MS, GRACE_MS), capture, ticker);
        Assertions.assertTrue(channel.isActive());
        drainChannelOutbound(channel);

        // No GOAWAY before the -10% jitter bound
        ticker.advance(AGE_MS - AGE_MS / 10 - 1, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
        Assertions.assertNull(capture.pollGoAway(), "GOAWAY must not fire before the jitter window");

        // Advance past the +10% jitter upper bound: advisory GOAWAY must be sent
        ticker.advance(AGE_MS / 10 * 2 + 2, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
        Http2GoAwayFrame goAwayFrame = capture.pollGoAway();
        Assertions.assertNotNull(goAwayFrame, "advisory GOAWAY frame should be sent after max connection age");
        Assertions.assertEquals(Http2Error.NO_ERROR.code(), goAwayFrame.errorCode());
        Assertions.assertEquals(Integer.MAX_VALUE, goAwayFrame.extraStreamIds());
        goAwayFrame.release();

        // Connection stays open during the grace period
        ticker.advance(GRACE_MS - 1, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
        Assertions.assertTrue(channel.isActive());

        // After the grace period close is initiated: the handler's close() path
        // runs the existing graceful shutdown sequence (final GOAWAY + PING).
        // The actual socket close afterwards depends on the PING ACK (or the
        // codec's own graceful-shutdown timeout), which is pre-existing Dubbo
        // behavior and out of scope here — we assert the sequence was started.
        ticker.advance(2, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
        Http2GoAwayFrame shutdownGoAway = capture.pollGoAway();
        Assertions.assertNotNull(shutdownGoAway, "graceful shutdown GOAWAY should be sent after grace period");
        shutdownGoAway.release();
        Assertions.assertNotNull(capture.pollPing(), "graceful shutdown PING should follow the GOAWAY");

        capture.releaseAll();
        channel.finishAndReleaseAll();
    }

    @Test
    void testGoAwaySentWhenAddedToActiveChannel() {
        // The port unification server adds the HTTP/2 handlers after the protocol is detected, when the channel
        // is already active and channelActive will not be called again.
        MockTicker ticker = Ticker.newMockTicker();
        FrameCapture capture = new FrameCapture();
        EmbeddedChannel channel = EmbeddedChannel.builder().ticker(ticker).build();
        Assertions.assertTrue(channel.isActive());
        channel.pipeline()
                .addLast(
                        Http2FrameCodecBuilder.forServer().build(),
                        capture,
                        new TripleServerConnectionHandler(AGE_MS, GRACE_MS));
        drainChannelOutbound(channel);

        ticker.advance(AGE_MS + AGE_MS / 10 + 1, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
        Http2GoAwayFrame goAwayFrame = capture.pollGoAway();
        Assertions.assertNotNull(goAwayFrame, "advisory GOAWAY frame should be sent after max connection age");
        Assertions.assertEquals(Integer.MAX_VALUE, goAwayFrame.extraStreamIds());
        goAwayFrame.release();

        capture.releaseAll();
        channel.finishAndReleaseAll();
    }

    @Test
    void testGoAwaySentOnceWhenAddedDuringRegistration() {
        // Handlers added while the channel is registered (as here, or in a server's child initializer) see both
        // handlerAdded and channelActive; the age must still be scheduled once.
        MockTicker ticker = Ticker.newMockTicker();
        FrameCapture capture = new FrameCapture();
        EmbeddedChannel channel = newChannel(new TripleServerConnectionHandler(AGE_MS, GRACE_MS), capture, ticker);
        drainChannelOutbound(channel);

        ticker.advance(AGE_MS + AGE_MS / 10 + 1, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
        Http2GoAwayFrame goAwayFrame = capture.pollGoAway();
        Assertions.assertNotNull(goAwayFrame);
        goAwayFrame.release();
        Assertions.assertNull(capture.pollGoAway(), "only one advisory GOAWAY should be sent");

        capture.releaseAll();
        channel.finishAndReleaseAll();
    }

    @Test
    void testNoGoAwayWhenDisabledByDefault() {
        MockTicker ticker = Ticker.newMockTicker();
        FrameCapture capture = new FrameCapture();
        EmbeddedChannel channel = newChannel(new TripleServerConnectionHandler(), capture, ticker);
        drainChannelOutbound(channel);
        // Default constructor: maxConnectionAge = -1 (disabled)
        ticker.advance(TimeUnit.HOURS.toMillis(24), TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
        Assertions.assertNull(capture.pollGoAway());
        Assertions.assertTrue(channel.isActive());
        capture.releaseAll();
        channel.finishAndReleaseAll();
    }

    @Test
    void testTasksCancelledOnChannelInactive() {
        MockTicker ticker = Ticker.newMockTicker();
        FrameCapture capture = new FrameCapture();
        EmbeddedChannel channel = newChannel(new TripleServerConnectionHandler(AGE_MS, GRACE_MS), capture, ticker);
        drainChannelOutbound(channel);
        channel.pipeline().fireChannelInactive();
        // Age tasks must have been cancelled: nothing should fire afterwards
        ticker.advance(AGE_MS * 2, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
        Assertions.assertNull(capture.pollGoAway());
        capture.releaseAll();
        channel.finishAndReleaseAll();
    }

    @Test
    void testJitterIsWithinTenPercent() {
        // Verify across many connections that GOAWAY never fires before the
        // -10% jitter bound and always fires by the +10% bound.
        for (int i = 0; i < 50; i++) {
            MockTicker ticker = Ticker.newMockTicker();
            FrameCapture capture = new FrameCapture();
            EmbeddedChannel channel = newChannel(new TripleServerConnectionHandler(AGE_MS, GRACE_MS), capture, ticker);
            drainChannelOutbound(channel);
            ticker.advance(AGE_MS - AGE_MS / 10 - 1, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            Assertions.assertNull(capture.pollGoAway(), "GOAWAY must not fire before the -10% jitter bound");
            ticker.advance(AGE_MS / 10 * 2 + 2, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            Http2GoAwayFrame frame = capture.pollGoAway();
            Assertions.assertNotNull(frame, "GOAWAY must fire by the +10% jitter bound");
            frame.release();
            capture.releaseAll();
            channel.finishAndReleaseAll();
        }
    }
}

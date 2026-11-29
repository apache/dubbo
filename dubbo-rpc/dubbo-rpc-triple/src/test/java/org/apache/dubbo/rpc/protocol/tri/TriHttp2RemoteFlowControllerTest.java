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

import org.apache.dubbo.rpc.model.ApplicationModel;

import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http2.DefaultHttp2Connection;
import io.netty.handler.codec.http2.Http2Connection;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Exception;
import io.netty.handler.codec.http2.Http2RemoteFlowController.FlowControlled;
import io.netty.handler.codec.http2.Http2RemoteFlowController.Listener;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.util.concurrent.EventExecutor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link TriHttp2RemoteFlowController}.
 *
 * @date 2026/08/28
 */
class TriHttp2RemoteFlowControllerTest {

    private static final int TEST_WINDOW_SIZE = 64 * 1024;

    @Test
    void zeroWindowKeepsPendingFrameUntilWindowUpdate() throws Exception {
        Http2Connection connection = new DefaultHttp2Connection(false);
        TriHttp2RemoteFlowController controller = newController(connection, mock(Listener.class));
        Http2Stream stream = connection.local().createStream(1, false);
        int initialWindowSize = controller.initialWindowSize();
        TestFlowControlled frame = new TestFlowControlled(initialWindowSize + 1);

        controller.addFlowControlled(stream, frame);
        controller.writePendingBytes();

        assertEquals(0, controller.windowSize(connection.connectionStream()));
        assertEquals(0, controller.windowSize(stream));
        assertEquals(1, frame.size());
        assertFalse(frame.completed);
        assertNull(frame.error);
        assertTrue(controller.hasFlowControlled(stream));

        controller.incrementWindowSize(connection.connectionStream(), 1);
        controller.incrementWindowSize(stream, 1);
        controller.writePendingBytes();

        assertEquals(0, frame.size());
        assertTrue(frame.completed);
        assertNull(frame.error);
        assertFalse(controller.hasFlowControlled(stream));
    }

    @Test
    void connectionWindowUpdateResumesPendingFramesAcrossStreams() throws Exception {
        Http2Connection connection = new DefaultHttp2Connection(false);
        TriHttp2RemoteFlowController controller = newController(connection, mock(Listener.class));
        Http2Stream firstStream = connection.local().createStream(1, false);
        Http2Stream secondStream = connection.local().createStream(3, false);
        int initialWindowSize = controller.initialWindowSize();
        int frameSize = initialWindowSize - initialWindowSize / 4;
        TestFlowControlled firstFrame = new TestFlowControlled(frameSize);
        TestFlowControlled secondFrame = new TestFlowControlled(frameSize);

        controller.addFlowControlled(firstStream, firstFrame);
        controller.addFlowControlled(secondStream, secondFrame);
        controller.writePendingBytes();

        int remaining = firstFrame.size() + secondFrame.size();
        assertEquals(0, controller.windowSize(connection.connectionStream()));
        assertTrue(remaining > 0);
        assertNull(firstFrame.error);
        assertNull(secondFrame.error);

        controller.incrementWindowSize(connection.connectionStream(), remaining);
        controller.writePendingBytes();

        assertEquals(0, firstFrame.size() + secondFrame.size());
        assertTrue(firstFrame.completed);
        assertTrue(secondFrame.completed);
        assertNull(firstFrame.error);
        assertNull(secondFrame.error);
    }

    @Test
    void frameAddedAtZeroConnectionWindowWaitsForWindowUpdate() throws Exception {
        Http2Connection connection = new DefaultHttp2Connection(false);
        TriHttp2RemoteFlowController controller = newController(connection, mock(Listener.class));
        Http2Stream stream = connection.local().createStream(1, false);
        int initialWindowSize = controller.initialWindowSize();
        TestFlowControlled firstFrame = new TestFlowControlled(initialWindowSize);

        controller.addFlowControlled(stream, firstFrame);
        controller.writePendingBytes();

        assertEquals(0, controller.windowSize(connection.connectionStream()));
        assertEquals(0, controller.windowSize(stream));
        assertTrue(firstFrame.completed);
        assertNull(firstFrame.error);

        TestFlowControlled pendingFrame = new TestFlowControlled(1);
        controller.addFlowControlled(stream, pendingFrame);

        assertEquals(1, pendingFrame.size());
        assertFalse(pendingFrame.completed);
        assertNull(pendingFrame.error);
        assertTrue(controller.hasFlowControlled(stream));

        controller.incrementWindowSize(connection.connectionStream(), 1);
        controller.incrementWindowSize(stream, 1);
        controller.writePendingBytes();

        assertEquals(0, pendingFrame.size());
        assertTrue(pendingFrame.completed);
        assertNull(pendingFrame.error);
        assertFalse(controller.hasFlowControlled(stream));
    }

    @Test
    void windowOverflowStillFailsWithFlowControlError() throws Exception {
        Http2Connection connection = new DefaultHttp2Connection(false);
        TriHttp2RemoteFlowController controller = newController(connection, null);
        Http2Stream stream = connection.local().createStream(1, false);

        Http2Exception exception =
                assertThrows(Http2Exception.class, () -> controller.incrementWindowSize(stream, Integer.MAX_VALUE));

        assertSame(Http2Error.FLOW_CONTROL_ERROR, exception.error());
    }

    private static TriHttp2RemoteFlowController newController(Http2Connection connection, Listener listener)
            throws Http2Exception {
        ChannelHandlerContext context = mock(ChannelHandlerContext.class);
        Channel channel = mock(Channel.class);
        ChannelConfig channelConfig = mock(ChannelConfig.class);
        EventExecutor eventExecutor = mock(EventExecutor.class);
        when(context.channel()).thenReturn(channel);
        when(context.executor()).thenReturn(eventExecutor);
        when(eventExecutor.inEventLoop()).thenReturn(true);
        when(channel.isWritable()).thenReturn(true);
        when(channel.bytesBeforeUnwritable()).thenReturn(Long.MAX_VALUE);
        when(channel.config()).thenReturn(channelConfig);
        when(channelConfig.getWriteBufferLowWaterMark()).thenReturn(32 * 1024);

        TriHttp2RemoteFlowController controller =
                new TriHttp2RemoteFlowController(connection, listener, ApplicationModel.defaultModel());
        controller.channelHandlerContext(context);
        controller.incrementWindowSize(
                connection.connectionStream(), TEST_WINDOW_SIZE - controller.windowSize(connection.connectionStream()));
        controller.initialWindowSize(TEST_WINDOW_SIZE);
        return controller;
    }

    private static final class TestFlowControlled implements FlowControlled {
        private int remaining;
        private Throwable error;
        private boolean completed;

        private TestFlowControlled(int size) {
            remaining = size;
        }

        @Override
        public int size() {
            return remaining;
        }

        @Override
        public void error(ChannelHandlerContext context, Throwable cause) {
            error = cause;
        }

        @Override
        public void writeComplete() {
            completed = true;
        }

        @Override
        public void write(ChannelHandlerContext context, int allowedBytes) {
            remaining -= Math.min(remaining, allowedBytes);
        }

        @Override
        public boolean merge(ChannelHandlerContext context, FlowControlled next) {
            return false;
        }
    }
}

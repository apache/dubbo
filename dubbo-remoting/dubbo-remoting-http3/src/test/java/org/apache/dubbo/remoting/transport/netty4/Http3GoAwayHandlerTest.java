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

import org.apache.dubbo.remoting.api.connection.ConnectionHandler;

import io.netty.buffer.Unpooled;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http3.DefaultHttp3GoAwayFrame;
import io.netty.handler.codec.http3.DefaultHttp3UnknownFrame;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class Http3GoAwayHandlerTest {

    private final ConnectionHandler connectionHandler = mock(ConnectionHandler.class);

    private final EmbeddedChannel connection = new EmbeddedChannel();

    private final EmbeddedChannel controlStream = new EmbeddedChannel(
            connection, DefaultChannelId.newInstance(), true, false, new Http3GoAwayHandler(connectionHandler));

    @Test
    void testGoAwayPassedToConnectionHandler() {
        assertFalse(controlStream.writeInbound(new DefaultHttp3GoAwayFrame(4)));

        verify(connectionHandler).onGoAway(connection);
    }

    @Test
    void testOtherControlFramesReleased() {
        DefaultHttp3UnknownFrame frame =
                new DefaultHttp3UnknownFrame(0x40, Unpooled.buffer().writeByte(1));

        assertFalse(controlStream.writeInbound(frame));

        assertEquals(0, frame.refCnt());
        verifyNoInteractions(connectionHandler);
    }
}

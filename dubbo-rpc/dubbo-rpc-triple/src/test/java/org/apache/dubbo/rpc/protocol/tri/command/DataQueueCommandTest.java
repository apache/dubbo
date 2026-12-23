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
package org.apache.dubbo.rpc.protocol.tri.command;

import org.apache.dubbo.rpc.protocol.tri.stream.TripleStreamChannelFuture;
import org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The frame is allocated on the caller thread, long before the command runs. A command that is dropped on
 * the way (closed channel, failed stream, cancel) must free that buffer, or pooled memory leaks.
 */
class DataQueueCommandTest {

    private final EmbeddedChannel channel = new EmbeddedChannel();
    private final TripleStreamChannelFuture future = new TripleStreamChannelFuture(channel);
    private final ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
    private final ChannelPromise promise = mock(ChannelPromise.class);

    DataQueueCommandTest() {
        future.complete(channel);
    }

    @Test
    void doSendHandsTheBufferToTheChannelWithTheEndStreamFlag() {
        ByteBuf buf = Unpooled.wrappedBuffer(new byte[] {1, 2, 3});
        DataQueueCommand command = DataQueueCommand.create(future, buf, true);
        when(ctx.channel()).thenReturn(channel);
        command.doSend(ctx, promise);

        ArgumentCaptor<Object> frame = ArgumentCaptor.forClass(Object.class);
        verify(ctx).write(frame.capture(), any());
        DefaultHttp2DataFrame data = (DefaultHttp2DataFrame) frame.getValue();
        assertSame(buf, data.content());
        assertTrue(data.isEndStream());
        assertEquals(1, buf.refCnt());
        // the channel owns the buffer now, a later discard must not release it
        command.discard();
        assertEquals(1, buf.refCnt());
    }

    @Test
    void discardReleasesTheBufferOnce() {
        ByteBuf buf = Unpooled.buffer();
        DataQueueCommand command = DataQueueCommand.create(future, buf, false);
        command.discard();
        command.discard();
        assertEquals(0, buf.refCnt());
        assertNull(command.getData());
    }

    @Test
    void doSendAfterDiscardFailsThePromise() {
        DataQueueCommand command = DataQueueCommand.create(future, Unpooled.buffer(), false);
        command.discard();
        command.doSend(ctx, promise);
        verify(promise).tryFailure(any(IllegalStateException.class));
        verify(ctx, never()).write(any(), any());
    }

    @Test
    void cancelReleasesTheBuffer() {
        ByteBuf buf = Unpooled.buffer();
        DataQueueCommand command = DataQueueCommand.create(future, buf, false);
        command.cancel();
        assertEquals(0, buf.refCnt());
    }

    @Test
    void runOnAnInactiveChannelReleasesTheBuffer() {
        ByteBuf buf = Unpooled.buffer();
        DataQueueCommand command = DataQueueCommand.create(future, buf, false);
        EmbeddedChannel closed = new EmbeddedChannel();
        closed.close();
        command.run(closed);
        assertEquals(0, buf.refCnt());
    }

    @Test
    void runWhenTheStreamFailedToOpenReleasesTheBuffer() {
        TripleStreamChannelFuture failed = new TripleStreamChannelFuture(channel);
        failed.completeExceptionally(new IllegalStateException("no stream"));
        ByteBuf buf = Unpooled.buffer();
        DataQueueCommand command = DataQueueCommand.create(failed, buf, false);
        command.run(channel);
        assertEquals(0, buf.refCnt());
    }

    @Test
    void writeQueueReleasesTheBufferWhenTheStreamFailedToOpen() {
        // The queue asks the command for its channel first, and that throws for a failed stream future, so the
        // command's own failure branch is never reached on this path.
        TripleStreamChannelFuture failed = new TripleStreamChannelFuture(channel);
        failed.completeExceptionally(new IllegalStateException("no stream"));
        ByteBuf buf = Unpooled.buffer();
        DataQueueCommand command = DataQueueCommand.create(failed, buf, false);
        new TripleWriteQueue().enqueueFuture(command, Runnable::run);
        assertEquals(0, buf.refCnt());
        assertFalse(command.promise().isSuccess());
    }

    @Test
    void sendOnAnInactiveChannelReleasesTheBuffer() {
        ByteBuf buf = Unpooled.buffer();
        DataQueueCommand command = DataQueueCommand.create(future, buf, false);
        EmbeddedChannel closed = new EmbeddedChannel();
        closed.close();
        when(ctx.channel()).thenReturn(closed);
        command.send(ctx, promise);
        assertEquals(0, buf.refCnt());
    }
}

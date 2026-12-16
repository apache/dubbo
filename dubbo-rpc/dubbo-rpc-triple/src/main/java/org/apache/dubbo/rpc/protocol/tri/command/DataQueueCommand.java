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

import org.apache.dubbo.common.utils.Assert;
import org.apache.dubbo.rpc.protocol.tri.stream.TripleStreamChannelFuture;

import java.util.concurrent.atomic.AtomicReference;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;

/**
 * Writes one finished frame. The command owns the buffer until {@link #doSend} hands it to the channel;
 * every path that drops the command before that point calls {@link #discard()}, which releases it.
 *
 * <p>ceiling: a command still waiting in the write queue when its event loop shuts down is not discarded.
 * Its buffer is freed only with the allocator. Draining the queue on shutdown is the upgrade path.
 */
public class DataQueueCommand extends StreamQueueCommand {

    // discard() can run on the calling thread while doSend runs on the event loop: whoever takes the buffer owns it
    private final AtomicReference<ByteBuf> data;

    private final boolean endStream;

    private DataQueueCommand(TripleStreamChannelFuture streamChannelFuture, ByteBuf data, boolean endStream) {
        super(streamChannelFuture);
        Assert.notNull(data, "data cannot be null.");
        this.data = new AtomicReference<>(data);
        this.endStream = endStream;
    }

    /**
     * @param data finished frame, ownership moves to the command
     */
    public static DataQueueCommand create(
            TripleStreamChannelFuture streamChannelFuture, ByteBuf data, boolean endStream) {
        return new DataQueueCommand(streamChannelFuture, data, endStream);
    }

    @Override
    public void doSend(ChannelHandlerContext ctx, ChannelPromise promise) {
        ByteBuf buf = data.getAndSet(null);
        if (buf == null) {
            promise.tryFailure(new IllegalStateException("Data frame was discarded before it was sent"));
            return;
        }
        ctx.write(new DefaultHttp2DataFrame(buf, endStream), promise);
    }

    @Override
    protected void discard() {
        ByteBuf buf = data.getAndSet(null);
        if (buf != null) {
            buf.release();
        }
    }

    // for test
    public ByteBuf getData() {
        return data.get();
    }

    // for test
    public boolean isEndStream() {
        return endStream;
    }
}

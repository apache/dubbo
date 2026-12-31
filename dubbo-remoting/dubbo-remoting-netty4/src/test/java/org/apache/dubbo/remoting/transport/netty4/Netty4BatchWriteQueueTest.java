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

import java.util.ArrayList;
import java.util.List;

import io.netty.channel.Channel;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class Netty4BatchWriteQueueTest {

    private Channel channel;
    private Netty4BatchWriteQueue writeQueue;
    private List<ChannelPromise> writes;

    @BeforeEach
    void setUp() {
        channel = Mockito.mock(Channel.class);
        EventLoop eventLoop = Mockito.mock(EventLoop.class);
        Mockito.when(channel.eventLoop()).thenReturn(eventLoop);
        // Run the scheduled flush inline so each enqueue issues its write immediately,
        // while the write itself stays pending until the test completes it.
        Mockito.doAnswer(invocation -> {
                    ((Runnable) invocation.getArgument(0)).run();
                    return null;
                })
                .when(eventLoop)
                .execute(Mockito.any(Runnable.class));
        writes = new ArrayList<>();
        Mockito.when(channel.writeAndFlush(Mockito.any())).thenAnswer(invocation -> {
            ChannelPromise write = new DefaultChannelPromise(channel, ImmediateEventExecutor.INSTANCE);
            writes.add(write);
            return write;
        });
        writeQueue = Netty4BatchWriteQueue.createWriteQueue(channel);
    }

    private ChannelPromise newPromise() {
        return new DefaultChannelPromise(channel, ImmediateEventExecutor.INSTANCE);
    }

    @Test
    void testFirstWriteFailureDoesNotFailSecondMessage() {
        ChannelPromise first = newPromise();
        ChannelPromise second = newPromise();
        writeQueue.enqueue("first", first);
        writeQueue.enqueue("second", second);
        Assertions.assertEquals(2, writes.size());

        RuntimeException cause = new RuntimeException("write failed");
        writes.get(0).setFailure(cause);

        Assertions.assertTrue(first.isDone());
        Assertions.assertEquals(cause, first.cause());
        // The second message was flushed by a later write that is still in flight,
        // so the first write must not complete its promise.
        Assertions.assertFalse(second.isDone());

        writes.get(1).setSuccess();
        Assertions.assertTrue(second.isSuccess());
    }

    @Test
    void testFirstWriteSuccessDoesNotSucceedSecondMessage() {
        ChannelPromise first = newPromise();
        ChannelPromise second = newPromise();
        writeQueue.enqueue("first", first);
        writeQueue.enqueue("second", second);
        Assertions.assertEquals(2, writes.size());

        writes.get(0).setSuccess();

        Assertions.assertTrue(first.isSuccess());
        // The second write has not completed yet, so its promise must stay pending
        // instead of inheriting the first write's success.
        Assertions.assertFalse(second.isDone());

        RuntimeException cause = new RuntimeException("write failed");
        writes.get(1).setFailure(cause);
        Assertions.assertTrue(second.isDone());
        Assertions.assertEquals(cause, second.cause());
    }
}

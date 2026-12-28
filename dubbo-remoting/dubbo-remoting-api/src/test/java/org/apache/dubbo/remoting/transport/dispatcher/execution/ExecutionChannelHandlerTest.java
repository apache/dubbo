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
package org.apache.dubbo.remoting.transport.dispatcher.execution;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.remoting.Channel;
import org.apache.dubbo.remoting.ChannelHandler;
import org.apache.dubbo.remoting.exchange.Request;
import org.apache.dubbo.remoting.exchange.Response;

import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * {@link ExecutionChannelHandler}
 */
class ExecutionChannelHandlerTest {

    private static ExecutorService rejectingExecutor() {
        return new AbstractExecutorService() {
            @Override
            public void shutdown() {}

            @Override
            public java.util.List<Runnable> shutdownNow() {
                return java.util.Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }

            @Override
            public void execute(Runnable command) {
                throw new RejectedExecutionException("thread pool is exhausted");
            }
        };
    }

    private static ExecutionChannelHandler handlerWithRejectingExecutor(ChannelHandler handler) {
        return new ExecutionChannelHandler(handler, URL.valueOf("dubbo://127.0.0.1:20880")) {
            @Override
            public ExecutorService getPreferredExecutorService(Object msg) {
                return rejectingExecutor();
            }
        };
    }

    @Test
    void rejectedTwoWayRequestGetsExactlyOneFeedbackResponse() throws Exception {
        Channel channel = Mockito.mock(Channel.class);
        ChannelHandler handler = Mockito.mock(ChannelHandler.class);
        ExecutionChannelHandler executionHandler = handlerWithRejectingExecutor(handler);

        Request request = new Request();
        request.setTwoWay(true);

        // The feedback response has already been sent to the consumer, so received() must
        // return normally. Throwing here makes the transport call caught() with an
        // ExecutionException for the same request, and HeaderExchangeHandler then sends a
        // second SERVER_ERROR response with the same request id.
        Assertions.assertDoesNotThrow(() -> executionHandler.received(channel, request));

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        Mockito.verify(channel, Mockito.times(1)).send(captor.capture());
        Assertions.assertTrue(captor.getValue() instanceof Response);
        Response response = (Response) captor.getValue();
        Assertions.assertEquals(request.getId(), response.getId());
        Assertions.assertEquals(Response.SERVER_THREADPOOL_EXHAUSTED_ERROR, response.getStatus());
        Mockito.verify(handler, Mockito.never()).received(Mockito.any(), Mockito.any());
    }

    @Test
    void rejectedOneWayRequestDoesNotThrow() throws Exception {
        Channel channel = Mockito.mock(Channel.class);
        ChannelHandler handler = Mockito.mock(ChannelHandler.class);
        ExecutionChannelHandler executionHandler = handlerWithRejectingExecutor(handler);

        Request request = new Request();
        request.setTwoWay(false);

        Assertions.assertDoesNotThrow(() -> executionHandler.received(channel, request));
        Mockito.verify(channel, Mockito.never()).send(Mockito.any());
        Mockito.verify(handler, Mockito.never()).received(Mockito.any(), Mockito.any());
    }
}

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
package org.apache.dubbo.rpc.cluster.support;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.FutureContext;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.InvokeMode;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.filter.DemoService;
import org.apache.dubbo.rpc.protocol.dubbo.FutureAdapter;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/**
 * @see BroadcastClusterInvoker
 */
class BroadCastClusterInvokerTest {
    private URL url;
    private Directory<DemoService> dic;
    private RpcInvocation invocation;
    private BroadcastClusterInvoker clusterInvoker;

    private MockInvoker invoker1;
    private MockInvoker invoker2;
    private MockInvoker invoker3;
    private MockInvoker invoker4;

    @BeforeEach
    public void setUp() throws Exception {

        dic = mock(Directory.class);

        invoker1 = new MockInvoker();
        invoker2 = new MockInvoker();
        invoker3 = new MockInvoker();
        invoker4 = new MockInvoker();

        url = URL.valueOf("test://127.0.0.1:8080/test");
        given(dic.getUrl()).willReturn(url);
        given(dic.getConsumerUrl()).willReturn(url);
        given(dic.getInterface()).willReturn(DemoService.class);

        RpcContext.removeServiceContext();
        invocation = new RpcInvocation();
        invocation.setMethodName("test");

        clusterInvoker = new BroadcastClusterInvoker(dic);
    }

    @Test
    void testNormal() {
        given(dic.list(invocation)).willReturn(Arrays.asList(invoker1, invoker2, invoker3, invoker4));
        // Every invoker will be called
        clusterInvoker.invoke(invocation);
        assertTrue(invoker1.isInvoked());
        assertTrue(invoker2.isInvoked());
        assertTrue(invoker3.isInvoked());
        assertTrue(invoker4.isInvoked());
    }

    @Test
    void testEx() {
        given(dic.list(invocation)).willReturn(Arrays.asList(invoker1, invoker2, invoker3, invoker4));
        invoker1.invokeThrowEx();
        assertThrows(RpcException.class, () -> {
            clusterInvoker.invoke(invocation);
        });
        // The default failure percentage is 100, even if a certain invoker#invoke throws an exception, other invokers
        // will still be called
        assertTrue(invoker1.isInvoked());
        assertTrue(invoker2.isInvoked());
        assertTrue(invoker3.isInvoked());
        assertTrue(invoker4.isInvoked());
    }

    @Test
    void testFailPercent() {
        given(dic.list(invocation)).willReturn(Arrays.asList(invoker1, invoker2, invoker3, invoker4));
        // We set the failure percentage to 75, which means that when the number of call failures is 4*(75/100) = 3,
        // an exception will be thrown directly and subsequent invokers will not be called.
        url = url.addParameter("broadcast.fail.percent", 75);
        given(dic.getConsumerUrl()).willReturn(url);
        invoker1.invokeThrowEx();
        invoker2.invokeThrowEx();
        invoker3.invokeThrowEx();
        invoker4.invokeThrowEx();
        assertThrows(RpcException.class, () -> {
            clusterInvoker.invoke(invocation);
        });
        assertTrue(invoker1.isInvoked());
        assertTrue(invoker2.isInvoked());
        assertTrue(invoker3.isInvoked());
        assertFalse(invoker4.isInvoked());
    }

    @Test
    void testZeroFailPercent() {
        given(dic.list(invocation)).willReturn(Arrays.asList(invoker1, invoker2, invoker3, invoker4));
        // A failure percentage of 0 means that the exception is thrown as soon as the first call fails.
        url = url.addParameter("broadcast.fail.percent", 0);
        given(dic.getConsumerUrl()).willReturn(url);
        invoker1.invokeThrowEx();
        assertThrows(RpcException.class, () -> {
            clusterInvoker.invoke(invocation);
        });
        assertTrue(invoker1.isInvoked());
        assertFalse(invoker2.isInvoked());
        assertFalse(invoker3.isInvoked());
        assertFalse(invoker4.isInvoked());
    }

    @Test
    void testFailPercentRoundingDownToZero() {
        given(dic.list(invocation)).willReturn(Arrays.asList(invoker1, invoker2, invoker3, invoker4));
        // With 4 invokers, a failure percentage of 10 gives a threshold of 4*10/100 = 0, so the exception is thrown
        // as soon as the first call fails, as with a failure percentage of 0.
        url = url.addParameter("broadcast.fail.percent", 10);
        given(dic.getConsumerUrl()).willReturn(url);
        invoker2.invokeThrowEx();
        assertThrows(RpcException.class, () -> {
            clusterInvoker.invoke(invocation);
        });
        assertTrue(invoker1.isInvoked());
        assertTrue(invoker2.isInvoked());
        assertFalse(invoker3.isInvoked());
        assertFalse(invoker4.isInvoked());
    }

    @Test
    void testAsyncFailureOfNonLastInvokerIsNotLost() {
        invocation.setInvokeMode(InvokeMode.ASYNC);
        AsyncMockInvoker failing = new AsyncMockInvoker();
        AsyncMockInvoker succeeding = new AsyncMockInvoker();
        given(dic.list(invocation)).willReturn(Arrays.asList(failing, succeeding));

        Result result = clusterInvoker.invoke(invocation);
        CompletableFuture<AppResponse> future = ((AsyncRpcResult) result).getResponseFuture();
        // The broadcast is not complete until every provider has answered.
        assertFalse(future.isDone());

        succeeding.complete("ok");
        assertFalse(future.isDone());
        failing.completeExceptionally(new RpcException("provider down"));

        ExecutionException exception = assertThrows(ExecutionException.class, future::get);
        assertTrue(exception.getCause() instanceof RpcException);
        assertEquals("provider down", exception.getCause().getMessage());
    }

    @Test
    void testAsyncAllSucceedCompletesWithLastResult() throws Exception {
        invocation.setInvokeMode(InvokeMode.ASYNC);
        AsyncMockInvoker first = new AsyncMockInvoker();
        AsyncMockInvoker last = new AsyncMockInvoker();
        given(dic.list(invocation)).willReturn(Arrays.asList(first, last));

        Result result = clusterInvoker.invoke(invocation);
        CompletableFuture<AppResponse> future = ((AsyncRpcResult) result).getResponseFuture();
        last.complete("last");
        assertFalse(future.isDone());
        first.complete("first");

        assertEquals("last", future.get().getValue());
        // RpcContext must expose the combined broadcast future, not the last provider's future.
        CompletableFuture<AppResponse> compatible = FutureContext.getContext().getCompatibleCompletableFuture();
        assertFalse(compatible == last.future);
        assertEquals("last", compatible.get().getValue());
        assertTrue(RpcContext.getServiceContext().getFuture() instanceof FutureAdapter);
        assertEquals("last", RpcContext.getServiceContext().getFuture().get());
    }

    @Test
    void testAsyncBusinessExceptionIsABroadcastFailure() {
        invocation.setInvokeMode(InvokeMode.ASYNC);
        AsyncMockInvoker business = new AsyncMockInvoker();
        AsyncMockInvoker succeeding = new AsyncMockInvoker();
        given(dic.list(invocation)).willReturn(Arrays.asList(business, succeeding));

        Result result = clusterInvoker.invoke(invocation);
        CompletableFuture<AppResponse> future = ((AsyncRpcResult) result).getResponseFuture();
        business.completeWithException(new IllegalStateException("business error"));
        succeeding.complete("ok");

        ExecutionException exception = assertThrows(ExecutionException.class, future::get);
        assertEquals("business error", exception.getCause().getMessage());
    }

    @Test
    void testAsyncCancellationCancelsPendingProviders() {
        invocation.setInvokeMode(InvokeMode.ASYNC);
        AsyncMockInvoker first = new AsyncMockInvoker();
        AsyncMockInvoker second = new AsyncMockInvoker();
        given(dic.list(invocation)).willReturn(Arrays.asList(first, second));

        Result result = clusterInvoker.invoke(invocation);
        CompletableFuture<AppResponse> future = ((AsyncRpcResult) result).getResponseFuture();
        // The combined broadcast future is the one exposed through RpcContext; cancelling it
        // cancels the broadcast instead of completing it with a provider result.
        CompletableFuture<AppResponse> combined = FutureContext.getContext().getCompatibleCompletableFuture();

        assertTrue(combined.cancel(true));
        assertTrue(combined.isCancelled());
        assertTrue(future.isCompletedExceptionally());
        // Cancelling the combined future must cancel every pending provider future.
        assertTrue(first.future.isCancelled());
        assertTrue(second.future.isCancelled());
    }

    @Test
    void testAsyncLaterFailureWinsOverEarlierCancellation() {
        invocation.setInvokeMode(InvokeMode.ASYNC);
        AsyncMockInvoker cancelled = new AsyncMockInvoker();
        AsyncMockInvoker failing = new AsyncMockInvoker();
        given(dic.list(invocation)).willReturn(Arrays.asList(cancelled, failing));

        Result result = clusterInvoker.invoke(invocation);
        CompletableFuture<AppResponse> future = ((AsyncRpcResult) result).getResponseFuture();
        cancelled.future.cancel(true);
        failing.completeWithException(new IllegalStateException("later failure"));

        // Last failure in invocation order wins: the later provider failure, not the
        // earlier cancellation.
        ExecutionException exception = assertThrows(ExecutionException.class, future::get);
        assertEquals("later failure", exception.getCause().getMessage());
        assertFalse(future.isCancelled());
    }

    @Test
    void testAsyncSyncFailureStopsAtThresholdAndWaitsForPending() {
        invocation.setInvokeMode(InvokeMode.ASYNC);
        url = url.addParameter("broadcast.fail.percent", 0);
        given(dic.getConsumerUrl()).willReturn(url);
        AsyncMockInvoker pending = new AsyncMockInvoker();
        MockInvoker throwing = new MockInvoker();
        throwing.invokeThrowEx();
        AsyncMockInvoker neverCalled = new AsyncMockInvoker();
        given(dic.list(invocation)).willReturn(Arrays.asList(pending, throwing, neverCalled));

        Result result = clusterInvoker.invoke(invocation);
        CompletableFuture<AppResponse> future = ((AsyncRpcResult) result).getResponseFuture();
        assertTrue(throwing.isInvoked());
        assertFalse(neverCalled.invoked);
        // The already-started async call is still in flight, so the broadcast cannot complete yet.
        assertFalse(future.isDone());

        pending.complete("ok");
        assertTrue(future.isCompletedExceptionally());
    }
}

class AsyncMockInvoker implements Invoker<DemoService> {
    private final URL url = URL.valueOf("test://127.0.0.1:8080/test");
    final CompletableFuture<AppResponse> future = new CompletableFuture<>();
    boolean invoked = false;

    @Override
    public URL getUrl() {
        return url;
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public void destroy() {}

    @Override
    public Class<DemoService> getInterface() {
        return DemoService.class;
    }

    @Override
    public Result invoke(Invocation invocation) throws RpcException {
        invoked = true;
        return new AsyncRpcResult(future, invocation);
    }

    void complete(Object value) {
        AppResponse response = new AppResponse();
        response.setValue(value);
        future.complete(response);
    }

    void completeWithException(Throwable exception) {
        AppResponse response = new AppResponse();
        response.setException(exception);
        future.complete(response);
    }

    void completeExceptionally(Throwable exception) {
        future.completeExceptionally(exception);
    }
}

class MockInvoker implements Invoker<DemoService> {
    private static int count = 0;
    private URL url = URL.valueOf("test://127.0.0.1:8080/test");
    private boolean throwEx = false;
    private boolean invoked = false;

    @Override
    public URL getUrl() {
        return url;
    }

    @Override
    public boolean isAvailable() {
        return false;
    }

    @Override
    public void destroy() {}

    @Override
    public Class<DemoService> getInterface() {
        return DemoService.class;
    }

    @Override
    public Result invoke(Invocation invocation) throws RpcException {
        invoked = true;
        if (throwEx) {
            throwEx = false;
            throw new RpcException();
        }
        return null;
    }

    public void invokeThrowEx() {
        throwEx = true;
    }

    public boolean isInvoked() {
        return invoked;
    }
}

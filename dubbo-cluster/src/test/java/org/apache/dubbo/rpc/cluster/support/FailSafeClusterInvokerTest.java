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
import org.apache.dubbo.rpc.InvokeMode;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.filter.DemoService;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/**
 * FailfastClusterInvokerTest
 *
 */
@SuppressWarnings("unchecked")
class FailSafeClusterInvokerTest {
    List<Invoker<DemoService>> invokers = new ArrayList<Invoker<DemoService>>();
    URL url = URL.valueOf("test://test:11/test");
    Invoker<DemoService> invoker = mock(Invoker.class);
    RpcInvocation invocation = new RpcInvocation();
    Directory<DemoService> dic;
    Result result = new AppResponse();

    /**
     * @throws java.lang.Exception
     */
    @BeforeEach
    public void setUp() throws Exception {
        RpcContext.removeServiceContext();

        dic = mock(Directory.class);

        given(dic.getUrl()).willReturn(url);
        given(dic.getConsumerUrl()).willReturn(url);
        given(dic.list(invocation)).willReturn(invokers);
        given(dic.getInterface()).willReturn(DemoService.class);
        invocation.setMethodName("method1");

        invokers.add(invoker);
    }

    private void resetInvokerToException() {
        given(invoker.invoke(invocation)).willThrow(new RuntimeException());
        given(invoker.getUrl()).willReturn(url);
        given(invoker.getInterface()).willReturn(DemoService.class);
    }

    private void resetInvokerToNoException() {
        given(invoker.invoke(invocation)).willReturn(result);
        given(invoker.getUrl()).willReturn(url);
        given(invoker.getInterface()).willReturn(DemoService.class);
    }

    // TODO assert error log
    @Test
    void testInvokeException() {
        resetInvokerToException();
        FailsafeClusterInvoker<DemoService> invoker = new FailsafeClusterInvoker<DemoService>(dic);
        invoker.invoke(invocation);
        Assertions.assertNull(RpcContext.getServiceContext().getInvoker());
    }

    @Test
    void testInvokeNoException() {
        resetInvokerToNoException();

        FailsafeClusterInvoker<DemoService> invoker = new FailsafeClusterInvoker<DemoService>(dic);
        Result ret = invoker.invoke(invocation);
        Assertions.assertSame(result, ret);
    }

    @Test
    void testNoInvoke() {
        dic = mock(Directory.class);

        given(dic.getUrl()).willReturn(url);
        given(dic.getConsumerUrl()).willReturn(url);
        given(dic.list(invocation)).willReturn(null);
        given(dic.getInterface()).willReturn(DemoService.class);

        invocation.setMethodName("method1");

        resetInvokerToNoException();

        FailsafeClusterInvoker<DemoService> invoker = new FailsafeClusterInvoker<DemoService>(dic);

        try {
            invoker.invoke(invocation);
        } catch (RpcException e) {
            Assertions.assertTrue(e.getMessage().contains("No provider available"));
            assertFalse(e.getCause() instanceof RpcException);
        }
    }

    @Test
    void testAsyncFailureIsIgnored() {
        invocation.setInvokeMode(InvokeMode.ASYNC);
        CompletableFuture<AppResponse> failed = new CompletableFuture<>();
        failed.completeExceptionally(new RpcException(RpcException.NETWORK_EXCEPTION, "provider unavailable"));
        given(invoker.invoke(invocation)).willReturn(new AsyncRpcResult(failed, invocation));
        given(invoker.getUrl()).willReturn(url);
        given(invoker.getInterface()).willReturn(DemoService.class);

        FailsafeClusterInvoker<DemoService> clusterInvoker = new FailsafeClusterInvoker<>(dic);
        Result ret = clusterInvoker.invoke(invocation);
        // Failsafe ignores the failure for the caller, like the synchronous path does.
        Assertions.assertFalse(ret.hasException());
        Assertions.assertNull(ret.getException());
        Assertions.assertFalse(((AsyncRpcResult) ret).getResponseFuture().isCompletedExceptionally());
        Assertions.assertFalse(
                FutureContext.getContext().getCompatibleCompletableFuture().isCompletedExceptionally());
    }

    @Test
    void testAsyncCancellationIsPreserved() {
        invocation.setInvokeMode(InvokeMode.ASYNC);
        CompletableFuture<AppResponse> pending = new CompletableFuture<>();
        given(invoker.invoke(invocation)).willReturn(new AsyncRpcResult(pending, invocation));
        given(invoker.getUrl()).willReturn(url);
        given(invoker.getInterface()).willReturn(DemoService.class);

        FailsafeClusterInvoker<DemoService> clusterInvoker = new FailsafeClusterInvoker<>(dic);
        clusterInvoker.invoke(invocation);
        CompletableFuture<AppResponse> future = FutureContext.getContext().getCompatibleCompletableFuture();
        Assertions.assertTrue(future.cancel(true));
        Assertions.assertTrue(future.isCancelled());
        Assertions.assertThrows(CancellationException.class, future::join);
    }

    @Test
    void testAsyncBusinessExceptionPassesThrough() {
        invocation.setInvokeMode(InvokeMode.ASYNC);
        AppResponse response = new AppResponse(invocation);
        IllegalStateException businessException = new IllegalStateException("business failure");
        response.setException(businessException);
        given(invoker.invoke(invocation))
                .willReturn(new AsyncRpcResult(CompletableFuture.completedFuture(response), invocation));
        given(invoker.getUrl()).willReturn(url);
        given(invoker.getInterface()).willReturn(DemoService.class);

        FailsafeClusterInvoker<DemoService> clusterInvoker = new FailsafeClusterInvoker<>(dic);
        Result ret = clusterInvoker.invoke(invocation);
        Assertions.assertTrue(ret.hasException());
        Assertions.assertSame(businessException, ret.getException());
    }
}

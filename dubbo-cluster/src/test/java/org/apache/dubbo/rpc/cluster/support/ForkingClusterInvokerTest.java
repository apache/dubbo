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
import org.apache.dubbo.rpc.InvokeMode;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.Directory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

@SuppressWarnings("unchecked")
class ForkingClusterInvokerTest {

    private List<Invoker<ForkingClusterInvokerTest>> invokers = new ArrayList<>();
    private URL url = URL.valueOf("test://test:11/test?forks=2");
    private Invoker<ForkingClusterInvokerTest> invoker1 = mock(Invoker.class);
    private Invoker<ForkingClusterInvokerTest> invoker2 = mock(Invoker.class);
    private Invoker<ForkingClusterInvokerTest> invoker3 = mock(Invoker.class);
    private RpcInvocation invocation = new RpcInvocation();
    private Directory<ForkingClusterInvokerTest> dic;
    private Result result = new AppResponse();

    @BeforeEach
    public void setUp() throws Exception {

        dic = mock(Directory.class);

        given(dic.getUrl()).willReturn(url);
        given(dic.getConsumerUrl()).willReturn(url);
        given(dic.list(invocation)).willReturn(invokers);
        given(dic.getInterface()).willReturn(ForkingClusterInvokerTest.class);

        invocation.setMethodName("method1");

        invokers.add(invoker1);
        invokers.add(invoker2);
        invokers.add(invoker3);
    }

    private void resetInvokerToException() {
        given(invoker1.invoke(any())).willThrow(new RuntimeException());
        given(invoker1.getUrl()).willReturn(url);
        given(invoker1.isAvailable()).willReturn(true);
        given(invoker1.getInterface()).willReturn(ForkingClusterInvokerTest.class);

        given(invoker2.invoke(any())).willThrow(new RuntimeException());
        given(invoker2.getUrl()).willReturn(url);
        given(invoker2.isAvailable()).willReturn(true);
        given(invoker2.getInterface()).willReturn(ForkingClusterInvokerTest.class);

        given(invoker3.invoke(any())).willThrow(new RuntimeException());
        given(invoker3.getUrl()).willReturn(url);
        given(invoker3.isAvailable()).willReturn(true);
        given(invoker3.getInterface()).willReturn(ForkingClusterInvokerTest.class);
    }

    private void resetInvokerToNoException() {
        given(invoker1.invoke(any())).willReturn(result);
        given(invoker1.getUrl()).willReturn(url);
        given(invoker1.isAvailable()).willReturn(true);
        given(invoker1.getInterface()).willReturn(ForkingClusterInvokerTest.class);

        given(invoker2.invoke(any())).willReturn(result);
        given(invoker2.getUrl()).willReturn(url);
        given(invoker2.isAvailable()).willReturn(true);
        given(invoker2.getInterface()).willReturn(ForkingClusterInvokerTest.class);

        given(invoker3.invoke(any())).willReturn(result);
        given(invoker3.getUrl()).willReturn(url);
        given(invoker3.isAvailable()).willReturn(true);
        given(invoker3.getInterface()).willReturn(ForkingClusterInvokerTest.class);
    }

    @Test
    void testInvokeException() {
        resetInvokerToException();
        ForkingClusterInvoker<ForkingClusterInvokerTest> invoker = new ForkingClusterInvoker<>(dic);

        try {
            invoker.invoke(invocation);
            Assertions.fail();
        } catch (RpcException expected) {
            Assertions.assertTrue(expected.getMessage().contains("Failed to forking invoke provider"));
            assertFalse(expected.getCause() instanceof RpcException);
        }
    }

    @Test
    void testClearRpcContext() {
        resetInvokerToException();
        ForkingClusterInvoker<ForkingClusterInvokerTest> invoker = new ForkingClusterInvoker<>(dic);

        String attachKey = "attach";
        String attachValue = "value";

        RpcContext.getClientAttachment().setAttachment(attachKey, attachValue);

        Map<String, Object> attachments = RpcContext.getClientAttachment().getObjectAttachments();
        Assertions.assertTrue(attachments != null && attachments.size() == 1, "set attachment failed!");
        try {
            invoker.invoke(invocation);
            Assertions.fail();
        } catch (RpcException expected) {
            Assertions.assertTrue(
                    expected.getMessage().contains("Failed to forking invoke provider"),
                    "Succeeded to forking invoke provider !");
            assertFalse(expected.getCause() instanceof RpcException);
        }
        Map<String, Object> afterInvoke = RpcContext.getClientAttachment().getObjectAttachments();
        Assertions.assertTrue(afterInvoke != null && afterInvoke.size() == 0, "clear attachment failed!");
    }

    @Test
    void testInvokeNoException() {

        resetInvokerToNoException();

        ForkingClusterInvoker<ForkingClusterInvokerTest> invoker = new ForkingClusterInvoker<>(dic);
        Result ret = invoker.invoke(invocation);
        Assertions.assertSame(result, ret);
    }

    @Test
    void testInvokeTimeout() {
        URL timeoutUrl = URL.valueOf("test://test:11/test?forks=2&timeout=100");
        given(dic.getUrl()).willReturn(timeoutUrl);
        given(dic.getConsumerUrl()).willReturn(timeoutUrl);
        // all providers respond slower than the configured timeout
        for (Invoker<ForkingClusterInvokerTest> mockInvoker : invokers) {
            given(mockInvoker.invoke(any())).willAnswer(invocation -> {
                Thread.sleep(500);
                return result;
            });
            given(mockInvoker.getUrl()).willReturn(timeoutUrl);
            given(mockInvoker.isAvailable()).willReturn(true);
            given(mockInvoker.getInterface()).willReturn(ForkingClusterInvokerTest.class);
        }

        ForkingClusterInvoker<ForkingClusterInvokerTest> invoker = new ForkingClusterInvoker<>(dic);
        RpcException expected = Assertions.assertThrows(RpcException.class, () -> invoker.invoke(invocation));
        Assertions.assertTrue(expected.isTimeout());
        Assertions.assertTrue(expected.getMessage().contains("Failed to forking invoke provider"));
    }

    @Test
    void testInvokeWithIllegalForksParam() {
        URL url = URL.valueOf("test://test:11/test?forks=-1");
        given(dic.getUrl()).willReturn(url);
        given(dic.getConsumerUrl()).willReturn(url);
        given(invoker1.invoke(any())).willReturn(result);
        given(invoker1.getUrl()).willReturn(url);
        given(invoker1.isAvailable()).willReturn(true);
        given(invoker1.getInterface()).willReturn(ForkingClusterInvokerTest.class);

        ForkingClusterInvoker<ForkingClusterInvokerTest> invoker = new ForkingClusterInvoker<>(dic);
        Result ret = invoker.invoke(invocation);
        Assertions.assertSame(result, ret);
    }

    private void stubInvoker(Invoker<ForkingClusterInvokerTest> mockInvoker) {
        given(mockInvoker.getUrl()).willReturn(url);
        given(mockInvoker.isAvailable()).willReturn(true);
        given(mockInvoker.getInterface()).willReturn(ForkingClusterInvokerTest.class);
    }

    private AsyncRpcResult asyncResult(CompletableFuture<AppResponse> future) {
        return new AsyncRpcResult(future, invocation);
    }

    // Fork to every invoker so the test does not depend on load-balance picks.
    private void useAllForks() {
        URL allForksUrl = URL.valueOf("test://test:11/test?forks=3&timeout=5000");
        given(dic.getUrl()).willReturn(allForksUrl);
        given(dic.getConsumerUrl()).willReturn(allForksUrl);
    }

    @Test
    void testFastAsyncFailureDoesNotBeatSlowerSuccess() {
        // The first fork is dispatched first but its future fails at once, as a
        // broken connection or timeout does in async mode. The second fork
        // answers a little later and must win instead.
        CompletableFuture<AppResponse> failed = new CompletableFuture<>();
        failed.completeExceptionally(new RpcException("connection broken"));
        given(invoker1.invoke(any())).willReturn(asyncResult(failed));
        stubInvoker(invoker1);

        AppResponse slowResponse = new AppResponse(invocation);
        slowResponse.setValue("slow-ok");
        CompletableFuture<AppResponse> slow = CompletableFuture.supplyAsync(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return slowResponse;
        });
        AsyncRpcResult slowResult = asyncResult(slow);
        given(invoker2.invoke(any())).willReturn(slowResult);
        stubInvoker(invoker2);
        given(invoker3.invoke(any())).willThrow(new RuntimeException("third broken"));
        stubInvoker(invoker3);
        useAllForks();

        ForkingClusterInvoker<ForkingClusterInvokerTest> invoker = new ForkingClusterInvoker<>(dic);
        Result ret = invoker.invoke(invocation);
        Assertions.assertSame(slowResult, ret);
        Assertions.assertEquals("slow-ok", ret.getValue());
    }

    @Test
    void testAllAsyncFailuresThrowRpcException() {
        CompletableFuture<AppResponse> failed1 = new CompletableFuture<>();
        failed1.completeExceptionally(new RpcException("first broken"));
        given(invoker1.invoke(any())).willReturn(asyncResult(failed1));
        stubInvoker(invoker1);

        CompletableFuture<AppResponse> failed2 = new CompletableFuture<>();
        failed2.completeExceptionally(new RpcException("second broken"));
        given(invoker2.invoke(any())).willReturn(asyncResult(failed2));
        stubInvoker(invoker2);
        given(invoker3.invoke(any())).willThrow(new RuntimeException("third broken"));
        stubInvoker(invoker3);
        useAllForks();

        ForkingClusterInvoker<ForkingClusterInvokerTest> invoker = new ForkingClusterInvoker<>(dic);
        RpcException expected = Assertions.assertThrows(RpcException.class, () -> invoker.invoke(invocation));
        Assertions.assertTrue(expected.getMessage().contains("Failed to forking invoke provider"));
    }

    @Test
    void testAsyncModeReturnsFutureCompletedByFirstSuccess() throws Exception {
        invocation.setInvokeMode(InvokeMode.ASYNC);
        CompletableFuture<AppResponse> failed = new CompletableFuture<>();
        failed.completeExceptionally(new RpcException("connection broken"));
        given(invoker1.invoke(any())).willReturn(asyncResult(failed));
        stubInvoker(invoker1);

        AppResponse slowResponse = new AppResponse(invocation);
        slowResponse.setValue("slow-ok");
        CompletableFuture<AppResponse> slow = CompletableFuture.supplyAsync(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return slowResponse;
        });
        AsyncRpcResult slowResult = asyncResult(slow);
        given(invoker2.invoke(any())).willAnswer(invocationOnMock -> {
            Thread.sleep(200);
            return slowResult;
        });
        stubInvoker(invoker2);
        given(invoker3.invoke(any())).willThrow(new RuntimeException("third broken"));
        stubInvoker(invoker3);
        useAllForks();

        ForkingClusterInvoker<ForkingClusterInvokerTest> invoker = new ForkingClusterInvoker<>(dic);
        Result ret = invoker.invoke(invocation);
        Assertions.assertTrue(ret instanceof AsyncRpcResult);
        AppResponse response = ((AsyncRpcResult) ret).getResponseFuture().get(5, TimeUnit.SECONDS);
        Assertions.assertEquals("slow-ok", response.getValue());
    }

    @Test
    void testAsyncModeDeterminedFromUrlParameter() throws Exception {
        // In the normal proxy path nobody preselects the invoke mode before
        // the cluster layer: async comes from the consumer URL (async=true),
        // so a null invokeMode must not fall back to the blocking path.
        Assertions.assertNull(invocation.getInvokeMode());
        URL asyncUrl = URL.valueOf("test://test:11/test?forks=3&timeout=5000&async=true");
        given(dic.getUrl()).willReturn(asyncUrl);
        given(dic.getConsumerUrl()).willReturn(asyncUrl);

        AppResponse slowResponse = new AppResponse(invocation);
        slowResponse.setValue("slow-ok");
        CompletableFuture<AppResponse> slow = CompletableFuture.supplyAsync(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return slowResponse;
        });
        AsyncRpcResult slowResult = asyncResult(slow);
        for (Invoker<ForkingClusterInvokerTest> mockInvoker : invokers) {
            given(mockInvoker.invoke(any())).willReturn(slowResult);
            stubInvoker(mockInvoker);
        }

        ForkingClusterInvoker<ForkingClusterInvokerTest> invoker = new ForkingClusterInvoker<>(dic);
        Result ret = invoker.invoke(invocation);
        Assertions.assertTrue(ret instanceof AsyncRpcResult);
        Assertions.assertNotSame(slowResult, ret);
        AppResponse response = ((AsyncRpcResult) ret).getResponseFuture().get(5, TimeUnit.SECONDS);
        Assertions.assertEquals("slow-ok", response.getValue());
    }

    @Test
    void testAsyncModeTimesOutWhenNoForkCompletes() throws Exception {
        invocation.setInvokeMode(InvokeMode.ASYNC);
        URL timeoutUrl = URL.valueOf("test://test:11/test?forks=3&timeout=200");
        given(dic.getUrl()).willReturn(timeoutUrl);
        given(dic.getConsumerUrl()).willReturn(timeoutUrl);
        // No fork ever completes: the returned future must still finish,
        // exceptionally, once the configured timeout elapses.
        for (Invoker<ForkingClusterInvokerTest> mockInvoker : invokers) {
            given(mockInvoker.invoke(any())).willReturn(asyncResult(new CompletableFuture<>()));
            stubInvoker(mockInvoker);
        }

        ForkingClusterInvoker<ForkingClusterInvokerTest> invoker = new ForkingClusterInvoker<>(dic);
        Result ret = invoker.invoke(invocation);
        Assertions.assertTrue(ret instanceof AsyncRpcResult);
        ExecutionException expected = Assertions.assertThrows(
                ExecutionException.class,
                () -> ((AsyncRpcResult) ret).getResponseFuture().get(5, TimeUnit.SECONDS));
        Assertions.assertTrue(expected.getCause() instanceof RpcException);
        Assertions.assertTrue(((RpcException) expected.getCause()).isTimeout());
        Assertions.assertTrue(expected.getCause().getMessage().contains("Failed to forking invoke provider"));
    }

    @Test
    void testAsyncAllFailuresCompleteWithRpcException() throws Exception {
        invocation.setInvokeMode(InvokeMode.ASYNC);
        // Forks that throw surface wrapped in CompletionException; the
        // combined future must expose the same RpcException contract as the
        // blocking path, not the raw wrapper.
        for (Invoker<ForkingClusterInvokerTest> mockInvoker : invokers) {
            given(mockInvoker.invoke(any())).willThrow(new RuntimeException("broken"));
            stubInvoker(mockInvoker);
        }
        useAllForks();

        ForkingClusterInvoker<ForkingClusterInvokerTest> invoker = new ForkingClusterInvoker<>(dic);
        Result ret = invoker.invoke(invocation);
        Assertions.assertTrue(ret instanceof AsyncRpcResult);
        ExecutionException expected = Assertions.assertThrows(
                ExecutionException.class,
                () -> ((AsyncRpcResult) ret).getResponseFuture().get(5, TimeUnit.SECONDS));
        Assertions.assertTrue(expected.getCause() instanceof RpcException);
        Assertions.assertFalse(expected.getCause() instanceof CompletionException);
        Assertions.assertTrue(expected.getCause().getMessage().contains("Failed to forking invoke provider"));
    }
}

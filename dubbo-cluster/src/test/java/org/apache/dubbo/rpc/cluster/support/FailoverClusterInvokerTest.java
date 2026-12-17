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
import org.apache.dubbo.metrics.event.MetricsDispatcher;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.InvokeMode;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.SingleRouterChain;
import org.apache.dubbo.rpc.cluster.directory.StaticDirectory;
import org.apache.dubbo.rpc.cluster.router.state.BitList;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.protocol.AbstractInvoker;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

@SuppressWarnings("unchecked")
class FailoverClusterInvokerTest {
    private final int retries = 5;
    private final URL url = URL.valueOf("test://test:11/test?retries=" + retries);
    private final Invoker<FailoverClusterInvokerTest> invoker1 = mock(Invoker.class);
    private final Invoker<FailoverClusterInvokerTest> invoker2 = mock(Invoker.class);
    private final RpcInvocation invocation = new RpcInvocation();
    private final Result expectedResult = new AppResponse();
    private final List<Invoker<FailoverClusterInvokerTest>> invokers = new ArrayList<>();
    private Directory<FailoverClusterInvokerTest> dic;

    /**
     * @throws java.lang.Exception
     */
    @BeforeEach
    public void setUp() throws Exception {
        ApplicationModel.defaultModel().getBeanFactory().registerBean(MetricsDispatcher.class);
        dic = mock(Directory.class);

        given(dic.getUrl()).willReturn(url);
        given(dic.getConsumerUrl()).willReturn(url);
        given(dic.list(invocation)).willReturn(invokers);
        given(dic.getInterface()).willReturn(FailoverClusterInvokerTest.class);
        invocation.setMethodName("method1");

        invokers.add(invoker1);
        invokers.add(invoker2);
    }

    @Test
    void testInvokeWithRuntimeException() {
        given(invoker1.invoke(invocation)).willThrow(new RuntimeException());
        given(invoker1.isAvailable()).willReturn(true);
        given(invoker1.getUrl()).willReturn(url);
        given(invoker1.getInterface()).willReturn(FailoverClusterInvokerTest.class);

        given(invoker2.invoke(invocation)).willThrow(new RuntimeException());
        given(invoker2.isAvailable()).willReturn(true);
        given(invoker2.getUrl()).willReturn(url);
        given(invoker2.getInterface()).willReturn(FailoverClusterInvokerTest.class);

        FailoverClusterInvoker<FailoverClusterInvokerTest> invoker = new FailoverClusterInvoker<>(dic);
        try {
            invoker.invoke(invocation);
            fail();
        } catch (RpcException actualException) {
            assertEquals(0, actualException.getCode());
            assertFalse(actualException.getCause() instanceof RpcException);
        }
    }

    @Test
    void testInvokeWithRPCException() {
        given(invoker1.invoke(invocation)).willThrow(new RpcException());
        given(invoker1.isAvailable()).willReturn(true);
        given(invoker1.getUrl()).willReturn(url);
        given(invoker1.getInterface()).willReturn(FailoverClusterInvokerTest.class);

        given(invoker2.invoke(invocation)).willReturn(expectedResult);
        given(invoker2.isAvailable()).willReturn(true);
        given(invoker2.getUrl()).willReturn(url);
        given(invoker2.getInterface()).willReturn(FailoverClusterInvokerTest.class);

        FailoverClusterInvoker<FailoverClusterInvokerTest> invoker = new FailoverClusterInvoker<>(dic);
        for (int i = 0; i < 100; i++) {
            Result actualResult = invoker.invoke(invocation);
            assertSame(expectedResult, actualResult);
        }
    }

    @Test
    void testInvoke_retryTimes() {
        given(invoker1.invoke(invocation)).willThrow(new RpcException(RpcException.TIMEOUT_EXCEPTION));
        given(invoker1.isAvailable()).willReturn(false);
        given(invoker1.getUrl()).willReturn(url);
        given(invoker1.getInterface()).willReturn(FailoverClusterInvokerTest.class);

        given(invoker2.invoke(invocation)).willThrow(new RpcException());
        given(invoker2.isAvailable()).willReturn(false);
        given(invoker2.getUrl()).willReturn(url);
        given(invoker2.getInterface()).willReturn(FailoverClusterInvokerTest.class);

        FailoverClusterInvoker<FailoverClusterInvokerTest> invoker = new FailoverClusterInvoker<>(dic);
        try {
            Result actualResult = invoker.invoke(invocation);
            assertSame(expectedResult, actualResult);
            fail();
        } catch (RpcException actualException) {
            assertTrue((actualException.isTimeout() || actualException.getCode() == 0));
            assertTrue(actualException.getMessage().indexOf((retries + 1) + " times") > 0);
        }
    }

    @Test
    void testInvoke_retryTimes2() {
        int finalRetries = 1;
        given(invoker1.invoke(invocation)).willThrow(new RpcException(RpcException.TIMEOUT_EXCEPTION));
        given(invoker1.isAvailable()).willReturn(false);
        given(invoker1.getUrl()).willReturn(url);
        given(invoker1.getInterface()).willReturn(FailoverClusterInvokerTest.class);

        given(invoker2.invoke(invocation)).willThrow(new RpcException());
        given(invoker2.isAvailable()).willReturn(false);
        given(invoker2.getUrl()).willReturn(url);
        given(invoker2.getInterface()).willReturn(FailoverClusterInvokerTest.class);

        RpcContext rpcContext = RpcContext.getContext();
        rpcContext.setAttachment("retries", finalRetries);

        FailoverClusterInvoker<FailoverClusterInvokerTest> invoker = new FailoverClusterInvoker<>(dic);
        try {
            Result actualResult = invoker.invoke(invocation);
            assertSame(expectedResult, actualResult);
            fail();
        } catch (RpcException actualException) {
            assertTrue((actualException.isTimeout() || actualException.getCode() == 0));
            assertTrue(actualException.getMessage().indexOf((finalRetries + 1) + " times") > 0);
        }
    }

    @Test
    void testInvoke_retryTimes_withBizException() {
        given(invoker1.invoke(invocation)).willThrow(new RpcException(RpcException.BIZ_EXCEPTION));
        given(invoker1.isAvailable()).willReturn(false);
        given(invoker1.getUrl()).willReturn(url);
        given(invoker1.getInterface()).willReturn(FailoverClusterInvokerTest.class);

        given(invoker2.invoke(invocation)).willThrow(new RpcException(RpcException.BIZ_EXCEPTION));
        given(invoker2.isAvailable()).willReturn(false);
        given(invoker2.getUrl()).willReturn(url);
        given(invoker2.getInterface()).willReturn(FailoverClusterInvokerTest.class);

        FailoverClusterInvoker<FailoverClusterInvokerTest> invoker = new FailoverClusterInvoker<>(dic);
        try {
            Result actualResult = invoker.invoke(invocation);
            assertSame(expectedResult, actualResult);
            fail();
        } catch (RpcException actualException) {
            assertEquals(RpcException.BIZ_EXCEPTION, actualException.getCode());
        }
    }

    @Test
    void testInvoke_without_retry() {
        int withoutRetry = 0;
        final URL url = URL.valueOf(
                "test://localhost/" + Demo.class.getName() + "?loadbalance=roundrobin&retries=" + withoutRetry);
        RpcException exception = new RpcException(RpcException.TIMEOUT_EXCEPTION);
        MockInvoker<Demo> invoker1 = new MockInvoker<>(Demo.class, url);
        invoker1.setException(exception);

        MockInvoker<Demo> invoker2 = new MockInvoker<>(Demo.class, url);
        invoker2.setException(exception);

        final List<Invoker<Demo>> invokers = new ArrayList<>();
        invokers.add(invoker1);
        invokers.add(invoker2);

        try {
            Directory<Demo> dic = new MockDirectory<>(url, invokers);
            FailoverClusterInvoker<Demo> clusterInvoker = new FailoverClusterInvoker<>(dic);
            RpcInvocation inv = new RpcInvocation();
            inv.setMethodName("test");
            clusterInvoker.invoke(inv);
        } catch (RpcException actualException) {
            assertTrue(actualException.getCause() instanceof RpcException);
            assertEquals(RpcException.TIMEOUT_EXCEPTION, actualException.getCode());
        }
    }

    @Test
    void testInvoke_when_retry_illegal() {
        int illegalRetry = -1;
        final URL url = URL.valueOf(
                "test://localhost/" + Demo.class.getName() + "?loadbalance=roundrobin&retries=" + illegalRetry);
        RpcException exception = new RpcException(RpcException.TIMEOUT_EXCEPTION);
        MockInvoker<Demo> invoker1 = new MockInvoker<>(Demo.class, url);
        invoker1.setException(exception);

        MockInvoker<Demo> invoker2 = new MockInvoker<>(Demo.class, url);
        invoker2.setException(exception);

        final List<Invoker<Demo>> invokers = new ArrayList<>();
        invokers.add(invoker1);
        invokers.add(invoker2);

        try {
            Directory<Demo> dic = new MockDirectory<>(url, invokers);
            FailoverClusterInvoker<Demo> clusterInvoker = new FailoverClusterInvoker<>(dic);
            RpcInvocation inv = new RpcInvocation();
            inv.setMethodName("test");
            clusterInvoker.invoke(inv);
        } catch (RpcException actualException) {
            assertTrue(actualException.getCause() instanceof RpcException);
            assertEquals(RpcException.TIMEOUT_EXCEPTION, actualException.getCode());
        }
    }

    @Test
    void testNoInvoke() {
        dic = mock(Directory.class);

        given(dic.getUrl()).willReturn(url);
        given(dic.getConsumerUrl()).willReturn(url);
        given(dic.list(invocation)).willReturn(null);
        given(dic.getInterface()).willReturn(FailoverClusterInvokerTest.class);
        invocation.setMethodName("method1");

        invokers.add(invoker1);

        FailoverClusterInvoker<FailoverClusterInvokerTest> invoker = new FailoverClusterInvoker<>(dic);
        try {
            invoker.invoke(invocation);
            fail();
        } catch (RpcException actualException) {
            assertFalse(actualException.getCause() instanceof RpcException);
        }
    }

    /**
     * When invokers in directory changes after a failed request but just before a retry effort,
     * then we should reselect from the latest invokers before retry.
     */
    @Test
    void testInvokerDestroyAndReList() {
        final URL url =
                URL.valueOf("test://localhost/" + Demo.class.getName() + "?loadbalance=roundrobin&retries=" + retries);
        RpcException exception = new RpcException(RpcException.TIMEOUT_EXCEPTION);
        MockInvoker<Demo> invoker1 = new MockInvoker<>(Demo.class, url);
        invoker1.setException(exception);

        MockInvoker<Demo> invoker2 = new MockInvoker<>(Demo.class, url);
        invoker2.setException(exception);

        final List<Invoker<Demo>> invokers = new ArrayList<>();
        invokers.add(invoker1);
        invokers.add(invoker2);

        MockDirectory<Demo> dic = new MockDirectory<>(url, invokers);

        Callable<Object> callable = () -> {
            // Simulation: all invokers are destroyed
            for (Invoker<Demo> invoker : invokers) {
                invoker.destroy();
            }
            invokers.clear();
            MockInvoker<Demo> invoker3 = new MockInvoker<>(Demo.class, url);
            invoker3.setResult(AsyncRpcResult.newDefaultAsyncResult(mock(RpcInvocation.class)));
            invokers.add(invoker3);
            dic.notify(invokers);
            return null;
        };
        invoker1.setCallable(callable);
        invoker2.setCallable(callable);

        RpcInvocation inv = new RpcInvocation();
        inv.setMethodName("test");

        FailoverClusterInvoker<Demo> clusterInvoker = new FailoverClusterInvoker<>(dic);
        clusterInvoker.invoke(inv);
    }

    private void stubAsyncInvokers(org.mockito.stubbing.Answer<Result> answer) {
        URL url1 = URL.valueOf("test://127.0.0.1:20880/test?retries=" + retries);
        URL url2 = URL.valueOf("test://127.0.0.1:20881/test?retries=" + retries);
        given(invoker1.isAvailable()).willReturn(true);
        given(invoker1.getUrl()).willReturn(url1);
        given(invoker1.getInterface()).willReturn(FailoverClusterInvokerTest.class);
        given(invoker1.invoke(invocation)).willAnswer(answer);
        given(invoker2.isAvailable()).willReturn(true);
        given(invoker2.getUrl()).willReturn(url2);
        given(invoker2.getInterface()).willReturn(FailoverClusterInvokerTest.class);
        given(invoker2.invoke(invocation)).willAnswer(answer);
        invocation.setInvokeMode(InvokeMode.ASYNC);
    }

    private AsyncRpcResult asyncResult(CompletableFuture<AppResponse> future) {
        return new AsyncRpcResult(future, invocation);
    }

    private AsyncRpcResult asyncSuccess(Object value) {
        AppResponse response = new AppResponse(invocation);
        response.setValue(value);
        return asyncResult(CompletableFuture.completedFuture(response));
    }

    @Test
    void testAsyncFailureRetriesOnAnotherInvoker() throws Exception {
        CompletableFuture<AppResponse> firstFuture = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();
        List<Object> calledInvokers = new ArrayList<>();
        stubAsyncInvokers(mockInvocation -> {
            calledInvokers.add(mockInvocation.getMock());
            if (calls.incrementAndGet() == 1) {
                return asyncResult(firstFuture);
            }
            return asyncSuccess("ok");
        });

        FailoverClusterInvoker<FailoverClusterInvokerTest> clusterInvoker = new FailoverClusterInvoker<>(dic);
        Result result = clusterInvoker.invoke(invocation);
        assertEquals(1, calls.get());

        // In async mode the protocol invoker does not throw: the future completes exceptionally.
        firstFuture.completeExceptionally(new RpcException(RpcException.TIMEOUT_EXCEPTION, "timeout"));

        assertEquals("ok", result.get().getValue());
        assertEquals(2, calls.get());
        assertNotSame(calledInvokers.get(0), calledInvokers.get(1));
    }

    @Test
    void testAsyncAlreadyFailedResultRetries() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        stubAsyncInvokers(mockInvocation -> {
            if (calls.incrementAndGet() == 1) {
                CompletableFuture<AppResponse> failed = new CompletableFuture<>();
                failed.completeExceptionally(new RpcException(RpcException.NETWORK_EXCEPTION, "broken pipe"));
                return asyncResult(failed);
            }
            return asyncSuccess("ok");
        });

        FailoverClusterInvoker<FailoverClusterInvokerTest> clusterInvoker = new FailoverClusterInvoker<>(dic);
        Result result = clusterInvoker.invoke(invocation);

        assertEquals("ok", result.get().getValue());
        assertEquals(2, calls.get());
    }

    @Test
    void testAsyncFailuresExhaustRetries() {
        URL oneRetryUrl = URL.valueOf("test://test:11/test?retries=1");
        given(dic.getUrl()).willReturn(oneRetryUrl);
        given(dic.getConsumerUrl()).willReturn(oneRetryUrl);
        AtomicInteger calls = new AtomicInteger();
        List<CompletableFuture<AppResponse>> futures = new ArrayList<>();
        stubAsyncInvokers(mockInvocation -> {
            calls.incrementAndGet();
            CompletableFuture<AppResponse> future = new CompletableFuture<>();
            futures.add(future);
            return asyncResult(future);
        });

        FailoverClusterInvoker<FailoverClusterInvokerTest> clusterInvoker = new FailoverClusterInvoker<>(dic);
        Result result = clusterInvoker.invoke(invocation);
        futures.get(0).completeExceptionally(new RpcException(RpcException.TIMEOUT_EXCEPTION, "timeout"));
        assertEquals(2, calls.get());
        futures.get(1).completeExceptionally(new RpcException(RpcException.TIMEOUT_EXCEPTION, "timeout again"));

        ExecutionException executionException = assertThrows(ExecutionException.class, result::get);
        assertTrue(executionException.getCause() instanceof RpcException);
        RpcException rpcException = (RpcException) executionException.getCause();
        assertEquals(RpcException.TIMEOUT_EXCEPTION, rpcException.getCode());
        assertTrue(rpcException.getMessage().contains("Tried 2 times"));
        assertEquals(2, calls.get());
    }

    @Test
    void testAsyncBizExceptionInResponseIsNotRetried() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        RpcException bizException = new RpcException(RpcException.BIZ_EXCEPTION, "biz error");
        stubAsyncInvokers(mockInvocation -> {
            calls.incrementAndGet();
            AppResponse response = new AppResponse(invocation);
            response.setException(bizException);
            return asyncResult(CompletableFuture.completedFuture(response));
        });

        FailoverClusterInvoker<FailoverClusterInvokerTest> clusterInvoker = new FailoverClusterInvoker<>(dic);
        Result result = clusterInvoker.invoke(invocation);

        assertSame(bizException, result.get().getException());
        assertEquals(1, calls.get());
    }

    @Test
    void testAsyncCancellationIsNotRetried() {
        CompletableFuture<AppResponse> firstFuture = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();
        stubAsyncInvokers(mockInvocation -> {
            calls.incrementAndGet();
            return asyncResult(firstFuture);
        });

        FailoverClusterInvoker<FailoverClusterInvokerTest> clusterInvoker = new FailoverClusterInvoker<>(dic);
        Result result = clusterInvoker.invoke(invocation);
        CompletableFuture<AppResponse> resultFuture = ((AsyncRpcResult) result).getResponseFuture();
        assertTrue(resultFuture.cancel(true));

        assertTrue(resultFuture.isCancelled());
        assertEquals(1, calls.get());
    }

    public interface Demo {}

    public static class MockInvoker<T> extends AbstractInvoker<T> {
        URL url;
        boolean available = true;
        boolean destroyed = false;
        Result result;
        RpcException exception;
        Callable<?> callable;

        public MockInvoker(Class<T> type, URL url) {
            super(type, url);
        }

        public void setResult(Result result) {
            this.result = result;
        }

        public void setException(RpcException exception) {
            this.exception = exception;
        }

        public void setCallable(Callable<?> callable) {
            this.callable = callable;
        }

        @Override
        protected Result doInvoke(Invocation invocation) throws Throwable {
            if (callable != null) {
                try {
                    callable.call();
                } catch (Exception e) {
                    throw new RpcException(e);
                }
            }
            if (exception != null) {
                throw exception;
            } else {
                return result;
            }
        }
    }

    public static class MockDirectory<T> extends StaticDirectory<T> {
        public MockDirectory(URL url, List<Invoker<T>> invokers) {
            super(url, invokers);
        }

        @Override
        protected List<Invoker<T>> doList(
                SingleRouterChain<T> singleRouterChain, BitList<Invoker<T>> invokers, Invocation invocation)
                throws RpcException {
            return super.doList(singleRouterChain, invokers, invocation);
        }
    }
}

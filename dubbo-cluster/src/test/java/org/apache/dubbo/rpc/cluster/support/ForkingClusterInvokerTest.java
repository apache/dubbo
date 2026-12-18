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
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.LoadBalance;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.common.constants.CommonConstants.RESELECT_COUNT;
import static org.apache.dubbo.rpc.cluster.Constants.CLUSTER_AVAILABLE_CHECK_KEY;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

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

    // Fail a spinning selector synchronously, without leaving a blocked invocation behind.
    private LoadBalance firstCandidate() {
        LoadBalance balance = mock(LoadBalance.class);
        AtomicInteger attempts = new AtomicInteger();
        given(balance.<ForkingClusterInvokerTest>select(any(), any(), any())).willAnswer(call -> {
            Assertions.assertTrue(attempts.incrementAndGet() <= 8, "Fork selection made no progress");
            List<Invoker<ForkingClusterInvokerTest>> candidates = call.getArgument(0);
            return candidates.get(0);
        });
        return balance;
    }

    @Test
    void testDispatchToOnlyAvailableProvider() {
        resetInvokerToNoException();
        given(invoker2.isAvailable()).willReturn(false);
        given(invoker3.isAvailable()).willReturn(false);

        ForkingClusterInvoker<ForkingClusterInvokerTest> cluster = new ForkingClusterInvoker<>(dic);
        Assertions.assertSame(result, cluster.doInvoke(invocation, invokers, firstCandidate()));
        Assertions.assertEquals(
                Collections.singletonList(url), RpcContext.getServiceContext().getUrls());
        verify(invoker1).invoke(any());
        verify(invoker2, never()).invoke(any());
        verify(invoker3, never()).invoke(any());
    }

    @Test
    void testOnlyAvailableProviderFails() {
        resetInvokerToException();
        given(invoker2.isAvailable()).willReturn(false);
        given(invoker3.isAvailable()).willReturn(false);
        ForkingClusterInvoker<ForkingClusterInvokerTest> cluster = new ForkingClusterInvoker<>(dic);
        LoadBalance balance = firstCandidate();

        RpcException error =
                Assertions.assertThrows(RpcException.class, () -> cluster.doInvoke(invocation, invokers, balance));
        assertFalse(error.isTimeout());
        verify(invoker1).invoke(any());
    }

    @Test
    void testPeerBecomesAvailableAfterReselectionMissesIt() {
        resetInvokerToNoException();
        given(invoker2.isAvailable()).willReturn(false);
        URL recovered = url.setPort(13);
        given(invoker2.getUrl()).willReturn(url.setPort(12));
        given(invoker3.getUrl()).willReturn(recovered);
        given(invoker3.isAvailable()).willReturn(false, true);

        ForkingClusterInvoker<ForkingClusterInvokerTest> cluster = new ForkingClusterInvoker<>(dic);
        Assertions.assertSame(result, cluster.doInvoke(invocation, invokers, firstCandidate()));
        Assertions.assertEquals(
                Arrays.asList(url, recovered), RpcContext.getServiceContext().getUrls());
        verify(invoker2, never()).invoke(any());
    }

    @Test
    void testDuplicateSelectionRespectsDisabledAvailabilityCheck() {
        FrameworkModel framework = new FrameworkModel();
        try {
            ApplicationModel application = framework.newApplication();
            // An empty sample makes reselection return the first provider without relying on randomness.
            application.modelEnvironment().updateAppConfigMap(Collections.singletonMap(RESELECT_COUNT, "0"));
            URL consumer =
                    url.addParameter(CLUSTER_AVAILABLE_CHECK_KEY, false).setScopeModel(application.getDefaultModule());
            given(dic.getUrl()).willReturn(consumer);
            given(dic.getConsumerUrl()).willReturn(consumer);
            resetInvokerToNoException();
            given(invoker1.invoke(any())).willThrow(new RpcException("First provider failed"));
            given(invoker2.isAvailable()).willReturn(false);
            given(invoker3.isAvailable()).willReturn(false);

            ForkingClusterInvoker<ForkingClusterInvokerTest> cluster = new ForkingClusterInvoker<>(dic);
            Assertions.assertSame(result, cluster.doInvoke(invocation, invokers, firstCandidate()));
            verify(invoker2).invoke(any());
            verify(invoker2, never()).isAvailable();
            verify(invoker3, never()).isAvailable();
        } finally {
            framework.destroy();
        }
    }

    @Test
    void testRepeatedProviderInDirectoryDoesNotBlockDispatch() {
        resetInvokerToNoException();
        List<Invoker<ForkingClusterInvokerTest>> duplicates = Collections.nCopies(3, invoker1);

        ForkingClusterInvoker<ForkingClusterInvokerTest> cluster = new ForkingClusterInvoker<>(dic);
        Assertions.assertSame(result, cluster.doInvoke(invocation, duplicates, firstCandidate()));
        Assertions.assertEquals(
                Collections.singletonList(url), RpcContext.getServiceContext().getUrls());
        verify(invoker1).invoke(any());
    }

    @Test
    void testLoadBalancerKeepsReturningSelectedProvider() {
        resetInvokerToNoException();
        LoadBalance balance = mock(LoadBalance.class);
        given(balance.<ForkingClusterInvokerTest>select(any(), any(), any()))
                .willReturn(invoker1, invoker1, invoker1, invoker1, invoker1)
                .willThrow(new AssertionError("Unexpected retry after a repeated selection"));

        ForkingClusterInvoker<ForkingClusterInvokerTest> cluster = new ForkingClusterInvoker<>(dic);
        Assertions.assertSame(result, cluster.doInvoke(invocation, invokers, balance));
        Assertions.assertEquals(
                Collections.singletonList(url), RpcContext.getServiceContext().getUrls());
        verify(invoker1).invoke(any());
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
}

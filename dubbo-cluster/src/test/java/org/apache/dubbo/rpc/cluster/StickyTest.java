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
package org.apache.dubbo.rpc.cluster;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.support.AbstractClusterInvoker;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.rpc.cluster.Constants.CLUSTER_AVAILABLE_CHECK_KEY;
import static org.apache.dubbo.rpc.cluster.Constants.CLUSTER_STICKY_KEY;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

@SuppressWarnings("unchecked")
class StickyTest {

    private List<Invoker<StickyTest>> invokers = new ArrayList<Invoker<StickyTest>>();

    private Invoker<StickyTest> invoker1 = mock(Invoker.class);
    private Invoker<StickyTest> invoker2 = mock(Invoker.class);
    private RpcInvocation invocation;
    private Directory<StickyTest> dic;
    private Result result = new AppResponse();
    private StickyClusterInvoker<StickyTest> clusterinvoker = null;
    private URL url =
            URL.valueOf("test://test:11/test?" + "&loadbalance=roundrobin" + "&" + CLUSTER_STICKY_KEY + "=true");
    private int runs = 1;

    @BeforeEach
    public void setUp() throws Exception {
        dic = mock(Directory.class);

        invocation = new RpcInvocation();

        given(dic.getUrl()).willReturn(url);
        given(dic.getConsumerUrl()).willReturn(url);
        given(dic.list(invocation)).willReturn(invokers);
        given(dic.getInterface()).willReturn(StickyTest.class);

        invokers.add(invoker1);
        invokers.add(invoker2);

        clusterinvoker = new StickyClusterInvoker<StickyTest>(dic);
    }

    @Test
    void testStickyNoCheck() {
        int count = testSticky("t1", false);
        Assertions.assertTrue(count > 0 && count <= runs);
    }

    @Test
    void testStickyForceCheck() {
        int count = testSticky("t2", true);
        Assertions.assertTrue(count == 0 || count == runs);
    }

    @Test
    void testMethodStickyNoCheck() {
        int count = testSticky("method1", false);
        Assertions.assertTrue(count > 0 && count <= runs);
    }

    @Test
    void testMethodStickyForceCheck() {
        int count = testSticky("method1", true);
        Assertions.assertTrue(count == 0 || count == runs);
    }

    @Test
    void testMethodsSticky() {
        for (int i = 0; i < 100; i++) { // Two different methods should always use the same invoker every time.
            int count1 = testSticky("method1", true);
            int count2 = testSticky("method2", true);
            Assertions.assertEquals(count1, count2);
        }
    }

    @Test
    void testStickyWithAvailableCheckDisabled() {
        // cluster.availablecheck=false must only skip the availability check of the sticky
        // invoker, it must not disable sticky selection itself.
        StickyClusterInvoker<StickyTest> cluster = new StickyClusterInvoker<StickyTest>(
                dic, url.addParameter(CLUSTER_AVAILABLE_CHECK_KEY, Boolean.FALSE.toString()));
        given(invoker1.invoke(invocation)).willReturn(result);
        given(invoker1.isAvailable()).willReturn(true);
        given(invoker1.getUrl()).willReturn(url.setPort(1));
        given(invoker1.getInterface()).willReturn(StickyTest.class);
        given(invoker2.invoke(invocation)).willReturn(result);
        given(invoker2.isAvailable()).willReturn(true);
        given(invoker2.getUrl()).willReturn(url.setPort(2));
        given(invoker2.getInterface()).willReturn(StickyTest.class);
        invocation.setMethodName("stickyAvailableCheckDisabled");

        Invoker<StickyTest> first = null;
        for (int i = 0; i < 10; i++) {
            cluster.invoke(invocation);
            if (first == null) {
                first = cluster.getSelectedInvoker();
            }
            Assertions.assertSame(first, cluster.getSelectedInvoker());
        }
    }

    @Test
    void testStickyKeepsUnavailableInvokerWhenAvailableCheckDisabled() {
        // Pin the semantics: with cluster.availablecheck=false availability is not
        // consulted at all, so a sticky invoker that becomes unavailable is still
        // returned until the directory drops it.
        StickyClusterInvoker<StickyTest> cluster = new StickyClusterInvoker<StickyTest>(
                dic, url.addParameter(CLUSTER_AVAILABLE_CHECK_KEY, Boolean.FALSE.toString()));
        given(invoker1.invoke(invocation)).willReturn(result);
        given(invoker1.isAvailable()).willReturn(true);
        given(invoker1.getUrl()).willReturn(url.setPort(1));
        given(invoker1.getInterface()).willReturn(StickyTest.class);
        given(invoker2.invoke(invocation)).willReturn(result);
        given(invoker2.isAvailable()).willReturn(true);
        given(invoker2.getUrl()).willReturn(url.setPort(2));
        given(invoker2.getInterface()).willReturn(StickyTest.class);
        invocation.setMethodName("stickyUnavailableAvailableCheckDisabled");

        cluster.invoke(invocation);
        Invoker<StickyTest> first = cluster.getSelectedInvoker();
        if (first == invoker1) {
            given(invoker1.isAvailable()).willReturn(false);
        } else {
            given(invoker2.isAvailable()).willReturn(false);
        }
        cluster.invoke(invocation);
        Assertions.assertSame(first, cluster.getSelectedInvoker());
    }

    @Test
    void testStickyReselectsWhenUnavailableAndAvailableCheckEnabled() {
        // clusterinvoker uses the default cluster.availablecheck=true.
        given(invoker1.invoke(invocation)).willReturn(result);
        given(invoker1.isAvailable()).willReturn(true);
        given(invoker1.getUrl()).willReturn(url.setPort(1));
        given(invoker1.getInterface()).willReturn(StickyTest.class);
        given(invoker2.invoke(invocation)).willReturn(result);
        given(invoker2.isAvailable()).willReturn(true);
        given(invoker2.getUrl()).willReturn(url.setPort(2));
        given(invoker2.getInterface()).willReturn(StickyTest.class);
        invocation.setMethodName("stickyReselectUnavailable");

        clusterinvoker.invoke(invocation);
        Invoker<StickyTest> first = clusterinvoker.getSelectedInvoker();
        // Make the sticky invoker unavailable; with the availability check enabled
        // (the default) the next call must reselect the other invoker.
        if (first == invoker1) {
            given(invoker1.isAvailable()).willReturn(false);
        } else {
            given(invoker2.isAvailable()).willReturn(false);
        }
        clusterinvoker.invoke(invocation);
        Assertions.assertNotSame(first, clusterinvoker.getSelectedInvoker());
    }

    public int testSticky(String methodName, boolean check) {
        if (methodName == null) {
            url = url.addParameter(CLUSTER_STICKY_KEY, String.valueOf(check));
        } else {
            url = url.addParameter(methodName + "." + CLUSTER_STICKY_KEY, String.valueOf(check));
        }

        given(invoker1.invoke(invocation)).willReturn(result);
        given(invoker1.isAvailable()).willReturn(true);
        given(invoker1.getUrl()).willReturn(url.setPort(1));
        given(invoker1.getInterface()).willReturn(StickyTest.class);

        given(invoker2.invoke(invocation)).willReturn(result);
        given(invoker2.isAvailable()).willReturn(true);
        given(invoker2.getUrl()).willReturn(url.setPort(2));
        given(invoker2.getInterface()).willReturn(StickyTest.class);

        invocation.setMethodName(methodName);

        int count = 0;
        for (int i = 0; i < runs; i++) {
            Assertions.assertNull(clusterinvoker.invoke(invocation));
            if (invoker1 == clusterinvoker.getSelectedInvoker()) {
                count++;
            }
        }
        return count;
    }

    static class StickyClusterInvoker<T> extends AbstractClusterInvoker<T> {
        private Invoker<T> selectedInvoker;

        public StickyClusterInvoker(Directory<T> directory) {
            super(directory);
        }

        public StickyClusterInvoker(Directory<T> directory, URL url) {
            super(directory, url);
        }

        @Override
        protected Result doInvoke(Invocation invocation, List<Invoker<T>> invokers, LoadBalance loadbalance)
                throws RpcException {
            Invoker<T> invoker = select(loadbalance, invocation, invokers, null);
            selectedInvoker = invoker;
            return null;
        }

        public Invoker<T> getSelectedInvoker() {
            return selectedInvoker;
        }
    }
}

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
package org.apache.dubbo.rpc.cluster.loadbalance;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.cluster.LoadBalance;
import org.apache.dubbo.rpc.cluster.RouterChain;
import org.apache.dubbo.rpc.cluster.router.state.BitList;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

@SuppressWarnings("rawtypes")
class ConsistentHashLoadBalanceTest extends LoadBalanceBaseTest {

    @Test
    void testConsistentHashLoadBalanceInGenericCall() {
        int runs = 10000;
        Map<Invoker, AtomicLong> genericInvokeCounter = getGenericInvokeCounter(runs, ConsistentHashLoadBalance.NAME);
        Map<Invoker, AtomicLong> invokeCounter = getInvokeCounter(runs, ConsistentHashLoadBalance.NAME);

        Invoker genericHit = findHit(genericInvokeCounter);
        Invoker hit = findHit(invokeCounter);

        Assertions.assertEquals(hit, genericHit, "hit should equals to genericHit");
    }

    @Test
    void testArgumentMatchAll() {
        Map<Invoker, AtomicLong> counter = new ConcurrentHashMap<Invoker, AtomicLong>();
        LoadBalance lb = getLoadBalance(ConsistentHashLoadBalance.NAME);
        for (Invoker invoker : invokers) {
            counter.put(invoker, new AtomicLong(0));
        }
        URL url = invokers.get(0).getUrl();

        for (int i = 0; i < 1000; i++) {
            Invocation invocation = mock(Invocation.class);
            String methodName = "method1";
            given(invocation.getMethodName()).willReturn("$invoke");
            String[] paraTypes = new String[] {String.class.getName(), String.class.getName(), String.class.getName()};
            Object[] argsObject = new Object[] {"arg" + i, "arg2", "arg3"};
            Object[] args = new Object[] {methodName, paraTypes, argsObject};
            given(invocation.getArguments()).willReturn(args);

            for (int j = 0; j < 5; j++) {
                Invoker sinvoker = lb.select(invokers, url, invocation);
                counter.get(sinvoker).incrementAndGet();
            }
        }
        for (Invoker invoker : invokers) {
            Assertions.assertTrue(counter.get(invoker).get() > 0);
        }
    }

    private Invoker findHit(Map<Invoker, AtomicLong> invokerCounter) {
        Invoker invoker = null;

        for (Map.Entry<Invoker, AtomicLong> entry : invokerCounter.entrySet()) {
            if (entry.getValue().longValue() > 0) {
                invoker = entry.getKey();
                break;
            }
        }

        Assertions.assertNotNull(invoker, "invoker should be found");

        return null;
    }

    @Test
    void testConsistentHashLoadBalance() {
        int runs = 10000;
        long unHitInvokerCount = 0;
        Map<Invoker, Long> hitInvokers = new HashMap<>();
        Map<Invoker, AtomicLong> counter = getInvokeCounter(runs, ConsistentHashLoadBalance.NAME);
        for (Invoker minvoker : counter.keySet()) {
            Long count = counter.get(minvoker).get();

            if (count == 0) {
                unHitInvokerCount++;
            } else {
                hitInvokers.put(minvoker, count);
            }
        }

        Assertions.assertEquals(
                counter.size() - 1, unHitInvokerCount, "the number of unHitInvoker should be counter.size() - 1");
        Assertions.assertEquals(1, hitInvokers.size(), "the number of hitInvoker should be 1");
        Assertions.assertEquals(
                runs,
                hitInvokers.values().iterator().next().intValue(),
                "the number of hit count should be the number of runs");
    }

    // https://github.com/apache/dubbo/issues/5429
    @Test
    void testNormalWhenRouterEnabled() {
        LoadBalance lb = getLoadBalance(ConsistentHashLoadBalance.NAME);
        URL url = invokers.get(0).getUrl();
        RouterChain<LoadBalanceBaseTest> routerChain = RouterChain.buildChain(LoadBalanceBaseTest.class, url);
        Invoker<LoadBalanceBaseTest> result = lb.select(invokers, url, invocation);

        for (int i = 0; i < 100; i++) {
            routerChain.setInvokers(new BitList<>(invokers), () -> {});
            List<Invoker<LoadBalanceBaseTest>> routeInvokers = routerChain
                    .getSingleChain(url, new BitList<>(invokers), invocation)
                    .route(url, new BitList<>(invokers), invocation);
            Invoker<LoadBalanceBaseTest> finalInvoker = lb.select(routeInvokers, url, invocation);
            Assertions.assertEquals(result, finalInvoker);
        }
    }

    @Test
    void testSelectWithSmallHashNodes() {
        // hash.nodes below 4 used to build an empty hash ring and fail every selection
        // with a NullPointerException.
        for (int hashNodes : new int[] {1, 2, 3}) {
            assertSelectWorks(hashNodes);
        }
    }

    @Test
    void testSelectWithNonPositiveHashNodes() {
        for (int hashNodes : new int[] {0, -1}) {
            assertSelectWorks(hashNodes);
        }
    }

    @Test
    void testVirtualNodeCountMatchesHashNodes() throws Exception {
        // Selection alone does not prove the ring size: with hash.nodes=6 the old code built
        // only 4 virtual nodes per invoker (6 / 4 groups of 4) and selection still worked.
        // Assert the actual number of virtual nodes per invoker, including values that are
        // not a multiple of 4.
        for (int hashNodes : new int[] {1, 2, 3, 5, 6}) {
            List<Invoker<LoadBalanceBaseTest>> ringInvokers = Arrays.asList(
                    mockInvoker("test://127.0.0.1:18081/DemoService?hash.nodes=" + hashNodes),
                    mockInvoker("test://127.0.0.1:18082/DemoService?hash.nodes=" + hashNodes),
                    mockInvoker("test://127.0.0.1:18083/DemoService?hash.nodes=" + hashNodes));
            Map<Invoker<LoadBalanceBaseTest>, Integer> counts = virtualNodeCounts(ringInvokers);

            Assertions.assertEquals(ringInvokers.size(), counts.size(), "hash.nodes=" + hashNodes);
            for (Invoker<LoadBalanceBaseTest> invoker : ringInvokers) {
                Assertions.assertEquals(
                        hashNodes,
                        counts.get(invoker).intValue(),
                        "virtual nodes per invoker for hash.nodes=" + hashNodes);
            }
        }
    }

    @Test
    void testHugeHashNodesIsCapped() throws Exception {
        // A huge hash.nodes value must not make ring generation effectively unbounded; it is
        // clamped to MAX_HASH_NODES virtual nodes per invoker.
        List<Invoker<LoadBalanceBaseTest>> ringInvokers = Arrays.asList(
                mockInvoker("test://127.0.0.1:18081/DemoService?hash.nodes=" + Integer.MAX_VALUE),
                mockInvoker("test://127.0.0.1:18082/DemoService?hash.nodes=" + Integer.MAX_VALUE));
        ConsistentHashLoadBalance lb = new ConsistentHashLoadBalance();

        Invoker<LoadBalanceBaseTest> selected = Assertions.assertTimeoutPreemptively(
                Duration.ofSeconds(10),
                () -> lb.select(ringInvokers, ringInvokers.get(0).getUrl(), invocation));

        Assertions.assertTrue(ringInvokers.contains(selected));
        Object selector = selectorOf(lb);
        Assertions.assertEquals(
                ConsistentHashLoadBalance.MAX_HASH_NODES,
                readField(selector, "replicaNumber"),
                "replicaNumber should be clamped to the maximum");
        Map<Invoker<LoadBalanceBaseTest>, Integer> counts = countVirtualNodes(selector);
        for (Invoker<LoadBalanceBaseTest> invoker : ringInvokers) {
            Assertions.assertEquals(
                    ConsistentHashLoadBalance.MAX_HASH_NODES,
                    counts.get(invoker).intValue(),
                    "virtual nodes should be capped at the maximum");
        }
    }

    private Map<Invoker<LoadBalanceBaseTest>, Integer> virtualNodeCounts(
            List<Invoker<LoadBalanceBaseTest>> ringInvokers) throws Exception {
        ConsistentHashLoadBalance lb = new ConsistentHashLoadBalance();
        Assertions.assertNotNull(lb.select(ringInvokers, ringInvokers.get(0).getUrl(), invocation));
        return countVirtualNodes(selectorOf(lb));
    }

    private Object selectorOf(ConsistentHashLoadBalance lb) throws Exception {
        Map<?, ?> selectors = (Map<?, ?>) readField(lb, "selectors");
        Assertions.assertEquals(1, selectors.size());
        return selectors.values().iterator().next();
    }

    @SuppressWarnings("unchecked")
    private Map<Invoker<LoadBalanceBaseTest>, Integer> countVirtualNodes(Object selector) throws Exception {
        Map<Long, Invoker<LoadBalanceBaseTest>> virtualInvokers =
                (Map<Long, Invoker<LoadBalanceBaseTest>>) readField(selector, "virtualInvokers");
        Map<Invoker<LoadBalanceBaseTest>, Integer> counts = new HashMap<>();
        for (Invoker<LoadBalanceBaseTest> invoker : virtualInvokers.values()) {
            Integer count = counts.get(invoker);
            counts.put(invoker, count == null ? 1 : count + 1);
        }
        return counts;
    }

    private Object readField(Object target, String fieldName) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.get(target);
    }

    private void assertSelectWorks(int hashNodes) {
        List<Invoker<LoadBalanceBaseTest>> smallRingInvokers = Arrays.asList(
                mockInvoker("test://127.0.0.1:18081/DemoService?hash.nodes=" + hashNodes),
                mockInvoker("test://127.0.0.1:18082/DemoService?hash.nodes=" + hashNodes),
                mockInvoker("test://127.0.0.1:18083/DemoService?hash.nodes=" + hashNodes));
        LoadBalance lb = new ConsistentHashLoadBalance();
        URL url = smallRingInvokers.get(0).getUrl();

        Invoker<LoadBalanceBaseTest> selected = lb.select(smallRingInvokers, url, invocation);

        Assertions.assertNotNull(selected, "selection should work with hash.nodes=" + hashNodes);
        Assertions.assertTrue(smallRingInvokers.contains(selected));
        // The same argument must keep selecting the same invoker.
        Assertions.assertEquals(selected, lb.select(smallRingInvokers, url, invocation));
    }

    private Invoker<LoadBalanceBaseTest> mockInvoker(String url) {
        Invoker<LoadBalanceBaseTest> invoker = mock(Invoker.class);
        given(invoker.isAvailable()).willReturn(true);
        given(invoker.getInterface()).willReturn(LoadBalanceBaseTest.class);
        given(invoker.getUrl()).willReturn(URL.valueOf(url));
        return invoker;
    }
}

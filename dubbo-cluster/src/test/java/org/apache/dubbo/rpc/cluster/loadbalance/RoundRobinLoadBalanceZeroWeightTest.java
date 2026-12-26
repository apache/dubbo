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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/**
 * Regression tests for the all-zero-weights case, kept separate from the
 * disabled {@link RoundRobinLoadBalanceTest} so they actually run.
 */
class RoundRobinLoadBalanceZeroWeightTest {

    private Invoker<Object> invoker(String service, int port, int weight) {
        @SuppressWarnings("unchecked")
        Invoker<Object> invoker = mock(Invoker.class);
        given(invoker.getUrl())
                .willReturn(URL.valueOf("test://127.0.0.1:" + port + "/" + service + "?weight=" + weight));
        given(invoker.isAvailable()).willReturn(true);
        return invoker;
    }

    private Invocation invocation() {
        Invocation invocation = mock(Invocation.class);
        given(invocation.getMethodName()).willReturn("method1");
        return invocation;
    }

    private List<Invoker<Object>> selectTimes(
            RoundRobinLoadBalance loadBalance, List<Invoker<Object>> invokers, int times) {
        List<Invoker<Object>> selected = new ArrayList<>();
        Invocation invocation = invocation();
        for (int i = 0; i < times; i++) {
            selected.add(loadBalance.select(invokers, invokers.get(0).getUrl(), invocation));
        }
        return selected;
    }

    @Test
    void testRotatesEvenlyWhenAllWeightsAreZero() {
        Invoker<Object> invoker1 = invoker("ZeroWeightService", 1, 0);
        Invoker<Object> invoker2 = invoker("ZeroWeightService", 2, 0);
        Invoker<Object> invoker3 = invoker("ZeroWeightService", 3, 0);
        List<Invoker<Object>> invokers = Arrays.asList(invoker1, invoker2, invoker3);

        List<Invoker<Object>> selected = selectTimes(new RoundRobinLoadBalance(), invokers, 9);

        Assertions.assertEquals(
                Arrays.asList(invoker1, invoker2, invoker3, invoker1, invoker2, invoker3, invoker1, invoker2, invoker3),
                selected);
    }

    @Test
    void testRotatesEvenlyAfterAllWeightsAreDrainedToZero() {
        Invoker<Object> invoker1 = invoker("DrainedService", 1, 100);
        Invoker<Object> invoker2 = invoker("DrainedService", 2, 100);
        List<Invoker<Object>> invokers = Arrays.asList(invoker1, invoker2);
        RoundRobinLoadBalance loadBalance = new RoundRobinLoadBalance();
        selectTimes(loadBalance, invokers, 2);

        given(invoker1.getUrl()).willReturn(URL.valueOf("test://127.0.0.1:1/DrainedService?weight=0"));
        given(invoker2.getUrl()).willReturn(URL.valueOf("test://127.0.0.1:2/DrainedService?weight=0"));

        List<Invoker<Object>> selected = selectTimes(loadBalance, invokers, 6);

        Assertions.assertEquals(3, selected.stream().filter(invoker1::equals).count());
        Assertions.assertEquals(3, selected.stream().filter(invoker2::equals).count());
    }

    @Test
    void testZeroWeightInvokerIsSkippedWhenOthersHaveWeight() {
        Invoker<Object> invoker1 = invoker("MixedWeightService", 1, 5);
        Invoker<Object> invoker2 = invoker("MixedWeightService", 2, 0);
        Invoker<Object> invoker3 = invoker("MixedWeightService", 3, 5);
        List<Invoker<Object>> invokers = Arrays.asList(invoker1, invoker2, invoker3);

        List<Invoker<Object>> selected = selectTimes(new RoundRobinLoadBalance(), invokers, 20);

        Assertions.assertFalse(selected.contains(invoker2));
        Assertions.assertEquals(10, selected.stream().filter(invoker1::equals).count());
        Assertions.assertEquals(10, selected.stream().filter(invoker3::equals).count());
    }
}

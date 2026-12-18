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
package org.apache.dubbo.rpc.cluster.support.registry.dynamic;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.cluster.ClusterInvoker;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.LoadBalance;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.common.constants.CommonConstants.INTERFACE_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.PREFERRED_KEY;
import static org.apache.dubbo.common.constants.RegistryConstants.REGISTRY_CLUSTER_KEY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

@SuppressWarnings({"unchecked", "rawtypes"})
class PreferredTrafficClusterInvokerTest {

    private Directory directory = mock(Directory.class);
    private Invocation invocation = mock(Invocation.class);

    private URL primaryRegUrl = URL.valueOf("registry://primary")
            .addParameter(PREFERRED_KEY, true)
            .addParameter(REGISTRY_CLUSTER_KEY, "primary");
    private URL backupRegUrl = URL.valueOf("registry://backup").addParameter(REGISTRY_CLUSTER_KEY, "backup");
    private URL consumerUrl = URL.valueOf("test://test").addParameter(INTERFACE_KEY, "com.foo.BarService");

    private ClusterInvoker primary = mock(ClusterInvoker.class);
    private ClusterInvoker backup = mock(ClusterInvoker.class);

    @BeforeEach
    void setUp() {
        given(primary.getRegistryUrl()).willReturn(primaryRegUrl);
        given(primary.invoke(invocation)).willReturn(new AppResponse("primary"));
        given(backup.getRegistryUrl()).willReturn(backupRegUrl);
        given(backup.invoke(invocation)).willReturn(new AppResponse("backup"));

        given(directory.getConsumerUrl()).willReturn(consumerUrl);
        given(directory.getInterface()).willReturn(Object.class);
        given(directory.getUrl()).willReturn(consumerUrl);
    }

    private PreferredTrafficClusterInvoker newInvoker(RoomWeightConfig config) {
        // test-only stub: init needs no dynamic config, getRoomWeights returns a fixed config.
        RoomWeightProvider provider = new RoomWeightProvider() {
            @Override
            public void init(String configKey, org.apache.dubbo.rpc.model.ScopeModel scopeModel) {
                // no-op
            }

            @Override
            public RoomWeightConfig getRoomWeights(String configKey) {
                return config;
            }
        };
        return new PreferredTrafficClusterInvoker(directory, provider);
    }

    private List<Invoker> both() {
        return java.util.Arrays.asList(primary, backup);
    }

    /** Count how many of N calls land on the backup room. */
    private int backupHits(RoomWeightConfig config, String method, int n) {
        given(invocation.getMethodName()).willReturn(method);
        PreferredTrafficClusterInvoker invoker = newInvoker(config);
        int hits = 0;
        for (int i = 0; i < n; i++) {
            AppResponse r = (AppResponse) invoker.doInvoke(invocation, both(), (LoadBalance) null);
            if ("backup".equals(r.getValue())) {
                hits++;
            }
        }
        return hits;
    }

    @Test
    void noConfigMeansAllPreferred() {
        // EMPTY config → preferred weight 100, backup 0
        int hits = backupHits(RoomWeightConfig.EMPTY, "anyMethod", 5000);
        assertEquals(0, hits);
    }

    @Test
    void interfaceLevelSplitsByRatio() {
        // backup:30 → ~30% backup, ~70% primary
        RoomWeightConfig cfg = new RoomWeightConfig(Collections.singletonMap("backup", 30), Collections.emptyMap());
        double ratio = backupHits(cfg, "anyMethod", 20000) / 20000.0;
        assertTrue(ratio > 0.27 && ratio < 0.33, "backup ratio out of tolerance: " + ratio);
    }

    @Test
    void methodLevelOverridesInterfaceLevel() {
        // interface backup:30, method findOrder.backup:50 → findOrder ~50%
        Map<String, Integer> iface = new HashMap<>();
        iface.put("backup", 30);
        Map<String, Map<String, Integer>> methods = new HashMap<>();
        methods.put("findOrder", Collections.singletonMap("backup", 50));
        RoomWeightConfig cfg = new RoomWeightConfig(iface, methods);

        double findOrderRatio = backupHits(cfg, "findOrder", 20000) / 20000.0;
        assertTrue(
                findOrderRatio > 0.47 && findOrderRatio < 0.53, "findOrder ratio out of tolerance: " + findOrderRatio);

        // unlisted method still uses interface default ~30%
        double otherRatio = backupHits(cfg, "otherMethod", 20000) / 20000.0;
        assertTrue(otherRatio > 0.27 && otherRatio < 0.33, "otherMethod ratio out of tolerance: " + otherRatio);
    }

    @Test
    void methodCanDrainToZeroBackup() {
        // createOrder.backup:0 → 0% backup (100% preferred) for that method
        Map<String, Map<String, Integer>> methods = new HashMap<>();
        methods.put("createOrder", Collections.singletonMap("backup", 0));
        RoomWeightConfig cfg = new RoomWeightConfig(Collections.singletonMap("backup", 30), methods);
        int hits = backupHits(cfg, "createOrder", 5000);
        assertEquals(0, hits);
    }

    @Test
    void sumAtOrOver100ClampsPreferredToZero() {
        // backup:100 → preferred 0, all backup
        RoomWeightConfig cfg = new RoomWeightConfig(Collections.singletonMap("backup", 100), Collections.emptyMap());
        int hits = backupHits(cfg, "anyMethod", 5000);
        assertEquals(5000, hits);
    }

    @Test
    void sumOver100SplitsProportionallyBetweenBackups() {
        // backupA:60,backupB:50 (sum 110) → preferred 0; backupA:backupB = 60:50
        Map<String, Integer> iface = new HashMap<>();
        iface.put("backupA", 60);
        iface.put("backupB", 50);
        RoomWeightConfig cfg = new RoomWeightConfig(iface, Collections.emptyMap());

        ClusterInvoker backupA = mock(ClusterInvoker.class);
        ClusterInvoker backupB = mock(ClusterInvoker.class);
        given(backupA.getRegistryUrl())
                .willReturn(URL.valueOf("registry://a").addParameter(REGISTRY_CLUSTER_KEY, "backupA"));
        given(backupA.invoke(invocation)).willReturn(new AppResponse("backupA"));
        given(backupB.getRegistryUrl())
                .willReturn(URL.valueOf("registry://b").addParameter(REGISTRY_CLUSTER_KEY, "backupB"));
        given(backupB.invoke(invocation)).willReturn(new AppResponse("backupB"));
        given(invocation.getMethodName()).willReturn("anyMethod");
        List<Invoker> invokers = java.util.Arrays.asList(primary, backupA, backupB);
        PreferredTrafficClusterInvoker invoker = newInvoker(cfg);

        int a = 0, b = 0;
        int n = 20000;
        for (int i = 0; i < n; i++) {
            AppResponse r = (AppResponse) invoker.doInvoke(invocation, invokers, (LoadBalance) null);
            if ("backupA".equals(r.getValue())) {
                a++;
            } else if ("backupB".equals(r.getValue())) {
                b++;
            }
        }
        // Threshold model: sc in [1,100], pick the smallest w that satisfies sc<=w.
        // backupB(50) gets sc in [1,50] = 50%, backupA(60) gets sc in [51,60] = 10%, preferred gets sc in [61,100] =
        // 40%.
        int preferred = n - a - b;
        double pa = a / (double) n, pb = b / (double) n, pp = preferred / (double) n;
        assertTrue(pa > 0.07 && pa < 0.13, "backupA ratio: " + pa);
        assertTrue(pb > 0.47 && pb < 0.53, "backupB ratio: " + pb);
        assertTrue(pp > 0.37 && pp < 0.43, "preferred ratio: " + pp);
    }

    /**
     * Core property of the threshold model: "pick the smallest w that satisfies sc<=w" is
     * independent of the order in which backup rooms are iterated.
     * backupA=60, backupB=50; regardless of whether A or B comes first, backupB (the smaller
     * threshold) should always get sc in [1,50] = 50%.
     */
    @Test
    void smallestThresholdWinsRegardlessOfIterationOrder() {
        Map<String, Integer> iface = new HashMap<>();
        iface.put("backupA", 60);
        iface.put("backupB", 50);
        RoomWeightConfig cfg = new RoomWeightConfig(iface, Collections.emptyMap());

        ClusterInvoker backupA = mock(ClusterInvoker.class);
        ClusterInvoker backupB = mock(ClusterInvoker.class);
        given(backupA.getRegistryUrl())
                .willReturn(URL.valueOf("registry://a").addParameter(REGISTRY_CLUSTER_KEY, "backupA"));
        given(backupA.invoke(invocation)).willReturn(new AppResponse("backupA"));
        given(backupB.getRegistryUrl())
                .willReturn(URL.valueOf("registry://b").addParameter(REGISTRY_CLUSTER_KEY, "backupB"));
        given(backupB.invoke(invocation)).willReturn(new AppResponse("backupB"));
        given(invocation.getMethodName()).willReturn("anyMethod");
        PreferredTrafficClusterInvoker invoker = newInvoker(cfg);

        int n = 20000;
        // order [primary, backupA, backupB]
        int bOrder1 = countHits(invoker, java.util.Arrays.asList(primary, backupA, backupB), "backupB", n);
        // order [primary, backupB, backupA] -- reverse the backup order
        int bOrder2 = countHits(invoker, java.util.Arrays.asList(primary, backupB, backupA), "backupB", n);

        // in both orders backupB should be ~50% (sc in [1,50]) and nearly equal
        double r1 = bOrder1 / (double) n, r2 = bOrder2 / (double) n;
        assertTrue(r1 > 0.47 && r1 < 0.53, "backupB ratio (A-first): " + r1);
        assertTrue(r2 > 0.47 && r2 < 0.53, "backupB ratio (B-first): " + r2);
    }

    private int countHits(PreferredTrafficClusterInvoker invoker, List<Invoker> invokers, String expectValue, int n) {
        int hits = 0;
        for (int i = 0; i < n; i++) {
            AppResponse r = (AppResponse) invoker.doInvoke(invocation, invokers, (LoadBalance) null);
            if (expectValue.equals(r.getValue())) {
                hits++;
            }
        }
        return hits;
    }

    @Test
    void noPreferredAndNoSelectableBackupThrows() {
        // No preferred, and the backup room has no weight (absent -> 0, sc never hits) -> must throw.
        // Note: if the backup room had a weight, the current implementation would return the backup
        //       when sc hits and only throw when sc misses (non-deterministic); this test only covers
        //       the deterministic failure path of "no selectable room".
        PreferredTrafficClusterInvoker invoker = newInvoker(RoomWeightConfig.EMPTY);
        given(invocation.getMethodName()).willReturn("anyMethod");
        List<Invoker> noPreferred = java.util.Arrays.asList(backup); // only backup, no preferred
        assertThrows(RpcException.class, () -> invoker.doInvoke(invocation, noPreferred, (LoadBalance) null));
    }

    @Test
    void emptyInvokersThrows() {
        given(invocation.getMethodName()).willReturn("anyMethod");
        PreferredTrafficClusterInvoker invoker = newInvoker(RoomWeightConfig.EMPTY);
        assertThrows(
                RpcException.class, () -> invoker.doInvoke(invocation, Collections.emptyList(), (LoadBalance) null));
    }
}

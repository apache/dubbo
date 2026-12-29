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
package org.apache.dubbo.xds.traffic;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.registry.DiscoveryTarget;
import org.apache.dubbo.xds.registry.XdsEndpoint;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.google.protobuf.Message;
import com.google.protobuf.UInt32Value;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.Address;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.HealthStatus;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.Locality;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.SocketAddress;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.Endpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LocalityLbEndpoints;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.load_balancing_policies.least_request.v3.LeastRequest;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.load_balancing_policies.ring_hash.v3.RingHash;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.load_balancing_policies.round_robin.v3.RoundRobin;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class XdsLoadBalanceTest {
    private static final Cluster CLUSTER =
            Cluster.newBuilder().setName("cluster").build();

    @Test
    void deletedClusterRejectsEmptyAndStaleCandidatesAndReleasesPickerState() throws Exception {
        Snapshot snapshot = snapshot();
        Invocation invocation = invocation(snapshot);
        Invoker<Object> previous = invoker(snapshot, "zone", 1, 0, 17070, 1);
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            assertSame(previous, lb.select(Collections.singletonList(previous), previous.getUrl(), invocation));
            assertFalse(cache(lb, "cursors").isEmpty());
            when(snapshot.getClusters()).thenReturn(Collections.emptyMap());
            for (List<Invoker<Object>> candidates :
                    Arrays.asList(Collections.<Invoker<Object>>emptyList(), Collections.singletonList(previous))) {
                assertEquals(
                        TriRpcStatus.Code.UNAVAILABLE,
                        TriRpcStatus.getStatus(assertThrows(
                                        RuntimeException.class,
                                        () -> lb.selectReady(candidates, previous.getUrl(), invocation)))
                                .code);
                assertTrue(cache(lb, "cursors").isEmpty());
            }
        }
    }

    @Test
    void roundRobinIgnoresOneToNineWeightsAndDeduplicatesLogicalEndpointsAndRemovalStopsSelection() {
        Snapshot snapshot = snapshot();
        Invocation invocation = invocation(snapshot);
        Invoker<Object> first = invoker(snapshot, "zone", 1, 0, 17070, 1);
        Invoker<Object> second = invoker(snapshot, "zone", 1, 0, 17071, 9);
        Invoker<Object> duplicate = invoker(snapshot, "zone", 1, 0, 17070, 1000);
        XdsLoadBalance lb = new XdsLoadBalance();
        int selectedFirst = 0;
        for (int i = 0; i < 100; i++) {
            if (lb.select(Arrays.asList(first, second, duplicate), first.getUrl(), invocation) == first) {
                selectedFirst++;
            }
        }
        assertEquals(50, selectedFirst);
        Invoker<Object> rebuilt = invoker(snapshot, "zone", 1, 0, 17070, 0);
        for (int i = 0; i < 100; i++) {
            assertNotSame(first, lb.select(Arrays.asList(rebuilt, second), second.getUrl(), invocation));
        }
        for (int i = 0; i < 30; i++) {
            assertSame(second, lb.select(Collections.singletonList(second), second.getUrl(), invocation));
        }
    }

    @Test
    void localityWeightsAreIndependentOfTheirEndpointCountsAndUnavailablePriorityCanFailOver() {
        Snapshot snapshot = snapshot();
        Invocation invocation = invocation(snapshot);
        Invoker<Object> first = invoker(snapshot, "small", 1, 0, 17070, 1);
        Invoker<Object> second = invoker(snapshot, "large", 1, 0, 17071, 1);
        Invoker<Object> third = invoker(snapshot, "large", 1, 0, 17072, 1);
        List<Invoker<Object>> candidates = Arrays.asList(first, second, third);
        XdsLoadBalance lb = new XdsLoadBalance();
        int small = 0;
        for (int i = 0; i < 1000; i++) {
            if (lb.select(candidates, first.getUrl(), invocation) == first) {
                small++;
            }
        }
        assertTrue(small >= 400 && small <= 600, "Observed small locality requests: " + small);
        when(first.isAvailable()).thenReturn(false);
        when(second.isAvailable()).thenReturn(false);
        when(third.isAvailable()).thenReturn(false);
        Invoker<Object> fallback = invoker(snapshot, "fallback", 1, 1, 17073, 1);
        assertSame(fallback, lb.select(Arrays.asList(first, second, third, fallback), first.getUrl(), invocation));
    }

    @Test
    void roundRobinIgnoresZeroEndpointWeightButZeroLocalityIsDisabledBeforePrioritySelection() {
        Snapshot snapshot = snapshot();
        Invocation invocation = invocation(snapshot);
        Invoker<Object> zeroLocality = invoker(snapshot, "disabled", 0, 0, 17070, 1);
        Invoker<Object> zeroEndpoint = invoker(snapshot, "empty", 1, 0, 17071, 0);
        Invoker<Object> fallback = invoker(snapshot, "fallback", 1, 1, 17072, 1);
        XdsLoadBalance lb = new XdsLoadBalance();
        List<Invoker<Object>> candidates = Arrays.asList(zeroLocality, zeroEndpoint, fallback);
        for (int n = 0; n < 20; n++) assertSame(zeroEndpoint, lb.select(candidates, fallback.getUrl(), invocation));
        when(zeroEndpoint.isAvailable()).thenReturn(false);
        for (int n = 0; n < 20; n++) assertSame(fallback, lb.select(candidates, fallback.getUrl(), invocation));
        Invoker<Object> recovered = invoker(snapshot, "recovered", 1, 0, 17073, 1);
        candidates = Arrays.asList(zeroLocality, zeroEndpoint, recovered, fallback);
        for (int n = 0; n < 20; n++) assertSame(recovered, lb.select(candidates, recovered.getUrl(), invocation));
        assertThrows(
                RuntimeException.class,
                () -> lb.select(Collections.singletonList(zeroLocality), fallback.getUrl(), invocation));
    }

    @Test
    void leastRequestIgnoresZeroEndpointWeightsButStillHonorsLocalityWeights() {
        Snapshot snapshot = snapshot(leastRequest(2));
        Invoker<Object> zeroEndpoint = invoker(snapshot, "primary", 1, 0, 17070, 0);
        Invoker<Object> zeroLocality = invoker(snapshot, "disabled", 0, 0, 17071, 1);
        Invoker<Object> fallback = invoker(snapshot, "fallback", 1, 1, 17072, 1);
        XdsLoadBalance lb = new XdsLoadBalance();
        for (int n = 0; n < 20; n++)
            assertSame(
                    zeroEndpoint,
                    lb.select(
                            Arrays.asList(zeroLocality, zeroEndpoint, fallback),
                            zeroEndpoint.getUrl(),
                            invocation(snapshot)));
    }

    @Test
    void leastRequestUsesActiveRequestsInsteadOfEndpointWeightOrDuplicateAddresses() {
        Snapshot snapshot = snapshot(leastRequest(2));
        Invocation invocation = invocation(snapshot);
        Invoker<Object> first = invoker(snapshot, "zone", 1, 0, 17070, 1000);
        Invoker<Object> second = invoker(snapshot, "zone", 1, 0, 17071, 1);
        Invoker<Object> duplicate = invoker(snapshot, "zone", 1, 0, 17070, 1000);
        List<Invoker<Object>> candidates = Arrays.asList(first, second, duplicate);
        XdsLoadBalance lb = new XdsLoadBalance();
        try (XdsLoadBalance.Permit permit = lb.acquire(first)) {
            int busy = 0;
            for (int i = 0; i < 2000; i++) {
                if (lb.select(candidates, first.getUrl(), invocation) != second) busy++;
            }
            assertTrue(busy > 370 && busy < 630, "Busy endpoint must receive only duplicate samples: " + busy);
            assertEquals(1, lb.active(endpoint(first)));
        }
        int idleFirst = 0;
        for (int i = 0; i < 2000; i++) {
            if (lb.select(candidates, first.getUrl(), invocation) != second) idleFirst++;
        }
        assertTrue(idleFirst > 800 && idleFirst < 1200, "Equal idle endpoints: " + idleFirst);
        assertEquals(0, lb.active(endpoint(first)));
    }

    @Test
    void outstandingCallsSurvivePolicyChangesAndCountersAreLocalToEachLb() {
        Snapshot rr = snapshot();
        Snapshot least = snapshot(XdsLbPolicyTest.typed(
                leastRequest(10),
                LeastRequest.newBuilder().setChoiceCount(UInt32Value.of(10)).build()));
        Invoker<Object> original = invoker(rr, "zone", 1, 0, 17070, 1);
        Invoker<Object> rebuilt = invoker(least, "zone", 1, 0, 17070, 30);
        Invoker<Object> other = invoker(least, "zone", 1, 0, 17071, 1);
        XdsLoadBalance lb = new XdsLoadBalance();
        XdsLoadBalance independent = new XdsLoadBalance();
        XdsLoadBalance.Permit first = lb.acquire(original);
        assertEquals(1, lb.active(endpoint(rebuilt)));
        assertEquals(0, independent.active(endpoint(rebuilt)));
        int busy = 0;
        for (int i = 0; i < 500; i++)
            if (lb.select(Arrays.asList(rebuilt, other), other.getUrl(), invocation(least)) == rebuilt) busy++;
        assertTrue(busy < 10, "RR in-flight request must still influence typed least-request: " + busy);
        for (int i = 0; i < 20; i++) {
            assertSame(other, lb.select(Collections.singletonList(other), other.getUrl(), invocation(least)));
        }
        assertEquals(1, lb.active(endpoint(original)), "Removal cannot erase an outstanding permit");
        first.close();
        first.close();
        assertEquals(0, lb.active(endpoint(original)));
        XdsLoadBalance.Permit second = lb.acquire(rebuilt);
        lb.close();
        assertEquals(1, lb.active(endpoint(rebuilt)), "Close does not fake transport completion");
        assertThrows(RuntimeException.class, () -> lb.acquire(rebuilt));
        second.close();
        assertEquals(0, lb.active(endpoint(rebuilt)));
    }

    @Test
    void racingAcquisitionAndReleaseNeverLoseAnOutstandingCounter() throws Exception {
        Snapshot snapshot = snapshot();
        Invoker<Object> invoker = invoker(snapshot, "zone", 1, 0, 17070, 1);
        XdsLoadBalance lb = new XdsLoadBalance();
        ExecutorService workers = Executors.newFixedThreadPool(8);
        try (XdsLoadBalance.Permit held = lb.acquire(invoker)) {
            List<Future<?>> completed = new ArrayList<>();
            for (int i = 0; i < 8; i++)
                completed.add(workers.submit(() -> {
                    for (int n = 0; n < 300; n++) {
                        try (XdsLoadBalance.Permit permit = lb.acquire(invoker)) {
                            assertTrue(lb.active(endpoint(invoker)) >= 2);
                        }
                    }
                }));
            for (Future<?> future : completed) future.get(3, TimeUnit.SECONDS);
            assertEquals(1, lb.active(endpoint(invoker)));
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS));
        }
        assertEquals(0, lb.active(endpoint(invoker)));
    }

    @Test
    void leastRequestValidatesUnsignedChoiceCountAndCapsSamplingWork() {
        assertEquals(
                2,
                XdsLoadBalance.choiceCount(CLUSTER.toBuilder()
                        .setLbPolicy(Cluster.LbPolicy.LEAST_REQUEST)
                        .build()));
        assertEquals(10, XdsLoadBalance.choiceCount(leastRequest(-1)));
        assertEquals(10, XdsLoadBalance.choiceCount(leastRequest(11)));
        for (int invalid : new int[] {0, 1})
            assertThrows(IllegalArgumentException.class, () -> XdsLoadBalance.validate(leastRequest(invalid)));
        assertThrows(
                IllegalArgumentException.class,
                () -> XdsLoadBalance.validate(
                        CLUSTER.toBuilder().setLbPolicy(Cluster.LbPolicy.MAGLEV).build()));
    }

    @Test
    void directTypedRoundRobinAndLeastRequestChooseAcrossEndpointsWhileWrappersAndLegacyWeightLocalities() {
        for (Message leaf : new Message[] {RoundRobin.getDefaultInstance(), LeastRequest.getDefaultInstance()}) {
            Cluster legacy = leaf instanceof RoundRobin ? CLUSTER : leastRequest(2);
            Cluster direct = XdsLbPolicyTest.typed(legacy, leaf);
            Cluster wrapped = XdsLbPolicyTest.typed(legacy, XdsLbPolicyTest.wrap(leaf));
            for (Cluster cluster : new Cluster[] {direct, wrapped, legacy}) {
                Snapshot snapshot = snapshot(cluster);
                Invocation invocation = invocation(snapshot);
                Invoker<Object> small = invoker(snapshot, "small", 9, 0, 17070, 0);
                List<Invoker<Object>> all = Arrays.asList(
                        small,
                        invoker(snapshot, "large", 1, 0, 17071, 1),
                        invoker(snapshot, "large", 1, 0, 17072, 9),
                        invoker(snapshot, "large", 1, 0, 17073, 1000),
                        invoker(snapshot, "disabled", 0, 0, 17074, 1),
                        invoker(snapshot, "fallback", 1, 1, 17075, 1));
                try (XdsLoadBalance lb = new XdsLoadBalance()) {
                    int selectedSmall = 0;
                    for (int i = 0; i < 2000; i++) {
                        Invoker<Object> pick = lb.select(all, small.getUrl(), invocation);
                        assertTrue(all.indexOf(pick) < 4);
                        if (pick == small) selectedSmall++;
                    }
                    if (cluster == direct)
                        assertTrue(selectedSmall > 350 && selectedSmall < 650, "Direct policy: " + selectedSmall);
                    else assertTrue(selectedSmall > 1650 && selectedSmall < 1950, "Locality wrapper: " + selectedSmall);
                }
            }
        }
    }

    @Test
    void nestedLocalityWrappersExecuteTheirChildRatherThanFlatteningTheTree() {
        Cluster cluster = XdsLbPolicyTest.typed(
                CLUSTER, XdsLbPolicyTest.wrap(XdsLbPolicyTest.wrap(RoundRobin.getDefaultInstance())));
        Snapshot snapshot = snapshot(cluster);
        Invoker<Object> one = invoker(snapshot, "zone", 1, 0, 17070, 0);
        Invoker<Object> two = invoker(snapshot, "zone", 1, 0, 17071, 9);
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            for (int i = 0; i < 50; i++) {
                assertSame(one, lb.select(Arrays.asList(one, two), one.getUrl(), invocation(snapshot)));
                assertSame(two, lb.select(Arrays.asList(one, two), one.getUrl(), invocation(snapshot)));
            }
        }
    }

    @Test
    void zeroEndpointWeightNeverOverridesHealthForRoundRobinOrLeastRequest() {
        for (Cluster cluster :
                new Cluster[] {CLUSTER, leastRequest(2), XdsLbPolicyTest.typed(CLUSTER, RoundRobin.getDefaultInstance())
                }) {
            Snapshot snapshot = snapshot(cluster);
            Invoker<Object> unhealthy = invoker(snapshot, "primary", 1, 0, 17070, 0);
            XdsEndpoint original = endpoint(unhealthy);
            URL unhealthyUrl = unhealthy
                    .getUrl()
                    .putAttribute(
                            XdsEndpoint.ATTRIBUTE,
                            new XdsEndpoint(
                                    snapshot,
                                    cluster,
                                    original.getLocality(),
                                    original.getEndpoint().toBuilder()
                                            .setHealthStatus(HealthStatus.UNHEALTHY)
                                            .build()));
            when(unhealthy.getUrl()).thenReturn(unhealthyUrl);
            Invoker<Object> fallback = invoker(snapshot, "fallback", 1, 1, 17071, 0);
            try (XdsLoadBalance lb = new XdsLoadBalance()) {
                assertSame(
                        fallback,
                        lb.select(Arrays.asList(unhealthy, fallback), fallback.getUrl(), invocation(snapshot)));
            }
        }
    }

    @Test
    void directEndpointPickersDeduplicateSocketsAcrossLocalitiesWithoutMergingPermitCounters() {
        for (Message leaf : new Message[] {RoundRobin.getDefaultInstance(), LeastRequest.getDefaultInstance()}) {
            Snapshot snapshot = snapshot(XdsLbPolicyTest.typed(CLUSTER, leaf));
            Invoker<Object> first = invoker(snapshot, "a", 1, 0, 17070, 1);
            Invoker<Object> duplicate = invoker(snapshot, "b", 9, 0, 17070, 1000);
            Invoker<Object> second = invoker(snapshot, "b", 9, 0, 17071, 0);
            List<Invoker<Object>> all = Arrays.asList(first, duplicate, second);
            try (XdsLoadBalance lb = new XdsLoadBalance();
                    XdsLoadBalance.Permit held = lb.acquire(first)) {
                assertEquals(1, lb.active(endpoint(first)));
                assertEquals(0, lb.active(endpoint(duplicate)), "Permit identity must remain locality scoped");
                int busy = 0;
                for (int i = 0; i < 4000; i++) {
                    Invoker<Object> pick = lb.select(all, first.getUrl(), invocation(snapshot));
                    assertNotSame(duplicate, pick, "One endpoint picker must contain each socket only once");
                    if (pick == first) busy++;
                }
                if (leaf instanceof RoundRobin) assertEquals(2000, busy);
                else assertTrue(busy > 800 && busy < 1200, "Two distinct samples of the busy socket: " + busy);
                try (XdsLoadBalance.Permit other = lb.acquire(duplicate)) {
                    assertEquals(1, lb.active(endpoint(first)));
                    assertEquals(1, lb.active(endpoint(duplicate)));
                }
                assertEquals(0, lb.active(endpoint(duplicate)));
            }
        }
    }

    @Test
    void endpointCandidateIdentityNormalizesBracketedIpv6Sockets() {
        for (Message leaf : new Message[] {RoundRobin.getDefaultInstance(), LeastRequest.getDefaultInstance()}) {
            Snapshot snapshot = snapshot(XdsLbPolicyTest.typed(CLUSTER, leaf));
            Invoker<Object> first = invoker(snapshot, "a", 1, 0, 17070, 1);
            Invoker<Object> duplicate = invoker(snapshot, "b", 1, 0, 17070, 1);
            Invoker<Object> other = invoker(snapshot, "b", 1, 0, 17071, 1);
            List<Invoker<Object>> sameSocket = Arrays.asList(first, duplicate);
            for (int i = 0; i < sameSocket.size(); i++) {
                Invoker<Object> invoker = sameSocket.get(i);
                XdsEndpoint original = endpoint(invoker);
                LbEndpoint endpoint = original.getEndpoint().toBuilder()
                        .setEndpoint(Endpoint.newBuilder()
                                .setAddress(Address.newBuilder()
                                        .setSocketAddress(SocketAddress.newBuilder()
                                                .setAddress(i == 0 ? "::1" : "[::1]")
                                                .setPortValue(17070))))
                        .build();
                URL ipv6 = invoker.getUrl()
                        .putAttribute(
                                XdsEndpoint.ATTRIBUTE,
                                new XdsEndpoint(snapshot, original.getCluster(), original.getLocality(), endpoint));
                when(invoker.getUrl()).thenReturn(ipv6);
            }
            try (XdsLoadBalance lb = new XdsLoadBalance()) {
                for (int i = 0; i < 100; i++)
                    assertNotSame(
                            duplicate,
                            lb.select(Arrays.asList(first, duplicate, other), first.getUrl(), invocation(snapshot)));
            }
        }
    }

    @Test
    void wrappedEndpointPickersKeepTheSameSocketInIndependentLocalityScopes() {
        for (Message leaf : new Message[] {RoundRobin.getDefaultInstance(), LeastRequest.getDefaultInstance()}) {
            for (Message wrapped :
                    new Message[] {XdsLbPolicyTest.wrap(leaf), XdsLbPolicyTest.wrap(XdsLbPolicyTest.wrap(leaf))}) {
                Snapshot snapshot = snapshot(XdsLbPolicyTest.typed(CLUSTER, wrapped));
                Invoker<Object> first = invoker(snapshot, "a", 1, 0, 17070, 1);
                Invoker<Object> duplicate = invoker(snapshot, "b", 9, 0, 17070, 1);
                int firstPicks = 0;
                try (XdsLoadBalance lb = new XdsLoadBalance()) {
                    for (int i = 0; i < 2000; i++) {
                        if (lb.select(Arrays.asList(first, duplicate), first.getUrl(), invocation(snapshot)) == first)
                            firstPicks++;
                    }
                }
                assertTrue(firstPicks > 100 && firstPicks < 300, "Locality weights stay 1:9: " + firstPicks);
            }
        }
    }

    @Test
    void topologyAndEveryPolicyLayerBoundHistoricalPickerCachesAcrossManyUpdates() throws Exception {
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            for (int round = 0; round < 54; round++) {
                int leafIndex = round % 3;
                Message policy = leafIndex == 0
                        ? RoundRobin.getDefaultInstance()
                        : leafIndex == 1 ? RingHash.getDefaultInstance() : LeastRequest.getDefaultInstance();
                int depth = (round / 3) % 3;
                for (int level = 0; level < depth; level++) policy = XdsLbPolicyTest.wrap(policy);
                Snapshot snapshot = snapshot(XdsLbPolicyTest.typed(CLUSTER, policy));
                List<Invoker<Object>> all = new ArrayList<>();
                for (int priority = 0; priority < 2; priority++)
                    for (int zone = 0; zone < 3; zone++)
                        all.add(invoker(
                                snapshot,
                                "generation-" + round / 9 + "-" + zone,
                                1,
                                (round / 9) * 2 + priority,
                                17070 + priority * 3 + zone,
                                1));
                topology(snapshot, all);
                // Each call sees only one picker. The snapshot still contains every priority/locality.
                for (Invoker<Object> invoker : all)
                    assertSame(
                            invoker,
                            lb.select(Collections.singletonList(invoker), invoker.getUrl(), invocation(snapshot)));
                int scopes = depth == 0 ? 2 : 6;
                assertEquals(leafIndex == 0 ? scopes : 0, cache(lb, "cursors").size(), "RR cache at round " + round);
                assertEquals(leafIndex == 1 ? scopes : 0, cache(lb, "rings").size(), "Ring cache at round " + round);
                if (leafIndex == 1 && depth == 0) {
                    lb.select(all, all.get(0).getUrl(), invocation(snapshot));
                    for (int i = 0; i < 3; i++) when(all.get(i).isAvailable()).thenReturn(false);
                    lb.select(all, all.get(0).getUrl(), invocation(snapshot));
                    for (int i = 0; i < 3; i++) when(all.get(i).isAvailable()).thenReturn(true);
                }
                Map<String, ?> cursors = new LinkedHashMap<>(cache(lb, "cursors"));
                Map<String, ?> rings = new LinkedHashMap<>(cache(lb, "rings"));
                for (int i = 1; i < all.size(); i++)
                    when(all.get(i).isAvailable()).thenReturn(false);
                assertSame(all.get(0), lb.select(all, all.get(0).getUrl(), invocation(snapshot)));
                assertEquals(cursors, cache(lb, "cursors"), "Unready live scopes must retain their RR cursor");
                assertEquals(rings, cache(lb, "rings"), "Unready live scopes must retain their ring");
            }
        }
    }

    @Test
    void emptyCurrentTopologyReclaimsCachesEvenWhenThePickerHasNoEndpoints() throws Exception {
        Snapshot snapshot = snapshot(XdsLbPolicyTest.typed(CLUSTER, RoundRobin.getDefaultInstance()));
        Invoker<Object> first = invoker(snapshot, "zone", 1, 0, 17070, 1);
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            topology(snapshot, Collections.singletonList(first));
            lb.select(Collections.singletonList(first), first.getUrl(), invocation(snapshot));
            assertEquals(1, cache(lb, "cursors").size());
            when(snapshot.getEndpoints())
                    .thenReturn(Collections.singletonMap("cluster", ClusterLoadAssignment.getDefaultInstance()));
            assertThrows(
                    RuntimeException.class,
                    () -> lb.select(Collections.emptyList(), first.getUrl(), invocation(snapshot)));
            assertTrue(cache(lb, "cursors").isEmpty());
            assertTrue(cache(lb, "rings").isEmpty());
        }
    }

    @Test
    void fullSnapshotPreservesUnpickedClustersAndReclaimsRemovedClusters() throws Exception {
        Cluster rr = XdsLbPolicyTest.typed(CLUSTER, RoundRobin.getDefaultInstance());
        Cluster ring =
                XdsLbPolicyTest.typed(CLUSTER.toBuilder().setName("other").build(), RingHash.getDefaultInstance());
        Snapshot snapshot = snapshot(rr);
        Invoker<Object> first = invoker(snapshot, "a", 1, 0, 17070, 1);
        Invoker<Object> second = invoker(snapshot, "b", 1, 0, 17071, 1);
        XdsEndpoint original = endpoint(second);
        URL otherUrl = second.getUrl()
                .putAttribute(
                        XdsEndpoint.ATTRIBUTE,
                        new XdsEndpoint(snapshot, ring, original.getLocality(), original.getEndpoint()));
        when(second.getUrl()).thenReturn(otherUrl);
        Map<String, Cluster> clusters = new LinkedHashMap<>();
        clusters.put("cluster", rr);
        clusters.put("other", ring);
        when(snapshot.getClusters()).thenReturn(clusters);
        Map<String, ClusterLoadAssignment> assignments = new LinkedHashMap<>();
        assignments.put(
                "cluster",
                ClusterLoadAssignment.newBuilder()
                        .addEndpoints(endpoint(first).getLocality())
                        .build());
        assignments.put(
                "other",
                ClusterLoadAssignment.newBuilder()
                        .addEndpoints(endpoint(second).getLocality())
                        .build());
        when(snapshot.getEndpoints()).thenReturn(assignments);
        Invocation otherCall = mock(Invocation.class);
        when(otherCall.get(XdsRouteSelection.ATTRIBUTE))
                .thenReturn(new XdsRouteSelection(snapshot, null, "other", Collections.emptyMap()));
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            lb.select(Collections.singletonList(first), first.getUrl(), invocation(snapshot));
            lb.select(Collections.singletonList(second), otherUrl, otherCall);
            Map<String, ?> cursors = new LinkedHashMap<>(cache(lb, "cursors"));
            Map<String, ?> rings = new LinkedHashMap<>(cache(lb, "rings"));
            assertEquals(1, cursors.size());
            assertEquals(1, rings.size());
            for (int i = 0; i < 10; i++)
                lb.select(Collections.singletonList(first), first.getUrl(), invocation(snapshot));
            assertEquals(cursors, cache(lb, "cursors"));
            assertEquals(rings, cache(lb, "rings"), "An unpicked cluster still belongs to the full topology");
            when(snapshot.getClusters()).thenReturn(Collections.singletonMap("cluster", rr));
            lb.select(Collections.singletonList(first), first.getUrl(), invocation(snapshot));
            assertEquals(cursors, cache(lb, "cursors"));
            assertTrue(cache(lb, "rings").isEmpty(), "CDS removal reclaims the other cluster's ring");
        }
    }

    private static void topology(Snapshot snapshot, List<Invoker<Object>> all) {
        ClusterLoadAssignment.Builder assignment =
                ClusterLoadAssignment.newBuilder().setClusterName("cluster");
        for (Invoker<Object> invoker : all)
            assignment.addEndpoints(endpoint(invoker).getLocality());
        when(snapshot.getEndpoints()).thenReturn(Collections.singletonMap("cluster", assignment.build()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, ?> cache(XdsLoadBalance lb, String field) throws Exception {
        Field member = XdsLoadBalance.class.getDeclaredField(field);
        member.setAccessible(true);
        return (Map<String, ?>) member.get(lb);
    }

    private static Cluster leastRequest(int choices) {
        return CLUSTER.toBuilder()
                .setLbPolicy(Cluster.LbPolicy.LEAST_REQUEST)
                .setLeastRequestLbConfig(
                        Cluster.LeastRequestLbConfig.newBuilder().setChoiceCount(UInt32Value.of(choices)))
                .build();
    }

    private static XdsEndpoint endpoint(Invoker<?> invoker) {
        return (XdsEndpoint) invoker.getUrl().getAttribute(XdsEndpoint.ATTRIBUTE);
    }

    private static Snapshot snapshot() {
        return snapshot(CLUSTER);
    }

    private static Snapshot snapshot(Cluster cluster) {
        Snapshot snapshot = mock(Snapshot.class, withSettings().stubOnly());
        when(snapshot.getTarget()).thenReturn(new DiscoveryTarget("echo.test.svc.cluster.local", 7070, "tri"));
        when(snapshot.getClusters()).thenReturn(Collections.singletonMap(cluster.getName(), cluster));
        return snapshot;
    }

    private static Invocation invocation(Snapshot snapshot) {
        Invocation invocation = mock(Invocation.class, withSettings().stubOnly());
        when(invocation.get(XdsRouteSelection.ATTRIBUTE))
                .thenReturn(new XdsRouteSelection(snapshot, null, CLUSTER.getName(), Collections.emptyMap()));
        return invocation;
    }

    @SuppressWarnings("unchecked")
    private static Invoker<Object> invoker(
            Snapshot snapshot, String zone, int localityWeight, int priority, int port, int weight) {
        LbEndpoint endpoint = LbEndpoint.newBuilder()
                .setLoadBalancingWeight(UInt32Value.of(weight))
                .setEndpoint(Endpoint.newBuilder()
                        .setAddress(Address.newBuilder()
                                .setSocketAddress(SocketAddress.newBuilder()
                                        .setAddress("127.0.0.1")
                                        .setPortValue(port))))
                .build();
        LocalityLbEndpoints locality = LocalityLbEndpoints.newBuilder()
                .setPriority(priority)
                .setLocality(Locality.newBuilder().setZone(zone))
                .setLoadBalancingWeight(UInt32Value.of(localityWeight))
                .addLbEndpoints(endpoint)
                .build();
        URL url = URL.valueOf("tri://127.0.0.1:" + port + "/Business")
                .putAttribute(
                        XdsEndpoint.ATTRIBUTE,
                        new XdsEndpoint(snapshot, snapshot.getClusters().get(CLUSTER.getName()), locality, endpoint));
        Invoker<Object> invoker = mock(Invoker.class, withSettings().stubOnly());
        when(invoker.getUrl()).thenReturn(url);
        when(invoker.isAvailable()).thenReturn(true);
        return invoker;
    }
}

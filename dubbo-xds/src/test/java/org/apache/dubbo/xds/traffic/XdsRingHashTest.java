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
import org.apache.dubbo.remoting.api.connection.ConnectionStateProvider;
import org.apache.dubbo.remoting.api.connection.ConnectionStateProvider.State;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.registry.DiscoveryTarget;
import org.apache.dubbo.xds.registry.XdsEndpoint;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import com.google.protobuf.Message;
import com.google.protobuf.UInt32Value;
import com.google.protobuf.UInt64Value;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster.RingHashLbConfig;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.Address;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.Locality;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.SocketAddress;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.Endpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LocalityLbEndpoints;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.load_balancing_policies.ring_hash.v3.RingHash;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class XdsRingHashTest {
    @Test
    void equivalentIpv6AddressesUseOneRingKeyAndPreserveInterfaceScopes() {
        assertEquals(
                XdsRingHash.address("2001:db8::1", 8080),
                XdsRingHash.address("[2001:0db8:0000:0000:0000:0000:0000:0001]", 8080));
        assertNotEquals(XdsRingHash.address("fe80::1%eth0", 8080), XdsRingHash.address("fe80::1%eth1", 8080));
        assertEquals("/echo.example:8080", XdsRingHash.address("echo.example", 8080));
        LocalityLbEndpoints.Builder locality = LocalityLbEndpoints.newBuilder();
        for (String host : Arrays.asList("2001:db8::1", "2001:0db8:0:0:0:0:0:1")) {
            locality.addLbEndpointsBuilder()
                    .getEndpointBuilder()
                    .getAddressBuilder()
                    .getSocketAddressBuilder()
                    .setAddress(host)
                    .setPortValue(8080);
        }
        ClusterLoadAssignment assignment =
                ClusterLoadAssignment.newBuilder().addEndpoints(locality).build();
        assertThrows(IllegalArgumentException.class, () -> XdsRingHash.validateEndpoints(assignment));
    }

    private static final Cluster CLUSTER = Cluster.newBuilder()
            .setName("ring")
            .setLbPolicy(Cluster.LbPolicy.RING_HASH)
            .build();

    @Test
    void aSingleRingCombinesLocalityAndEndpointWeightsWithoutRandomLocalitySelection() {
        Snapshot snapshot = snapshot();
        List<Invoker<Object>> invokers =
                Arrays.asList(invoker(snapshot, "a", 3, 0, 17070, 1), invoker(snapshot, "b", 1, 0, 17071, 3));
        XdsRingHash ring =
                XdsRingHash.update(null, invokers, CLUSTER, invokers.get(0).getUrl());
        int first = 0;
        for (int i = 0; i < 8000; i++)
            if (ring.select(invokers, XdsHash64.string("key-" + i)) == invokers.get(0)) first++;
        assertTrue(first >= 3200 && first <= 4800, "Combined weights are 3:3; observed " + first);
        assertEquals(1024, ring.size());
    }

    @Test
    void orderingAndInvokerReplacementKeepTheRingAndEndpointChangesHaveBoundedChurn() {
        Snapshot snapshot = snapshot();
        List<Invoker<Object>> original = Arrays.asList(
                invoker(snapshot, "a", 1, 0, 17070, 1),
                invoker(snapshot, "b", 1, 0, 17071, 1),
                invoker(snapshot, "b", 1, 0, 17072, 1));
        XdsRingHash ring =
                XdsRingHash.update(null, original, CLUSTER, original.get(0).getUrl());
        List<Invoker<Object>> reordered = new ArrayList<>(original);
        Collections.reverse(reordered);
        assertSame(
                ring,
                XdsRingHash.update(ring, reordered, CLUSTER, original.get(0).getUrl()));
        List<Invoker<Object>> grown = new ArrayList<>(original);
        grown.add(invoker(snapshot, "new", 1, 0, 17073, 1));
        XdsRingHash larger =
                XdsRingHash.update(ring, grown, CLUSTER, original.get(0).getUrl());
        int changed = 0;
        for (int i = 0; i < 8000; i++) {
            long hash = XdsHash64.string("sticky-" + i);
            assertSame(ring.select(original, hash), ring.select(reordered, hash));
            if (ring.select(original, hash) != larger.select(grown, hash)) changed++;
        }
        assertTrue(changed > 1000 && changed < 4000, "Adding one of four endpoints changed " + changed);
        List<Invoker<Object>> replacement =
                Arrays.asList(invoker(snapshot, "a", 1, 0, 17070, 1), original.get(1), original.get(2));
        assertSame(
                ring,
                XdsRingHash.update(ring, replacement, CLUSTER, original.get(0).getUrl()));
    }

    @Test
    void aConnectingHashedEndpointBuffersAndFailureUsesItsRingSuccessorThenRecoveryRestoresIt() {
        Snapshot snapshot = snapshot();
        List<Invoker<Object>> all =
                Arrays.asList(invoker(snapshot, "a", 1, 0, 17070, 1), invoker(snapshot, "b", 1, 0, 17071, 1));
        Source first = new Source();
        Source second = new Source();
        URL firstUrl = all.get(0).getUrl().putAttribute(ConnectionStateProvider.ATTRIBUTE, first);
        when(all.get(0).getUrl()).thenReturn(firstUrl);
        URL secondUrl = all.get(1).getUrl().putAttribute(ConnectionStateProvider.ATTRIBUTE, second);
        when(all.get(1).getUrl()).thenReturn(secondUrl);
        assertSame(first, all.get(0).getUrl().getAttribute(ConnectionStateProvider.ATTRIBUTE));
        assertSame(second, all.get(1).getUrl().getAttribute(ConnectionStateProvider.ATTRIBUTE));
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            Invocation call = invocation(snapshot, XdsHash64.string("alice"));
            Invoker<Object> target = lb.selectReady(all, all.get(0).getUrl(), call);
            assertEquals(
                    Cluster.LbPolicy.RING_HASH,
                    snapshot.getClusters().get("ring").getLbPolicy());
            assertEquals(2, first.listeners.size(), "Priority and ring each track connectivity");
            assertEquals(2, second.listeners.size(), "Priority and ring each track connectivity");
            Source selected = target == all.get(0) ? first : second;
            selected.change(State.CONNECTING);
            assertEquals(State.CONNECTING, XdsPriorityState.state(target));
            assertNull(
                    lb.selectReady(all, all.get(0).getUrl(), call),
                    "Do not rebuild a ring containing only READY endpoints");
            selected.change(State.TRANSIENT_FAILURE);
            Invoker<Object> successor = lb.selectReady(all, all.get(0).getUrl(), call);
            assertNotSame(target, successor);
            selected.change(State.CONNECTING);
            assertSame(successor, lb.selectReady(all, all.get(0).getUrl(), call), "A61 keeps TF sticky until READY");
            selected.change(State.IDLE);
            assertSame(successor, lb.selectReady(all, all.get(0).getUrl(), call));
            selected.change(State.CONNECTING);
            assertSame(successor, lb.selectReady(all, all.get(0).getUrl(), call));
            selected.change(State.READY);
            assertSame(target, lb.selectReady(all, all.get(0).getUrl(), call));
        }
        assertTrue(first.listeners.isEmpty());
        assertTrue(second.listeners.isEmpty());
    }

    @Test
    void ringsRespectTheConfiguredMemoryCapAndInvalidConfigurationsAndWeightsAreRejected() {
        List<Invoker<Object>> all = Arrays.asList(invoker(snapshot(), "a", 1, 0, 17070, 1));
        Cluster large = CLUSTER.toBuilder()
                .setRingHashLbConfig(RingHashLbConfig.newBuilder().setMinimumRingSize(UInt64Value.of(8192)))
                .build();
        XdsLoadBalance.validate(large);
        assertEquals(
                4096, XdsRingHash.update(null, all, large, all.get(0).getUrl()).size());
        assertEquals(
                128,
                XdsRingHash.update(null, all, large, all.get(0).getUrl().addParameter("xds.ring-size-cap", 128))
                        .size());
        for (RingHashLbConfig invalid : Arrays.asList(
                RingHashLbConfig.newBuilder()
                        .setMinimumRingSize(UInt64Value.of(0))
                        .build(),
                RingHashLbConfig.newBuilder()
                        .setMinimumRingSize(UInt64Value.of(3))
                        .setMaximumRingSize(UInt64Value.of(2))
                        .build(),
                RingHashLbConfig.newBuilder()
                        .setMaximumRingSize(UInt64Value.of(8388609))
                        .build(),
                RingHashLbConfig.newBuilder()
                        .setMaximumRingSize(UInt64Value.of(-1))
                        .build(),
                RingHashLbConfig.newBuilder()
                        .setHashFunction(RingHashLbConfig.HashFunction.MURMUR_HASH_2)
                        .build())) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> XdsLoadBalance.validate(
                            CLUSTER.toBuilder().setRingHashLbConfig(invalid).build()));
        }
        LocalityLbEndpoints locality = endpoint(all.get(0)).getLocality();
        assertThrows(
                IllegalArgumentException.class,
                () -> XdsRingHash.validateEndpoints(ClusterLoadAssignment.newBuilder()
                        .addEndpoints(locality.toBuilder()
                                .setLoadBalancingWeight(UInt32Value.of(-1))
                                .setLbEndpoints(
                                        0,
                                        locality.getLbEndpoints(0).toBuilder()
                                                .setLoadBalancingWeight(UInt32Value.of(2))))
                        .build()));
        assertThrows(
                IllegalArgumentException.class,
                () -> XdsRingHash.validateEndpoints(ClusterLoadAssignment.newBuilder()
                        .addEndpoints(locality)
                        .addEndpoints(locality.toBuilder()
                                .setLocality(Locality.newBuilder().setZone("duplicate")))
                        .build()));
        XdsRingHash.validateEndpoints(ClusterLoadAssignment.newBuilder()
                .addEndpoints(locality)
                .addEndpoints(locality.toBuilder().setPriority(1))
                .build());
    }

    @Test
    void twoExplicitRingFailuresPermitPriorityFallbackEvenWhileAnotherEndpointConnects() {
        Snapshot snapshot = snapshot();
        List<Invoker<Object>> all = Arrays.asList(
                invoker(snapshot, "a", 1, 0, 17070, 1),
                invoker(snapshot, "b", 1, 0, 17071, 1),
                invoker(snapshot, "c", 1, 0, 17072, 1),
                invoker(snapshot, "fallback", 1, 1, 17073, 1));
        Source connecting = new Source();
        connecting.change(State.CONNECTING);
        URL connectingUrl = all.get(0).getUrl().putAttribute(ConnectionStateProvider.ATTRIBUTE, connecting);
        when(all.get(0).getUrl()).thenReturn(connectingUrl);
        when(all.get(1).isAvailable()).thenReturn(false);
        when(all.get(2).isAvailable()).thenReturn(false);
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            assertSame(all.get(3), lb.selectReady(all, all.get(0).getUrl(), invocation(snapshot, 42)));
        }
    }

    @Test
    void typedDirectRingMatchesLegacyIncludingWeightsAndRingSizeAndZeroEndpointFiltering() {
        Cluster legacy = CLUSTER.toBuilder()
                .setRingHashLbConfig(RingHashLbConfig.newBuilder().setMinimumRingSize(UInt64Value.of(256)))
                .build();
        Cluster typed = XdsLbPolicyTest.typed(
                legacy,
                RingHash.newBuilder().setMinimumRingSize(UInt64Value.of(256)).build());
        Snapshot snapshot = snapshot(typed);
        List<Invoker<Object>> all =
                Arrays.asList(invoker(snapshot, "a", 3, 0, 17070, 1), invoker(snapshot, "b", 1, 0, 17071, 3));
        XdsRingHash ring = XdsRingHash.update(null, all, legacy, all.get(0).getUrl());
        assertSame(ring, XdsRingHash.update(ring, all, typed, all.get(0).getUrl()));
        assertEquals(256, ring.size());
        List<Invoker<Object>> withZero = new ArrayList<>(all);
        withZero.add(invoker(snapshot, "c", 1, 0, 17072, 0));
        withZero.add(invoker(snapshot, "disabled", 0, 0, 17073, 1));
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            for (int i = 0; i < 1000; i++) {
                long hash = XdsHash64.string("typed-key-" + i);
                assertSame(
                        ring.select(all, hash), lb.select(withZero, all.get(0).getUrl(), invocation(snapshot, hash)));
            }
        }
    }

    @Test
    void localityWrappedRingHasIndependentRingsAndWeightsLocalitiesInsteadOfBuildingOneGlobalRing() {
        Cluster direct = XdsLbPolicyTest.typed(CLUSTER, RingHash.getDefaultInstance());
        Cluster wrapped = XdsLbPolicyTest.typed(CLUSTER, XdsLbPolicyTest.wrap(RingHash.getDefaultInstance()));
        for (Cluster cluster : new Cluster[] {direct, wrapped}) {
            Snapshot snapshot = snapshot(cluster);
            Invoker<Object> small = invoker(snapshot, "small", 9, 0, 17070, 1);
            List<Invoker<Object>> all = Arrays.asList(
                    small,
                    invoker(snapshot, "large", 1, 0, 17071, 1),
                    invoker(snapshot, "large", 1, 0, 17072, 1),
                    invoker(snapshot, "large", 1, 0, 17073, 1));
            int first = 0;
            try (XdsLoadBalance lb = new XdsLoadBalance()) {
                for (int i = 0; i < 4000; i++) {
                    long hash = XdsHash64.string("locality-key-" + i);
                    if (lb.select(all, small.getUrl(), invocation(snapshot, hash)) == small) first++;
                }
            }
            if (cluster == direct) assertTrue(first > 2500 && first < 3400, "Global ring 9:3: " + first);
            else assertTrue(first > 3400 && first < 3800, "Locality selection 9:1: " + first);
        }
    }

    @Test
    void wrappedRingEndpointValidationIsPerLocalityAndDoesNotMultiplyLocalityWeightTwice() {
        Cluster wrapped = XdsLbPolicyTest.typed(CLUSTER, XdsLbPolicyTest.wrap(RingHash.getDefaultInstance()));
        Snapshot snapshot = snapshot(wrapped);
        Invoker<Object> first = invoker(snapshot, "a", -1, 0, 17070, 2);
        Invoker<Object> second = invoker(snapshot, "b", 1, 0, 17070, 2);
        ClusterLoadAssignment assignment = ClusterLoadAssignment.newBuilder()
                .addEndpoints(endpoint(first).getLocality())
                .addEndpoints(endpoint(second).getLocality())
                .build();
        assertDoesNotThrow(() -> XdsRingHash.validateEndpoints(assignment, XdsLbPolicy.from(wrapped)));
        assertThrows(
                IllegalArgumentException.class,
                () -> XdsRingHash.validateEndpoints(assignment, XdsLbPolicy.from(CLUSTER)));
        assertThrows(
                IllegalArgumentException.class,
                () -> XdsRingHash.validateEndpoints(
                        assignment.toBuilder()
                                .addEndpoints(endpoint(first).getLocality())
                                .build(),
                        XdsLbPolicy.from(wrapped)));
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            Invoker<Object> pick = lb.select(Arrays.asList(first, second), first.getUrl(), invocation(snapshot, 42));
            assertTrue(pick == first || pick == second);
        }
    }

    @Test
    void wrappedRingFailuresAreCountedWithinEachLocalityNotAcrossTheWholePriority() {
        Cluster wrapped = XdsLbPolicyTest.typed(CLUSTER, XdsLbPolicyTest.wrap(RingHash.getDefaultInstance()));
        Snapshot snapshot = snapshot(wrapped);
        List<Invoker<Object>> all = Arrays.asList(
                invoker(snapshot, "a", 1, 0, 17070, 1),
                invoker(snapshot, "a", 1, 0, 17071, 1),
                invoker(snapshot, "b", 1, 0, 17072, 1),
                invoker(snapshot, "b", 1, 0, 17073, 1),
                invoker(snapshot, "fallback", 1, 1, 17074, 1));
        for (int index : new int[] {0, 2}) when(all.get(index).isAvailable()).thenReturn(false);
        for (int index : new int[] {1, 3}) {
            Source connecting = new Source();
            connecting.change(State.CONNECTING);
            URL url = all.get(index).getUrl().putAttribute(ConnectionStateProvider.ATTRIBUTE, connecting);
            when(all.get(index).getUrl()).thenReturn(url);
        }
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            assertNull(
                    lb.selectReady(all, all.get(0).getUrl(), invocation(snapshot, 42)),
                    "Two failures in different rings must not bypass the primary priority's connecting grace");
        }
        List<Invoker<Object>> oneRing = Arrays.asList(all.get(0), all.get(2), all.get(1), all.get(4));
        // Move both explicit failures into the same locality ring.
        XdsEndpoint original = endpoint(all.get(2));
        URL moved = all.get(2)
                .getUrl()
                .putAttribute(
                        XdsEndpoint.ATTRIBUTE,
                        new XdsEndpoint(
                                snapshot,
                                wrapped,
                                original.getLocality().toBuilder()
                                        .setLocality(Locality.newBuilder().setZone("a"))
                                        .build(),
                                original.getEndpoint()));
        when(all.get(2).getUrl()).thenReturn(moved);
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            assertSame(all.get(4), lb.selectReady(oneRing, all.get(0).getUrl(), invocation(snapshot, 42)));
        }
    }

    @Test
    void wrappedRingRetainsConnectingMembersInItsSelectedLocality() {
        Cluster wrapped = XdsLbPolicyTest.typed(CLUSTER, XdsLbPolicyTest.wrap(RingHash.getDefaultInstance()));
        Snapshot snapshot = snapshot(wrapped);
        List<Invoker<Object>> all =
                Arrays.asList(invoker(snapshot, "a", 1, 0, 17070, 1), invoker(snapshot, "a", 1, 0, 17071, 1));
        Source first = new Source();
        Source second = new Source();
        URL firstUrl = all.get(0).getUrl().putAttribute(ConnectionStateProvider.ATTRIBUTE, first);
        URL secondUrl = all.get(1).getUrl().putAttribute(ConnectionStateProvider.ATTRIBUTE, second);
        when(all.get(0).getUrl()).thenReturn(firstUrl);
        when(all.get(1).getUrl()).thenReturn(secondUrl);
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            Invocation call = invocation(snapshot, XdsHash64.string("wrapped-sticky"));
            Invoker<Object> target = lb.selectReady(all, firstUrl, call);
            Source selected = target == all.get(0) ? first : second;
            selected.change(State.CONNECTING);
            assertNull(lb.selectReady(all, firstUrl, call));
            selected.change(State.TRANSIENT_FAILURE);
            Invoker<Object> successor = lb.selectReady(all, firstUrl, call);
            assertNotSame(target, successor);
            selected.change(State.CONNECTING);
            assertSame(successor, lb.selectReady(all, firstUrl, call));
            selected.change(State.READY);
            assertSame(target, lb.selectReady(all, firstUrl, call));
        }
        assertTrue(first.listeners.isEmpty());
        assertTrue(second.listeners.isEmpty());
    }

    @Test
    void stickyFailuresObservedBetweenPicksSurviveRingRebuildUntilReady() {
        for (int depth = 0; depth < 3; depth++) {
            Message policy = RingHash.getDefaultInstance();
            for (int level = 0; level < depth; level++) policy = XdsLbPolicyTest.wrap(policy);
            Snapshot snapshot = snapshot(XdsLbPolicyTest.typed(CLUSTER, policy));
            List<Invoker<Object>> all =
                    Arrays.asList(invoker(snapshot, "a", 1, 0, 17070, 1), invoker(snapshot, "a", 1, 0, 17071, 1));
            Source first = new Source();
            Source second = new Source();
            URL firstUrl = all.get(0).getUrl().putAttribute(ConnectionStateProvider.ATTRIBUTE, first);
            URL secondUrl = all.get(1).getUrl().putAttribute(ConnectionStateProvider.ATTRIBUTE, second);
            when(all.get(0).getUrl()).thenReturn(firstUrl);
            when(all.get(1).getUrl()).thenReturn(secondUrl);
            try (XdsLoadBalance lb = new XdsLoadBalance()) {
                Invocation call = invocation(snapshot, XdsHash64.string("between-picks"));
                Invoker<Object> target = lb.selectReady(all, firstUrl, call);
                Source selected = target == all.get(0) ? first : second;
                selected.change(State.TRANSIENT_FAILURE);
                selected.change(State.CONNECTING);
                // The cap changes cached geometry identity without changing these ring points.
                URL capped = firstUrl.addParameter("xds.ring-size-cap", 2048);
                Invoker<Object> successor = lb.selectReady(all, capped, call);
                assertNotNull(successor, "Notifications must preserve TF even without a pick during failure");
                assertNotSame(target, successor);
                selected.change(State.READY);
                assertSame(target, lb.selectReady(all, capped, call));
                selected.change(State.CONNECTING);
                assertNull(lb.selectReady(all, capped, call), "READY clears the sticky failure");
            }
            assertTrue(first.listeners.isEmpty());
            assertTrue(second.listeners.isEmpty());
        }
    }

    @Test
    void ringTopologyChurnReleasesRemovedEndpointAndScopeSubscriptions() {
        Snapshot snapshot = snapshot();
        List<Source> historical = new ArrayList<>();
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            for (int round = 0; round < 36; round++) {
                // Alternate endpoint-only changes and changes to the containing locality/priority.
                Invoker<Object> invoker = invoker(snapshot, "generation-" + round / 3, 1, round / 3, 17070 + round, 1);
                Source source = new Source();
                historical.add(source);
                URL url = invoker.getUrl().putAttribute(ConnectionStateProvider.ATTRIBUTE, source);
                when(invoker.getUrl()).thenReturn(url);
                ClusterLoadAssignment assignment = ClusterLoadAssignment.newBuilder()
                        .addEndpoints(endpoint(invoker).getLocality())
                        .build();
                when(snapshot.getEndpoints()).thenReturn(Collections.singletonMap("ring", assignment));
                assertSame(invoker, lb.selectReady(Collections.singletonList(invoker), url, invocation(snapshot, 42)));
                assertEquals(2, source.listeners.size());
                for (int old = 0; old < round; old++)
                    assertTrue(historical.get(old).listeners.isEmpty(), "Removed ring subscription at round " + round);
                source.change(State.CONNECTING);
                assertNull(lb.selectReady(Collections.singletonList(invoker), url, invocation(snapshot, 42)));
                assertEquals(2, source.listeners.size(), "A live connecting ring must not be evicted");
            }
        }
        for (Source source : historical) assertTrue(source.listeners.isEmpty());
    }

    static Snapshot snapshot() {
        return snapshot(CLUSTER);
    }

    static Snapshot snapshot(Cluster cluster) {
        Snapshot snapshot = mock(Snapshot.class, withSettings().stubOnly());
        when(snapshot.getTarget()).thenReturn(new DiscoveryTarget("echo.test.svc.cluster.local", 7070, "tri"));
        when(snapshot.getClusters()).thenReturn(Collections.singletonMap(CLUSTER.getName(), cluster));
        return snapshot;
    }

    static Invocation invocation(Snapshot snapshot, long hash) {
        Invocation invocation = mock(Invocation.class, withSettings().stubOnly());
        when(invocation.get(XdsRouteSelection.ATTRIBUTE))
                .thenReturn(new XdsRouteSelection(
                        snapshot, null, CLUSTER.getName(), Collections.emptyMap(), null, Collections.emptyMap(), hash));
        return invocation;
    }

    @SuppressWarnings("unchecked")
    static Invoker<Object> invoker(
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
        Invoker<Object> invoker = mock(Invoker.class, withSettings().stubOnly());
        when(invoker.getUrl())
                .thenReturn(URL.valueOf("tri://127.0.0.1:" + port + "/Business")
                        .putAttribute(XdsEndpoint.ATTRIBUTE, new XdsEndpoint(snapshot, CLUSTER, locality, endpoint)));
        when(invoker.isAvailable()).thenReturn(true);
        return invoker;
    }

    private static XdsEndpoint endpoint(Invoker<?> invoker) {
        return (XdsEndpoint) invoker.getUrl().getAttribute(XdsEndpoint.ATTRIBUTE);
    }

    private static final class Source implements ConnectionStateProvider {
        volatile State state = State.READY;
        final List<Consumer<State>> listeners = new CopyOnWriteArrayList<>();

        public State getConnectivityState() {
            return state;
        }

        public AutoCloseable addConnectivityListener(Consumer<State> listener) {
            listeners.add(listener);
            listener.accept(state);
            return () -> listeners.remove(listener);
        }

        void change(State state) {
            this.state = state;
            listeners.forEach(listener -> listener.accept(state));
        }
    }
}

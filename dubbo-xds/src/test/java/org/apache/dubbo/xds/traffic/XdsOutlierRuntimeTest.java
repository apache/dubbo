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
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.BootstrapInfo;
import org.apache.dubbo.xds.client.XdsClient;
import org.apache.dubbo.xds.client.XdsResourceGraph;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.client.XdsResourceType;
import org.apache.dubbo.xds.registry.DiscoveryTarget;
import org.apache.dubbo.xds.registry.XdsEndpoint;
import org.apache.dubbo.xds.security.XdsSecurityRuntime;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import com.google.protobuf.Any;
import com.google.protobuf.Duration;
import com.google.protobuf.Message;
import com.google.protobuf.UInt32Value;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.OutlierDetection;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.Address;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.Locality;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.SocketAddress;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.Endpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LocalityLbEndpoints;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.listener.v3.ApiListener;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.listener.v3.Listener;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.Route;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RouteAction;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RouteConfiguration;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RouteMatch;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.VirtualHost;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager;
import org.junit.jupiter.api.Test;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class XdsOutlierRuntimeTest {
    private static final Cluster ENABLED = Cluster.newBuilder()
            .setName("cluster")
            .setOutlierDetection(policy(0))
            .build();

    @Test
    void zeroIntervalUsesOneBoundedTimerAndRecoveryDoesNotRequireAnRpc() {
        int baseline = XdsOutlierRuntime.schedulerOwners();
        Snapshot snapshot = snapshot(ENABLED, locality(0, 7070));
        AtomicReference<Snapshot> current = new AtomicReference<>(snapshot);
        try (XdsOutlierRuntime runtime = new XdsOutlierRuntime()) {
            runtime.retain(snapshot, current::get);
            assertEquals(baseline + 1, XdsOutlierRuntime.schedulerOwners());
            assertTrue(XdsOutlierRuntime.schedulerQueueSize() <= 1);
            XdsEndpoint endpoint = endpoint(snapshot, 0, 7070, 0, current);
            runtime.selection(endpoint).newAttempt(endpoint).recordOutcome(false);
            await().until(() -> runtime.isEjected(endpoint));
            assertThrows(UnsupportedOperationException.class, () -> runtime.snapshot()
                    .clear());
            await().until(() -> !runtime.isEjected(endpoint));
            assertTrue(runtime.snapshot().get(0).getEjectionMultiplier() <= 1);
        }
        assertEquals(baseline, XdsOutlierRuntime.schedulerOwners());
        if (baseline == 0) await().until(() -> timerThreads() == 0);
    }

    @Test
    void fullTopologyRetainsHistoryAcrossNarrowPicksAndSecurityEpochsAndPriorityRecoveryIsNotReady() {
        Snapshot snapshot = snapshot(ENABLED, locality(0, 7070), locality(1, 7071));
        AtomicReference<Snapshot> current = new AtomicReference<>(snapshot);
        XdsEndpoint primary = endpoint(snapshot, 0, 7070, 1, current);
        XdsEndpoint rebuilt = endpoint(snapshot, 0, 7070, 2, current);
        XdsEndpoint fallback = endpoint(snapshot, 1, 7071, 0, current);
        Invoker<Object> first = invoker(primary);
        Invoker<Object> duplicate = invoker(rebuilt);
        Invoker<Object> second = invoker(fallback);
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            RpcInvocation invocation = invocation(snapshot);
            assertSame(first, lb.select(Arrays.asList(first, duplicate, second), first.getUrl(), invocation));
            XdsOutlierRuntime.Selection selection =
                    (XdsOutlierRuntime.Selection) invocation.get(XdsOutlierRuntime.ATTRIBUTE);
            selection.newAttempt(primary).recordOutcome(false);
            await().until(() -> lb.getOutlierRuntime().isEjected(primary));
            assertSame(second, lb.select(Arrays.asList(duplicate, second), second.getUrl(), invocation));
            assertTrue(lb.getOutlierRuntime().isEjected(rebuilt));
            assertEquals(
                    2, lb.getOutlierRuntime().snapshot().size(), "Security/locality identities do not add sockets");
            assertSame(second, lb.select(Collections.singletonList(second), second.getUrl(), invocation));
            assertTrue(lb.getOutlierRuntime().isEjected(primary), "Narrow picker cannot retire full topology history");
            ConnectionStateProvider provider = mock(ConnectionStateProvider.class);
            when(provider.getConnectivityState()).thenReturn(ConnectionStateProvider.State.CONNECTING);
            when(provider.addConnectivityListener(any())).thenReturn(() -> {});
            URL connecting = duplicate.getUrl().putAttribute(ConnectionStateProvider.ATTRIBUTE, provider);
            when(duplicate.getUrl()).thenReturn(connecting);
            await().until(() -> !lb.getOutlierRuntime().isEjected(rebuilt));
            assertNull(
                    lb.selectReady(Arrays.asList(duplicate, second), second.getUrl(), invocation),
                    "Unejection is not transport READY; priority must still buffer");
            when(provider.getConnectivityState()).thenReturn(ConnectionStateProvider.State.READY);
            assertSame(duplicate, lb.select(Arrays.asList(duplicate, second), second.getUrl(), invocation));
        }
    }

    @Test
    void disableReenableAndRemoveReaddWhileIdleInvalidateOutstandingOutcomes() {
        Cluster slow = ENABLED.toBuilder().setOutlierDetection(policy(100000)).build();
        Snapshot initial = snapshot(slow, locality(0, 7070));
        AtomicReference<Snapshot> current = new AtomicReference<>(initial);
        XdsEndpoint endpoint = endpoint(initial, 0, 7070, 0, current);
        try (XdsOutlierRuntime runtime = new XdsOutlierRuntime()) {
            runtime.retain(initial, current::get);
            XdsOutlierDetector.AttemptPermit beforeDisable =
                    runtime.selection(endpoint).newAttempt(endpoint);
            current.set(snapshot(slow.toBuilder().clearOutlierDetection().build(), locality(0, 7070)));
            await().until(() -> runtime.snapshot().isEmpty());
            runtime.retain(current.get(), current::get);
            beforeDisable.recordOutcome(false);
            assertTrue(runtime.snapshot().isEmpty());
            current.set(snapshot(slow, locality(0, 7070)));
            runtime.retain(current.get(), current::get);
            XdsOutlierDetector.AttemptPermit beforeRemoval =
                    runtime.selection(endpoint).newAttempt(endpoint);
            current.set(snapshot(slow));
            await().until(() -> runtime.snapshot().isEmpty());
            current.set(snapshot(slow, locality(0, 7070)));
            await().until(() -> runtime.snapshot().size() == 1);
            beforeRemoval.recordOutcome(false);
            assertEquals(0, runtime.snapshot().get(0).getActiveFailures());
            XdsOutlierDetector.AttemptPermit abandoned =
                    runtime.selection(endpoint).newAttempt(endpoint);
            abandoned.close();
            abandoned.recordOutcome(false);
            assertEquals(0, runtime.snapshot().get(0).getActiveFailures());
            XdsOutlierDetector.AttemptPermit outstanding =
                    runtime.selection(endpoint).newAttempt(endpoint);
            runtime.close();
            outstanding.recordOutcome(false);
            assertTrue(runtime.snapshot().isEmpty());
        }
    }

    @Test
    void idleDisableAndReenableClearEjectionWithoutAPickAndNullSourceRetiresLease() {
        Snapshot initial = snapshot(ENABLED, locality(0, 7070));
        AtomicReference<Snapshot> current = new AtomicReference<>(initial);
        XdsEndpoint endpoint = endpoint(initial, 0, 7070, 0, current);
        int baseline = XdsOutlierRuntime.schedulerOwners();
        try (XdsOutlierRuntime runtime = new XdsOutlierRuntime()) {
            runtime.retain(initial, current::get);
            runtime.selection(endpoint).newAttempt(endpoint).recordOutcome(false);
            await().until(() -> runtime.isEjected(endpoint));
            current.set(snapshot(ENABLED.toBuilder().clearOutlierDetection().build(), locality(0, 7070)));
            await().until(() ->
                    !runtime.isEjected(endpoint) && runtime.snapshot().isEmpty());
            current.set(snapshot(ENABLED, locality(0, 7070)));
            runtime.retain(current.get(), current::get);
            runtime.selection(endpoint).newAttempt(endpoint).recordOutcome(false);
            await().until(() -> runtime.isEjected(endpoint));
            current.set(null);
            await().until(() -> runtime.snapshot().isEmpty());
            assertEquals(baseline, XdsOutlierRuntime.schedulerOwners());
        }
    }

    @Test
    void referencesAndTargetsNeverShareDetectorsAndClosingOneDoesNotStopAnother() {
        Cluster slow = ENABLED.toBuilder().setOutlierDetection(policy(100000)).build();
        Snapshot snapshot = snapshot(slow, locality(0, 7070));
        AtomicReference<Snapshot> current = new AtomicReference<>(snapshot);
        XdsEndpoint endpoint = endpoint(snapshot, 0, 7070, 0, current);
        try (XdsOutlierRuntime one = new XdsOutlierRuntime();
                XdsOutlierRuntime two = new XdsOutlierRuntime()) {
            one.retain(snapshot, current::get);
            two.retain(snapshot, current::get);
            one.selection(endpoint).newAttempt(endpoint).recordOutcome(false);
            assertEquals(1, one.snapshot().get(0).getActiveFailures());
            assertEquals(0, two.snapshot().get(0).getActiveFailures());
            Snapshot other = snapshot(slow, locality(0, 7070));
            when(other.getTarget()).thenReturn(new DiscoveryTarget("other.test", 7070, "tri"));
            one.retain(other, null);
            assertEquals(2, one.snapshot().size());
            current.set(snapshot(slow));
            one.retain(current.get(), current::get);
            assertEquals(1, one.snapshot().size(), "Only the departing target scope is retired");
            assertEquals("tri://other.test:7070", one.snapshot().get(0).getKey().getTarget());
            one.close();
            assertFalse(two.snapshot().isEmpty());
        }
    }

    @Test
    void referenceKeyAndAddressBudgetsAreHardBoundsAndLastLeaseStopsTimer() {
        int baseline = XdsOutlierRuntime.schedulerOwners();
        List<XdsOutlierRuntime> owners = new ArrayList<>();
        Snapshot snapshot = snapshot(ENABLED, locality(0, 7070));
        try {
            for (int n = baseline; n < XdsOutlierRuntime.MAX_REFERENCES; n++) {
                XdsOutlierRuntime runtime = new XdsOutlierRuntime();
                owners.add(runtime);
                runtime.retain(snapshot, null);
            }
            try (XdsOutlierRuntime denied = new XdsOutlierRuntime()) {
                assertThrows(IllegalStateException.class, () -> denied.retain(snapshot, null));
                assertTrue(denied.snapshot().isEmpty());
                Snapshot plain =
                        snapshot(ENABLED.toBuilder().clearOutlierDetection().build(), manyAddresses());
                assertDoesNotThrow(() -> denied.retain(plain, null));
                assertTrue(denied.snapshot().isEmpty(), "Plain traffic survives exhausted process leases");
            }
            assertTrue(XdsOutlierRuntime.schedulerQueueSize() <= 1);
        } finally {
            owners.forEach(XdsOutlierRuntime::close);
        }
        assertEquals(baseline, XdsOutlierRuntime.schedulerOwners());
        try (XdsOutlierRuntime runtime = new XdsOutlierRuntime()) {
            List<LocalityLbEndpoints> keys = new ArrayList<>();
            for (int n = 0; n <= XdsOutlierRuntime.MAX_KEYS; n++) keys.add(locality(n, 7070));
            assertThrows(
                    IllegalStateException.class,
                    () -> runtime.retain(snapshot(ENABLED, keys.toArray(new LocalityLbEndpoints[0])), null));
            assertTrue(runtime.snapshot().isEmpty());
            LocalityLbEndpoints.Builder addresses = locality(0, 0).toBuilder().clearLbEndpoints();
            for (int n = 0; n <= XdsOutlierRuntime.MAX_ADDRESSES; n++)
                addresses.addAllLbEndpoints(locality(0, n).getLbEndpointsList());
            assertThrows(IllegalStateException.class, () -> runtime.retain(snapshot(ENABLED, addresses.build()), null));
        }
        if (baseline == 0) await().until(() -> timerThreads() == 0 && XdsOutlierRuntime.schedulerQueueSize() == 0);
    }

    @Test
    void concurrentLeaseChurnAndAnInvalidatedSourceCannotKillAnotherReferencesTimer() throws Exception {
        Snapshot snapshot = snapshot(ENABLED, locality(0, 7070));
        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            List<java.util.concurrent.Future<?>> jobs = new ArrayList<>();
            for (int n = 0; n < 100; n++)
                jobs.add(workers.submit(() -> {
                    try (XdsOutlierRuntime owner = new XdsOutlierRuntime()) {
                        owner.retain(snapshot, null);
                    }
                }));
            for (java.util.concurrent.Future<?> job : jobs) job.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
        }
        AtomicReference<Snapshot> current = new AtomicReference<>(snapshot);
        XdsEndpoint endpoint = endpoint(snapshot, 0, 7070, 0, current);
        try (XdsOutlierRuntime one = new XdsOutlierRuntime();
                XdsOutlierRuntime two = new XdsOutlierRuntime()) {
            one.retain(snapshot, current::get);
            two.retain(snapshot, null);
            Snapshot invalid = snapshot(ENABLED, locality(0, 7070));
            when(invalid.getTarget()).thenReturn(new DiscoveryTarget("wrong.test", 7070, "tri"));
            current.set(invalid);
            await().until(one::isLimited);
            assertTrue(one.snapshot().isEmpty());
            two.selection(endpoint).newAttempt(endpoint).recordOutcome(false);
            await().until(() -> two.isEjected(endpoint));
        }
        await().until(() -> timerThreads() == 0);
    }

    @Test
    void plain4097SocketsAndMetadataPicksDoNotConsumeAnyOdBudget() {
        Cluster plain = ENABLED.toBuilder().clearOutlierDetection().build();
        Snapshot snapshot = snapshot(plain, manyAddresses());
        AtomicReference<Snapshot> current = new AtomicReference<>(snapshot);
        Invoker<Object> candidate = invoker(endpoint(snapshot, 0, 7070, 0, current));
        int baseline = XdsOutlierRuntime.schedulerOwners();
        try (XdsLoadBalance lb = new XdsLoadBalance()) {
            assertSame(
                    candidate,
                    lb.select(Collections.singletonList(candidate), candidate.getUrl(), invocation(snapshot)));
            try (GraphFeed metadata = new GraphFeed(plain, manyAddresses())) {
                Snapshot accepted = metadata.graph.getSnapshot();
                XdsEndpoint metadataEndpoint = endpoint(accepted, 0, 7070, 0, new AtomicReference<>(accepted));
                Invoker<Object> delegate = invoker(metadataEndpoint);
                when(delegate.invoke(any()))
                        .thenAnswer(call -> org.apache.dubbo.rpc.AsyncRpcResult.newDefaultAsyncResult(
                                "metadata", call.getArgument(0)));
                XdsAdmissionInvoker<Object> admitted = new XdsAdmissionInvoker<>(delegate, metadataEndpoint);
                org.apache.dubbo.rpc.model.MethodDescriptor unary =
                        mock(org.apache.dubbo.rpc.model.MethodDescriptor.class);
                when(unary.getRpcType()).thenReturn(org.apache.dubbo.rpc.model.MethodDescriptor.RpcType.UNARY);
                try (org.mockito.MockedStatic<org.apache.dubbo.rpc.protocol.tri.TripleInvoker> transport =
                        mockStatic(org.apache.dubbo.rpc.protocol.tri.TripleInvoker.class)) {
                    transport
                            .when(() -> org.apache.dubbo.rpc.protocol.tri.TripleInvoker.resolveMethodDescriptor(
                                    any(), any()))
                            .thenReturn(unary);
                    assertEquals(
                            "metadata", admitted.invoke(new RpcInvocation()).getValue());
                } finally {
                    admitted.destroy();
                }
            }
            for (int n = 0; n <= XdsOutlierRuntime.MAX_TARGETS; n++) {
                Snapshot other = snapshot(plain, manyAddresses());
                when(other.getTarget()).thenReturn(new DiscoveryTarget("plain-" + n + ".test", 7070, "tri"));
                lb.getOutlierRuntime().retain(other, null);
            }
            assertTrue(lb.getOutlierRuntime().snapshot().isEmpty());
            assertEquals(baseline, XdsOutlierRuntime.schedulerOwners());
        }
    }

    @Test
    void disabledClustersIncludingConfiguredDisabledAlgorithmsDoNotSpendAddressOrKeyBudget() {
        Cluster disabled = ENABLED.toBuilder()
                .setName("disabled")
                .setOutlierDetection(policy(100000).toBuilder().setEnforcingFailurePercentage(UInt32Value.of(0)))
                .build();
        Snapshot mixed = snapshot(ENABLED, locality(0, 7070));
        java.util.Map<String, Cluster> clusters = new java.util.LinkedHashMap<>(mixed.getClusters());
        clusters.put(disabled.getName(), disabled);
        when(mixed.getClusters()).thenReturn(clusters);
        java.util.Map<String, ClusterLoadAssignment> assignments = new java.util.LinkedHashMap<>(mixed.getEndpoints());
        assignments.put(
                disabled.getName(),
                ClusterLoadAssignment.newBuilder()
                        .setClusterName(disabled.getName())
                        .addEndpoints(manyAddresses())
                        .build());
        when(mixed.getEndpoints()).thenReturn(assignments);
        try (XdsOutlierRuntime runtime = new XdsOutlierRuntime()) {
            runtime.retain(mixed, null);
            assertEquals(1, runtime.snapshot().size());
            assertEquals("cluster", runtime.snapshot().get(0).getKey().getCluster());
        }
    }

    @Test
    void disableToLargePlainTopologyRetiresOldPermitsWithoutMaintenanceExhaustion() {
        Cluster slow = ENABLED.toBuilder().setOutlierDetection(policy(100000)).build();
        Snapshot initial = snapshot(slow, locality(0, 7070));
        AtomicReference<Snapshot> current = new AtomicReference<>(initial);
        XdsEndpoint endpoint = endpoint(initial, 0, 7070, 0, current);
        try (XdsOutlierRuntime runtime = new XdsOutlierRuntime()) {
            runtime.retain(initial, current::get);
            XdsOutlierDetector.AttemptPermit old = runtime.selection(endpoint).newAttempt(endpoint);
            current.set(snapshot(slow.toBuilder().clearOutlierDetection().build(), manyAddresses()));
            assertDoesNotThrow(() -> runtime.retain(current.get(), current::get));
            old.recordOutcome(false);
            assertFalse(runtime.isLimited());
            assertTrue(runtime.snapshot().isEmpty());
        }
    }

    @Test
    void acceptedProducerEpochsSurviveLabelsAndWeightsButNotRapidRemovalOrDisable() {
        Cluster slow = ENABLED.toBuilder().setOutlierDetection(policy(100000)).build();
        try (GraphFeed feed = new GraphFeed(slow, locality(0, 7070), locality(0, 7071));
                XdsOutlierRuntime runtime = new XdsOutlierRuntime()) {
            Snapshot initial = feed.graph.getSnapshot();
            runtime.retain(initial, feed.graph::getSnapshot);
            AtomicReference<Snapshot> current = new AtomicReference<>(initial);
            XdsEndpoint endpoint = endpoint(initial, 0, 7070, 0, current);
            XdsOutlierDetector.AttemptPermit old = runtime.selection(endpoint).newAttempt(endpoint);
            XdsOutlierDetector.Key key =
                    new XdsOutlierDetector.Key(initial.getTarget().toString(), "cluster", 0);
            XdsOutlierDetector.Address a = new XdsOutlierDetector.Address("127.0.0.1", 7070);
            XdsOutlierDetector.Address b = new XdsOutlierDetector.Address("127.0.0.1", 7071);
            BooleanSupplier epochA = initial.getOutlierEpochs().get(key).get(a);
            BooleanSupplier epochB = initial.getOutlierEpochs().get(key).get(b);
            assertThrows(UnsupportedOperationException.class, () -> initial.getOutlierEpochs()
                    .clear());
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> initial.getOutlierEpochs().get(key).clear());
            synchronized (runtime) {
                feed.endpoints(
                        locality(0, 7070).toBuilder()
                                .setLoadBalancingWeight(UInt32Value.of(7))
                                .setLocality(Locality.newBuilder().setZone("different-label"))
                                .build(),
                        locality(0, 7071));
                feed.cluster(slow.toBuilder()
                        .setLbPolicy(Cluster.LbPolicy.LEAST_REQUEST)
                        .build());
                assertSame(
                        epochA,
                        feed.graph.getSnapshot().getOutlierEpochs().get(key).get(a));
                old.recordOutcome(true);
                assertEquals(1, runtime.snapshot().get(0).getActiveSuccesses());
                XdsOutlierDetector.AttemptPermit removed =
                        runtime.selection(endpoint).newAttempt(endpoint);
                feed.endpoints(locality(0, 7071));
                assertFalse(epochA.getAsBoolean());
                feed.endpoints(locality(0, 7070), locality(0, 7071));
                assertFalse(epochA.getAsBoolean(), "Readd cannot revive an old epoch before maintenance");
                assertSame(
                        epochB,
                        feed.graph.getSnapshot().getOutlierEpochs().get(key).get(b));
                removed.recordOutcome(false);
                assertEquals(0, runtime.snapshot().get(0).getActiveFailures());
                runtime.retain(feed.graph.getSnapshot(), feed.graph::getSnapshot);
                XdsOutlierDetector.AttemptPermit disabled =
                        runtime.selection(endpoint).newAttempt(endpoint);
                feed.cluster(slow.toBuilder().clearOutlierDetection().build());
                feed.cluster(slow);
                disabled.recordOutcome(false);
                runtime.retain(feed.graph.getSnapshot(), feed.graph::getSnapshot);
                assertTrue(runtime.snapshot().stream().allMatch(value -> value.getActiveFailures() == 0));
            }
        }
    }

    @Test
    void duplicateGraphInstancesAndClosedGraphsCannotShareOrRevivePermits() {
        Cluster slow = ENABLED.toBuilder().setOutlierDetection(policy(100000)).build();
        try (GraphFeed one = new GraphFeed(slow, locality(0, 7070));
                GraphFeed two = new GraphFeed(slow, locality(0, 7070));
                XdsOutlierRuntime runtime = new XdsOutlierRuntime()) {
            Snapshot first = one.graph.getSnapshot();
            Snapshot second = two.graph.getSnapshot();
            XdsOutlierDetector.Key key =
                    first.getOutlierEpochs().keySet().iterator().next();
            XdsOutlierDetector.Address socket =
                    first.getOutlierEpochs().get(key).keySet().iterator().next();
            assertNotSame(
                    first.getOutlierEpochs().get(key).get(socket),
                    second.getOutlierEpochs().get(key).get(socket));
            AtomicReference<Snapshot> current = new AtomicReference<>(first);
            XdsEndpoint endpoint = endpoint(first, 0, 7070, 0, current);
            synchronized (runtime) {
                runtime.retain(first, one.graph::getSnapshot);
                XdsOutlierDetector.AttemptPermit old =
                        runtime.selection(endpoint).newAttempt(endpoint);
                runtime.retain(second, null);
                old.recordOutcome(false);
                assertEquals(0, runtime.snapshot().get(0).getActiveFailures());
                runtime.retain(second, two.graph::getSnapshot);
                one.close();
                assertTrue(second.getOutlierEpochs().get(key).get(socket).getAsBoolean());
                XdsOutlierDetector.AttemptPermit closed =
                        runtime.selection(endpoint).newAttempt(endpoint);
                two.close();
                closed.recordOutcome(false);
                assertEquals(0, runtime.snapshot().get(0).getActiveFailures());
                assertFalse(second.getOutlierEpochs().get(key).get(socket).getAsBoolean());
            }
            await().until(() -> runtime.snapshot().isEmpty());
        }
    }

    @Test
    void producerStampStorageIsBoundedWithoutRejectingPlainLargeTopology() {
        try (GraphFeed feed = new GraphFeed(ENABLED, manyAddresses());
                XdsOutlierRuntime runtime = new XdsOutlierRuntime()) {
            assertTrue(feed.graph.getSnapshot().getOutlierEpochs().isEmpty());
            assertThrows(IllegalStateException.class, () -> runtime.retain(feed.graph.getSnapshot(), null));
            feed.cluster(ENABLED.toBuilder().clearOutlierDetection().build());
            assertTrue(feed.graph.getSnapshot().getOutlierEpochs().isEmpty());
            assertDoesNotThrow(() -> runtime.retain(feed.graph.getSnapshot(), null));
        }
    }

    /** Synchronous accepted-resource callbacks keep intermediate publications deterministic. */
    private static final class GraphFeed implements AutoCloseable {
        private final Map<String, XdsClient.ResourceWatcher<Message>> watchers = new LinkedHashMap<>();
        private final XdsResourceGraph graph;

        @SuppressWarnings("unchecked")
        private GraphFeed(Cluster cluster, LocalityLbEndpoints... localities) {
            XdsClient client = mock(XdsClient.class);
            when(client.getLoadStats()).thenReturn(new XdsLoadStats());
            doAnswer(call -> {
                        XdsResourceType<?> type = call.getArgument(0);
                        String name = type.getTypeUrl() + ":" + call.getArgument(1);
                        XdsClient.ResourceWatcher<Message> watcher = call.getArgument(2);
                        watchers.put(name, watcher);
                        return (AutoCloseable) () -> watchers.remove(name, watcher);
                    })
                    .when(client)
                    .watch(any(), anyString(), any(), any());
            BootstrapInfo bootstrap = mock(BootstrapInfo.class);
            when(bootstrap.clientListenerName(anyString())).thenReturn("listener");
            graph = new XdsResourceGraph(
                    client, bootstrap, new DiscoveryTarget("echo.test", 7070, "tri"), ignored -> {}, error -> {
                        throw new AssertionError(error);
                    });
            RouteConfiguration route = RouteConfiguration.newBuilder()
                    .setName("routes")
                    .addVirtualHosts(VirtualHost.newBuilder()
                            .addDomains("*")
                            .addRoutes(Route.newBuilder()
                                    .setMatch(RouteMatch.newBuilder().setPrefix("/"))
                                    .setRoute(RouteAction.newBuilder().setCluster("cluster"))))
                    .build();
            send(
                    XdsResourceType.LDS,
                    "listener",
                    Listener.newBuilder()
                            .setName("listener")
                            .setApiListener(ApiListener.newBuilder()
                                    .setApiListener(Any.pack(HttpConnectionManager.newBuilder()
                                            .setRouteConfig(route)
                                            .build())))
                            .build());
            cluster(cluster);
            endpoints(localities);
        }

        private void cluster(Cluster value) {
            send(
                    XdsResourceType.CDS,
                    "cluster",
                    value.toBuilder().setType(Cluster.DiscoveryType.EDS).build());
        }

        private void endpoints(LocalityLbEndpoints... values) {
            send(
                    XdsResourceType.EDS,
                    "cluster",
                    ClusterLoadAssignment.newBuilder()
                            .setClusterName("cluster")
                            .addAllEndpoints(Arrays.asList(values))
                            .build());
        }

        private void send(XdsResourceType<?> type, String name, Message resource) {
            watchers.get(type.getTypeUrl() + ":" + name).onChanged(resource);
        }

        @Override
        public void close() {
            graph.close();
        }
    }

    private static LocalityLbEndpoints manyAddresses() {
        LocalityLbEndpoints.Builder result = locality(0, 0).toBuilder().clearLbEndpoints();
        for (int n = 0; n <= XdsOutlierRuntime.MAX_ADDRESSES; n++)
            result.addAllLbEndpoints(locality(0, n).getLbEndpointsList());
        return result.build();
    }

    private static long timerThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.isAlive() && thread.getName().startsWith("dubbo-xds-outlier"))
                .count();
    }

    private static OutlierDetection policy(long intervalMillis) {
        return OutlierDetection.newBuilder()
                .setInterval(duration(intervalMillis))
                .setBaseEjectionTime(duration(500))
                .setMaxEjectionTime(duration(500))
                .setMaxEjectionPercent(UInt32Value.of(100))
                .setEnforcingSuccessRate(UInt32Value.of(0))
                .setEnforcingFailurePercentage(UInt32Value.of(100))
                .setFailurePercentageMinimumHosts(UInt32Value.of(1))
                .setFailurePercentageRequestVolume(UInt32Value.of(1))
                .build();
    }

    private static Duration duration(long millis) {
        return Duration.newBuilder()
                .setSeconds(millis / 1000)
                .setNanos((int) (millis % 1000) * 1000000)
                .build();
    }

    private static Snapshot snapshot(Cluster cluster, LocalityLbEndpoints... localities) {
        Snapshot result = mock(Snapshot.class);
        when(result.getTarget()).thenReturn(new DiscoveryTarget("echo.test", 7070, "tri"));
        when(result.getClusters()).thenReturn(Collections.singletonMap(cluster.getName(), cluster));
        when(result.getEndpoints())
                .thenReturn(Collections.singletonMap(
                        cluster.getName(),
                        ClusterLoadAssignment.newBuilder()
                                .setClusterName(cluster.getName())
                                .addAllEndpoints(Arrays.asList(localities))
                                .build()));
        return result;
    }

    private static LocalityLbEndpoints locality(int priority, int port) {
        return LocalityLbEndpoints.newBuilder()
                .setPriority(priority)
                .setLocality(Locality.newBuilder().setZone("zone"))
                .addLbEndpoints(LbEndpoint.newBuilder()
                        .setEndpoint(Endpoint.newBuilder()
                                .setAddress(Address.newBuilder()
                                        .setSocketAddress(SocketAddress.newBuilder()
                                                .setAddress("127.0.0.1")
                                                .setPortValue(port)))))
                .build();
    }

    private static XdsEndpoint endpoint(
            Snapshot snapshot, int priority, int port, long epoch, AtomicReference<Snapshot> current) {
        XdsSecurityRuntime security = mock(XdsSecurityRuntime.class);
        when(security.getEpoch()).thenReturn(epoch);
        BootstrapInfo bootstrap = mock(BootstrapInfo.class);
        when(bootstrap.getFingerprint()).thenReturn("runtime-test");
        when(security.getBootstrap()).thenReturn(bootstrap);
        LocalityLbEndpoints locality = locality(priority, port);
        return new XdsEndpoint(
                snapshot,
                snapshot.getClusters().get("cluster"),
                locality,
                locality.getLbEndpoints(0),
                security,
                current::get);
    }

    @SuppressWarnings("unchecked")
    private static Invoker<Object> invoker(XdsEndpoint endpoint) {
        Invoker<Object> invoker = mock(Invoker.class);
        when(invoker.isAvailable()).thenReturn(true);
        when(invoker.getUrl())
                .thenReturn(URL.valueOf("tri://127.0.0.1:" + endpoint.getPort() + "/Business")
                        .putAttribute(XdsEndpoint.ATTRIBUTE, endpoint));
        return invoker;
    }

    private static RpcInvocation invocation(Snapshot snapshot) {
        RpcInvocation invocation = new RpcInvocation();
        invocation.put(
                XdsRouteSelection.ATTRIBUTE, new XdsRouteSelection(snapshot, null, "cluster", Collections.emptyMap()));
        return invocation;
    }
}

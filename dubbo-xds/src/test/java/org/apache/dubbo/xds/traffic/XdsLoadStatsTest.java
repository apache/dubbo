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

import org.apache.dubbo.xds.bootstrap.Bootstrapper;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.ServerInfo;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.ConfigSource;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.Locality;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.SelfConfigSource;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.ClusterStats;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class XdsLoadStatsTest {
    private final Cluster cluster = Cluster.newBuilder().setName("business").build();

    @Test
    void cumulativeDropsSurviveIdleAndSnapshotsDoNotResetCounters() {
        XdsLoadStats stats = new XdsLoadStats();
        stats.accepted(cluster);
        stats.circuitDropped(cluster);
        stats.edsDropped(cluster);
        XdsLoadStats.Attempt call = stats.started(cluster);
        call.finished(null);
        call.finished(new IllegalStateException());
        XdsLoadStats.Snapshot value = stats.snapshot().get(0);
        assertEquals(1, value.getIssued());
        assertEquals(1, value.getSuccessful());
        assertEquals(0, value.getErrors());
        assertEquals(0, value.getInProgress());
        assertEquals(1, value.getCircuitDrops());
        assertEquals(1, value.getEdsDrops());
        assertEquals(1, stats.snapshot().get(0).getSuccessful());
        assertThrows(UnsupportedOperationException.class, () -> stats.snapshot().clear());
        stats.close();
        stats.circuitDropped(cluster);
        stats.started(cluster).finished(null);
        assertTrue(stats.snapshot().isEmpty());
    }

    @Test
    void concurrentCompletionAndCancellationHaveOneTerminalOutcome() {
        XdsLoadStats stats = new XdsLoadStats();
        List<CompletableFuture<Void>> work = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            XdsLoadStats.Attempt call = stats.started(cluster);
            work.add(CompletableFuture.runAsync(() -> call.finished(null)));
            work.add(CompletableFuture.runAsync(() -> call.finished(new IllegalStateException())));
        }
        CompletableFuture.allOf(work.toArray(new CompletableFuture[0])).join();
        XdsLoadStats.Snapshot value = stats.snapshot().get(0);
        assertEquals(100, value.getIssued());
        assertEquals(100, value.getSuccessful() + value.getErrors());
        assertEquals(0, value.getInProgress());
    }

    @Test
    void retirementKeepsInflightCountersAndBoundsIdleHistory() {
        XdsLoadStats stats = new XdsLoadStats();
        stats.accepted(cluster);
        XdsLoadStats.Attempt call = stats.started(cluster);
        stats.retired(cluster.getName());
        for (int i = 0; i < 200; i++) {
            Cluster temporary = Cluster.newBuilder().setName("retired-" + i).build();
            stats.accepted(temporary);
            stats.circuitDropped(temporary);
            stats.retired(temporary.getName());
        }
        assertEquals(129, stats.snapshot().size());
        assertEquals(
                1, stats.snapshot().stream().filter(s -> s.getInProgress() == 1).count());
        call.finished(null);
        assertEquals(128, stats.snapshot().size());
        stats.accepted(cluster);
        assertTrue(stats.snapshot().stream().anyMatch(s -> s.getCluster().equals("business") && s.isSubscribed()));
    }

    @Test
    void applicationsWithSameClusterOnlySeeTheirOwnAttemptsAndDrops() {
        try (XdsLoadStats root = new XdsLoadStats();
                XdsLoadStats.ScopeLease first = root.acquireScope(new Object());
                XdsLoadStats.ScopeLease second = root.acquireScope(new Object())) {
            root.accepted(cluster);
            XdsLoadStats a = first.getStats();
            XdsLoadStats b = second.getStats();
            assertTrue(a.snapshot().isEmpty());
            assertTrue(b.snapshot().isEmpty());
            a.started(cluster).finished(null);
            a.circuitDropped(cluster);
            a.edsDropped(cluster, "a-overload");
            b.started(cluster).finished(new IllegalStateException());
            b.started(cluster).finished(new IllegalStateException());
            b.edsDropped(cluster);
            assertCounts(a, 1, 1, 0, 0, 1, 1);
            assertCounts(b, 2, 0, 2, 0, 0, 1);
            assertCounts(root, 3, 1, 2, 0, 1, 2);
            assertTrue(a.snapshot().get(0).isSubscribed());
            assertTrue(b.snapshot().get(0).isSubscribed());
        }
    }

    @Test
    void applicationsWithDifferentClustersDoNotExposeGlobalCdsOrOtherApplications() {
        Cluster other = Cluster.newBuilder().setName("other-application").build();
        Cluster unused = Cluster.newBuilder().setName("unused-cds").build();
        try (XdsLoadStats root = new XdsLoadStats()) {
            root.accepted(cluster);
            root.accepted(other);
            root.accepted(unused);
            try (XdsLoadStats.ScopeLease first = root.acquireScope(new Object());
                    XdsLoadStats.ScopeLease second = root.acquireScope(new Object())) {
                first.getStats().circuitDropped(cluster);
                second.getStats().edsDropped(other);
                assertEquals(1, first.getStats().snapshot().size());
                assertEquals("business", first.getStats().snapshot().get(0).getCluster());
                assertTrue(first.getStats().snapshot().get(0).isSubscribed());
                assertEquals(1, second.getStats().snapshot().size());
                assertEquals(
                        "other-application", second.getStats().snapshot().get(0).getCluster());
                assertEquals(3, root.snapshot().size());
                root.retired(other.getName());
                assertFalse(second.getStats().snapshot().get(0).isSubscribed());
                assertTrue(first.getStats().snapshot().get(0).isSubscribed());
            }
        }
    }

    @Test
    void twoRegistriesShareOneOwnerIdentityAndReleaseOnlyTheirOwnLease() throws Exception {
        Object application = new String("same-application-name");
        Object equalApplication = new String("same-application-name");
        assertEquals(application, equalApplication);
        try (XdsLoadStats root = new XdsLoadStats();
                XdsLoadStats.ScopeLease registryA = root.acquireScope(application);
                XdsLoadStats.ScopeLease registryB = root.acquireScope(application);
                XdsLoadStats.ScopeLease differentOwner = root.acquireScope(equalApplication)) {
            XdsLoadStats shared = registryA.getStats();
            assertSame(shared, registryB.getStats());
            assertNotSame(shared, differentOwner.getStats());
            assertEquals(2, scopeCount(root));
            registryA.getStats().started(cluster).finished(null);
            registryB.getStats().started(cluster).finished(null);
            registryA.close();
            registryA.close();
            assertEquals(2, scopeCount(root));
            registryB.getStats().circuitDropped(cluster);
            assertCounts(shared, 2, 2, 0, 0, 1, 0);
            assertTrue(differentOwner.getStats().snapshot().isEmpty());
            assertCounts(root, 2, 2, 0, 0, 1, 0);
            registryB.close();
            assertTrue(shared.snapshot().isEmpty());
            assertEquals(1, scopeCount(root));
            try (XdsLoadStats.ScopeLease replacement = root.acquireScope(application)) {
                assertNotSame(shared, replacement.getStats());
                assertTrue(replacement.getStats().snapshot().isEmpty());
            }
            differentOwner.close();
            assertEquals(0, scopeCount(root));
        }
    }

    @Test
    void lastLeaseCloseReleasesOwnerAndLateCompletionCannotEnterReplacementScope() throws Exception {
        Object application = new Object();
        try (XdsLoadStats root = new XdsLoadStats()) {
            XdsLoadStats.ScopeLease lease = root.acquireScope(application);
            XdsLoadStats released = lease.getStats();
            XdsLoadStats.Attempt held = released.started(cluster);
            List<XdsLoadStats.Snapshot> immutable = released.snapshot();
            lease.close();
            lease.close();
            assertEquals(0, scopeCount(root));
            Field owner = XdsLoadStats.class.getDeclaredField("owner");
            owner.setAccessible(true);
            assertNull(owner.get(released));
            assertTrue(released.snapshot().isEmpty());
            released.started(cluster).finished(null);
            released.circuitDropped(cluster);
            released.edsDropped(cluster);
            assertCounts(root, 1, 0, 0, 1, 0, 0);
            try (XdsLoadStats.ScopeLease replacement = root.acquireScope(application)) {
                replacement.getStats().started(cluster).finished(null);
                held.finished(new IllegalStateException());
                held.finished(null);
                assertCounts(replacement.getStats(), 1, 1, 0, 0, 0, 0);
                assertCounts(root, 2, 1, 1, 0, 0, 0);
                assertTrue(released.snapshot().isEmpty());
                assertEquals(1, immutable.get(0).getInProgress());
                assertEquals(0, immutable.get(0).getErrors());
                assertThrows(UnsupportedOperationException.class, immutable::clear);
            }
            for (int i = 0; i < 200; i++) {
                try (XdsLoadStats.ScopeLease temporary = root.acquireScope(new Object())) {
                    temporary.getStats().circuitDropped(cluster);
                }
            }
            assertEquals(0, scopeCount(root));
        }
    }

    @Test
    void scopedAttemptsAndRootShareExactlyOneLrsAccountingStream() throws Exception {
        Cluster reporting = reportingCluster();
        ServerInfo server = server();
        Locality locality = Locality.newBuilder().setZone("zone").build();
        AtomicInteger changes = new AtomicInteger();
        Object application = new Object();
        try (XdsLoadStats root = new XdsLoadStats()) {
            root.getReports().setChangeListener(changes::incrementAndGet);
            root.accepted(reporting, server);
            try (XdsLoadStats.ScopeLease registryA = root.acquireScope(application);
                    XdsLoadStats.ScopeLease registryB = root.acquireScope(application);
                    XdsLoadStats.ScopeLease other = root.acquireScope(new Object())) {
                assertSame(root.getReports(), registryA.getStats().getReports());
                assertSame(root.getReports(), other.getStats().getReports());
                registryA.getStats().started(reporting, locality).finished(null);
                registryB.getStats().started(reporting, locality).finished(new IllegalStateException());
                other.getStats().started(reporting, locality).finished(null);
                root.started(reporting, locality).finished(new IllegalStateException());
                registryA.getStats().circuitDropped(reporting);
                registryB.getStats().edsDropped(reporting, "overload");
                other.getStats().circuitDropped(reporting);
                root.edsDropped(reporting, "overload");
                assertCounts(registryA.getStats(), 2, 1, 1, 0, 1, 1);
                assertCounts(other.getStats(), 1, 1, 0, 0, 1, 0);
                assertCounts(root, 4, 2, 2, 0, 2, 2);
                XdsLoadReports.Batch batch = root.getReports().prepare(server, Collections.emptySet(), true);
                assertEquals(1, batch.getStats().size());
                ClusterStats load = batch.getStats().get(0);
                assertEquals(4, load.getUpstreamLocalityStats(0).getTotalIssuedRequests());
                assertEquals(2, load.getUpstreamLocalityStats(0).getTotalSuccessfulRequests());
                assertEquals(2, load.getUpstreamLocalityStats(0).getTotalErrorRequests());
                assertEquals(0, load.getUpstreamLocalityStats(0).getTotalRequestsInProgress());
                assertEquals(locality, load.getUpstreamLocalityStats(0).getLocality());
                assertEquals(4, load.getTotalDroppedRequests());
                assertEquals(1, load.getDroppedRequestsCount());
                assertEquals("overload", load.getDroppedRequests(0).getCategory());
                assertEquals(2, load.getDroppedRequests(0).getDroppedCount());
                assertEquals(1, changes.get());
                batch.commit();
                batch.commit();
                ClusterStats next = root.getReports()
                        .prepare(server, Collections.emptySet(), true)
                        .getStats()
                        .get(0);
                assertEquals(0, next.getUpstreamLocalityStatsCount());
                assertEquals(0, next.getTotalDroppedRequests());
                assertCounts(root, 4, 2, 2, 0, 2, 2);
            }
            assertEquals(2, changes.get());
            assertEquals(Collections.singleton(server), root.getReports().servers());
        }
    }

    @Test
    void releasedScopeLateCompletionStillFinishesRootAndLrsOnceAfterIntervalCommit() throws Exception {
        Cluster reporting = reportingCluster();
        ServerInfo server = server();
        try (XdsLoadStats root = new XdsLoadStats()) {
            root.accepted(reporting, server);
            XdsLoadStats.ScopeLease lease = root.acquireScope(new Object());
            XdsLoadStats.Attempt held = lease.getStats().started(reporting);
            XdsLoadReports.Batch first = root.getReports().prepare(server, Collections.emptySet(), true);
            assertEquals(1, first.getStats().get(0).getUpstreamLocalityStats(0).getTotalIssuedRequests());
            assertEquals(1, first.getStats().get(0).getUpstreamLocalityStats(0).getTotalRequestsInProgress());
            first.commit();
            lease.close();
            root.retired(reporting.getName());
            List<CompletableFuture<Void>> completions = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                completions.add(CompletableFuture.runAsync(() -> held.finished(null)));
                completions.add(CompletableFuture.runAsync(() -> held.finished(new IllegalStateException())));
            }
            CompletableFuture.allOf(completions.toArray(new CompletableFuture[0]))
                    .join();
            XdsLoadStats.Snapshot cumulative = root.snapshot().get(0);
            assertEquals(1, cumulative.getIssued());
            assertEquals(1, cumulative.getSuccessful() + cumulative.getErrors());
            assertEquals(0, cumulative.getInProgress());
            assertFalse(cumulative.isSubscribed());
            assertTrue(lease.getStats().snapshot().isEmpty());
            assertEquals(0, scopeCount(root));
            XdsLoadReports.Batch last = root.getReports().prepare(server, Collections.emptySet(), true);
            ClusterStats load = last.getStats().get(0);
            assertEquals(0, load.getUpstreamLocalityStats(0).getTotalIssuedRequests());
            assertEquals(
                    cumulative.getSuccessful(), load.getUpstreamLocalityStats(0).getTotalSuccessfulRequests());
            assertEquals(
                    cumulative.getErrors(), load.getUpstreamLocalityStats(0).getTotalErrorRequests());
            assertEquals(0, load.getUpstreamLocalityStats(0).getTotalRequestsInProgress());
            last.commit();
            assertTrue(root.getReports().servers().isEmpty());
        }
    }

    @Test
    void scopedCompletionAndCancellationHaveOneMatchingRootOutcome() {
        try (XdsLoadStats root = new XdsLoadStats();
                XdsLoadStats.ScopeLease lease = root.acquireScope(new Object())) {
            XdsLoadStats view = lease.getStats();
            List<CompletableFuture<Void>> work = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                XdsLoadStats.Attempt call = view.started(cluster);
                work.add(CompletableFuture.runAsync(() -> call.finished(null)));
                work.add(CompletableFuture.runAsync(() -> call.finished(new IllegalStateException())));
            }
            CompletableFuture.allOf(work.toArray(new CompletableFuture[0])).join();
            XdsLoadStats.Snapshot scoped = view.snapshot().get(0);
            assertEquals(100, scoped.getIssued());
            assertEquals(100, scoped.getSuccessful() + scoped.getErrors());
            assertEquals(0, scoped.getInProgress());
            assertCounts(root, 100, scoped.getSuccessful(), scoped.getErrors(), 0, 0, 0);
        }
    }

    @Test
    void scopedRetiredHistoryIsBoundedAndInflightIsProtectedUntilCompletion() {
        try (XdsLoadStats root = new XdsLoadStats();
                XdsLoadStats.ScopeLease lease = root.acquireScope(new Object());
                XdsLoadStats.ScopeLease unusedApplication = root.acquireScope(new Object())) {
            XdsLoadStats view = lease.getStats();
            root.accepted(cluster);
            XdsLoadStats.Attempt held = view.started(cluster);
            root.retired(cluster.getName());
            for (int i = 0; i < 200; i++) {
                Cluster temporary = Cluster.newBuilder().setName("retired-" + i).build();
                root.accepted(temporary);
                view.circuitDropped(temporary);
                root.retired(temporary.getName());
            }
            assertEquals(129, root.snapshot().size());
            assertEquals(129, view.snapshot().size());
            assertEquals(
                    1,
                    view.snapshot().stream().filter(s -> s.getInProgress() == 1).count());
            assertTrue(view.snapshot().stream().noneMatch(XdsLoadStats.Snapshot::isSubscribed));
            assertTrue(unusedApplication.getStats().snapshot().isEmpty());
            held.finished(null);
            assertEquals(128, root.snapshot().size());
            assertEquals(128, view.snapshot().size());
            root.accepted(cluster);
            assertEquals(128, view.snapshot().size());
            view.edsDropped(cluster);
            assertTrue(view.snapshot().stream().anyMatch(s -> s.getCluster().equals("business") && s.isSubscribed()));
            assertEquals(129, view.snapshot().size());
        }
    }

    @Test
    void serviceReplacementOnlyUpdatesSubscriptionMetadataForUsedScopeKeys() {
        Cluster changed = cluster.toBuilder()
                .setEdsClusterConfig(Cluster.EdsClusterConfig.newBuilder().setServiceName("new-service"))
                .build();
        try (XdsLoadStats root = new XdsLoadStats();
                XdsLoadStats.ScopeLease lease = root.acquireScope(new Object())) {
            XdsLoadStats view = lease.getStats();
            root.accepted(cluster);
            XdsLoadStats.Attempt old = view.started(cluster);
            List<XdsLoadStats.Snapshot> before = view.snapshot();
            root.accepted(changed);
            assertEquals(1, view.snapshot().size());
            assertFalse(view.snapshot().get(0).isSubscribed());
            assertTrue(before.get(0).isSubscribed());
            assertEquals(1, before.get(0).getInProgress());
            view.started(changed).finished(null);
            old.finished(new IllegalStateException());
            assertEquals(2, view.snapshot().size());
            assertEquals(1, view.snapshot().get(0).getErrors());
            assertEquals("new-service", view.snapshot().get(1).getService());
            assertTrue(view.snapshot().get(1).isSubscribed());
            root.retired(cluster.getName());
            assertTrue(view.snapshot().stream().noneMatch(XdsLoadStats.Snapshot::isSubscribed));
        }
    }

    @Test
    void onlyRootOwnsCdsAndRuntimeCloseInvalidatesScopesWithoutRecreatingCounters() throws Exception {
        XdsLoadStats root = new XdsLoadStats();
        assertThrows(NullPointerException.class, () -> root.acquireScope(null));
        XdsLoadStats.ScopeLease lease = root.acquireScope(new Object());
        XdsLoadStats view = lease.getStats();
        assertThrows(IllegalStateException.class, () -> view.acquireScope(new Object()));
        assertThrows(IllegalStateException.class, () -> view.accepted(cluster));
        assertThrows(IllegalStateException.class, () -> view.accepted(cluster, server()));
        assertThrows(IllegalStateException.class, () -> view.retired(cluster.getName()));
        assertThrows(IllegalStateException.class, view::close);
        XdsLoadStats.Attempt held = view.started(cluster);
        root.close();
        root.close();
        lease.close();
        held.finished(null);
        held.finished(new IllegalStateException());
        view.started(cluster).finished(null);
        view.circuitDropped(cluster);
        view.edsDropped(cluster);
        root.started(cluster).finished(null);
        assertTrue(view.snapshot().isEmpty());
        assertTrue(root.snapshot().isEmpty());
        assertEquals(0, scopeCount(root));
        assertThrows(IllegalStateException.class, () -> root.acquireScope(new Object()));
    }

    private static void assertCounts(
            XdsLoadStats stats, long issued, long successful, long errors, long inProgress, long circuit, long eds) {
        assertEquals(1, stats.snapshot().size());
        XdsLoadStats.Snapshot value = stats.snapshot().get(0);
        assertEquals(issued, value.getIssued());
        assertEquals(successful, value.getSuccessful());
        assertEquals(errors, value.getErrors());
        assertEquals(inProgress, value.getInProgress());
        assertEquals(circuit, value.getCircuitDrops());
        assertEquals(eds, value.getEdsDrops());
    }

    private static int scopeCount(XdsLoadStats root) throws Exception {
        Field scopes = XdsLoadStats.class.getDeclaredField("scopes");
        scopes.setAccessible(true);
        return ((Map<?, ?>) scopes.get(root)).size();
    }

    private Cluster reportingCluster() {
        return cluster.toBuilder()
                .setLrsServer(ConfigSource.newBuilder().setSelf(SelfConfigSource.getDefaultInstance()))
                .build();
    }

    private static ServerInfo server() throws Exception {
        return Bootstrapper.parse(
                        "{\"xds_servers\":[{\"server_uri\":\"localhost:17070\",\"channel_creds\":[{\"type\":\"insecure\"}]}],\"node\":{\"id\":\"test\"}}")
                .getServers()
                .get(0);
    }
}

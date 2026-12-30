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
package org.apache.dubbo.xds.client;

import org.apache.dubbo.xds.bootstrap.Bootstrapper;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.BootstrapInfo;
import org.apache.dubbo.xds.client.XdsClient.ResourceStatus;
import org.apache.dubbo.xds.client.XdsClient.ResourceWatcher;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.registry.DiscoveryTarget;
import org.apache.dubbo.xds.traffic.XdsLoadBalance;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import com.google.protobuf.Any;
import com.google.protobuf.Message;
import com.google.protobuf.StringValue;
import com.google.protobuf.UInt32Value;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.Address;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.AggregatedConfigSource;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.ConfigSource;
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
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.WeightedCluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.Rds;
import io.grpc.xds.shaded.io.envoyproxy.envoy.service.discovery.v3.AggregatedDiscoveryServiceGrpc;
import io.grpc.xds.shaded.io.envoyproxy.envoy.service.discovery.v3.DiscoveryRequest;
import io.grpc.xds.shaded.io.envoyproxy.envoy.service.discovery.v3.DiscoveryResponse;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XdsClientTest {
    @Test
    void unknownUnwatchedAndUnchangedResponsesAndThrowingWatchersReturnCredit() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Watcher<Listener> listener = new Watcher<>();
            AtomicInteger invoked = new AtomicInteger();
            ResourceWatcher<Listener> faulty = new ResourceWatcher<Listener>() {
                @Override
                public void onChanged(Listener value) {
                    invoked.incrementAndGet();
                    throw new IllegalStateException("watcher failed");
                }

                @Override
                public void onAbsent() {}

                @Override
                public void onError(Throwable error) {}
            };
            try (AutoCloseable first = client.watch(XdsResourceType.LDS, "a", faulty);
                    AutoCloseable second = client.watch(XdsResourceType.LDS, "a", listener);
                    AutoCloseable removed = client.watch(XdsResourceType.CDS, "c", new Watcher<>())) {
                server.await(r -> r.getResourceNamesList().contains("c"));
                removed.close();
                server.await(
                        r -> r.getTypeUrl().equals(XdsResourceType.CDS.getTypeUrl()) && r.getResourceNamesCount() == 0);
                server.current()
                        .onNext(DiscoveryResponse.newBuilder()
                                .setTypeUrl("unknown")
                                .build());
                server.send(XdsResourceType.CDS, "1", "unwatched", clusterResource("c"));
                server.send(XdsResourceType.LDS, "1", "valid", listenerResource("a"));
                server.send(XdsResourceType.LDS, "1", "same", listenerResource("a"));
                server.send(XdsResourceType.LDS, "2", "delete");
                server.await(r -> "valid".equals(r.getResponseNonce()));
                server.await(r -> "same".equals(r.getResponseNonce()));
                server.await(r -> "delete".equals(r.getResponseNonce()));
                assertEquals(listenerResource("a"), listener.updates.poll(3, TimeUnit.SECONDS));
                assertNotNull(listener.absent.poll(3, TimeUnit.SECONDS));
                assertEquals(1, invoked.get());
                assertEquals(5L, client.inspectAdsFlowControl().get("receivedResponses"));
                assertEquals(1, server.streams.get());
            }
        }
    }

    @Test
    void delayedDiscoveryHandoffCannotGrantExtraCreditAcrossReconnectOrAfterClose() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            BlockingQueue<CompletableFuture<Void>> updates = new LinkedBlockingQueue<>();
            ResourceWatcher<Listener> watcher = new ResourceWatcher<Listener>() {
                @Override
                public void onChanged(Listener value) {
                    CompletableFuture<Void> accepted = new CompletableFuture<>();
                    client.trackDiscoveryHandoff(accepted);
                    updates.add(accepted);
                }

                @Override
                public void onAbsent() {}

                @Override
                public void onError(Throwable error) {}
            };
            try (AutoCloseable watch = client.watch(XdsResourceType.LDS, "a", watcher)) {
                server.await(r -> r.getResourceNamesList().contains("a"));
                server.send(XdsResourceType.LDS, "1", "first", listenerResource("a"));
                server.await(r -> "first".equals(r.getResponseNonce()));
                CompletableFuture<Void> previous = updates.poll(3, TimeUnit.SECONDS);
                assertNotNull(previous);
                server.current().onCompleted();
                server.await(r -> r.getResponseNonce().isEmpty() && "1".equals(r.getVersionInfo()));
                assertEquals(2, server.streams.get());
                try (AutoCloseable missing = client.watch(XdsResourceType.EDS, "missing", new Watcher<>())) {
                    server.await(r -> r.getResourceNamesList().contains("missing"));
                    // This stream can send subscriptions but cannot read any response yet.
                    assertNull(fetchTimer(client, XdsResourceType.EDS, "missing"));
                    server.send(
                            XdsResourceType.LDS,
                            "2",
                            "new",
                            listenerResource("a").toBuilder()
                                    .setStatPrefix("new")
                                    .build());
                    server.send(XdsResourceType.LDS, "3", "waiting", listenerResource("a"));
                    assertNull(server.requests.poll(200, TimeUnit.MILLISECONDS));
                    assertTrue(previous.cancel(false));
                    assertFalse(previous.complete(null));
                    server.await(r -> "new".equals(r.getResponseNonce()));
                    awaitFetchTimer(client, XdsResourceType.EDS, "missing");
                    CompletableFuture<Void> current = updates.poll(3, TimeUnit.SECONDS);
                    assertNotNull(current);
                    assertNull(server.requests.poll(200, TimeUnit.MILLISECONDS));
                    assertEquals(1L, client.inspectAdsFlowControl().get("pendingResponses"));
                    client.close();
                    assertTrue(stateExecutor(client).awaitTermination(3, TimeUnit.SECONDS));
                    current.complete(null);
                    assertEquals(0L, client.inspectAdsFlowControl().get("pendingResponseBytes"));
                    assertEquals(0L, client.inspectAdsFlowControl().get("pendingResponses"));
                    assertEquals(2L, client.inspectAdsFlowControl().get("receivedResponses"));
                }
            }
        }
    }

    @Test
    void sharedStreamWaitsForBothConsumersAndDrainsAnOrderedBurst(TestReporter reporter) throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            CompletableFuture<Void> first = new CompletableFuture<>();
            CompletableFuture<Void> second = new CompletableFuture<>();
            CountDownLatch registered = new CountDownLatch(2);
            ResourceWatcher<Listener> slow = new ResourceWatcher<Listener>() {
                @Override
                public void onChanged(Listener value) {
                    client.trackDiscoveryHandoff(value.getName().equals("first") ? first : second);
                    registered.countDown();
                }

                @Override
                public void onAbsent() {}

                @Override
                public void onError(Throwable error) {}
            };
            Watcher<ClusterLoadAssignment> other = new Watcher<>();
            try (AutoCloseable a = client.watch(XdsResourceType.LDS, "first", slow);
                    AutoCloseable b = client.watch(XdsResourceType.LDS, "second", slow);
                    AutoCloseable c = client.watch(XdsResourceType.EDS, "other", other)) {
                server.await(r -> r.getResourceNamesList().contains("other"));
                server.send(
                        XdsResourceType.LDS, "0", "blocking", listenerResource("first"), listenerResource("second"));
                server.await(r -> "blocking".equals(r.getResponseNonce()));
                assertTrue(registered.await(3, TimeUnit.SECONDS));
                long start = System.nanoTime();
                for (int i = 0; i < 128; i++) {
                    server.send(XdsResourceType.EDS, "v" + i, "n" + i, endpointResource("other", 8000 + i));
                }
                first.completeExceptionally(new IllegalStateException("cancelled handoff"));
                assertNull(other.updates.poll(150, TimeUnit.MILLISECONDS));
                Map<String, Long> blocked = client.inspectAdsFlowControl();
                assertEquals(1L, blocked.get("receivedResponses"));
                assertEquals(1L, blocked.get("pendingResponses"));
                assertTrue(blocked.get("pendingResponseBytes") > 0);
                second.complete(null);
                for (int i = 0; i < 128; i++) {
                    assertEquals(endpointResource("other", 8000 + i), other.updates.poll(3, TimeUnit.SECONDS));
                }
                server.await(r -> "n127".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                assertEquals(129L, client.inspectAdsFlowControl().get("receivedResponses"));
                assertEquals(1, server.streams.get());
                reporter.publishEntry(
                        "sharedStream",
                        blocked + ", burstAndWaitMillis=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            } finally {
                first.complete(null);
                second.complete(null);
            }
        }
    }

    @Test
    void sustainedAdsBurstSurvivesSlowAdmissionAndRepeatedReconnects(TestReporter reporter) throws Exception {
        long seconds = Long.getLong("dubbo.xds.soakSeconds", 1L);
        assertTrue(seconds > 0);
        long start = System.nanoTime();
        long deadline = start + TimeUnit.SECONDS.toNanos(seconds);
        long nextReconnect = start;
        long nextSample = start;
        int batches = 0;
        int rejected = 0;
        long[] latency = new long[1001];
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("soak"))) {
            BlockingQueue<CompletableFuture<Void>> gates = new LinkedBlockingQueue<>();
            Watcher<ClusterLoadAssignment> watcher = new Watcher<ClusterLoadAssignment>() {
                @Override
                public void onChanged(ClusterLoadAssignment resource) {
                    if (resource.getEndpoints(0)
                                    .getLbEndpoints(0)
                                    .getEndpoint()
                                    .getAddress()
                                    .getSocketAddress()
                                    .getPortValue()
                            == 8000) {
                        CompletableFuture<Void> gate = new CompletableFuture<>();
                        client.trackDiscoveryHandoff(gate);
                        gates.add(gate);
                    }
                    super.onChanged(resource);
                }
            };
            try (AutoCloseable watch = client.watch(XdsResourceType.EDS, "echo", watcher)) {
                server.await(r -> r.getResourceNamesList().contains("echo"));
                do {
                    long before = System.nanoTime();
                    for (int i = 0; i < 16; i++) {
                        String token = batches + "-" + i;
                        server.send(XdsResourceType.EDS, token, token, endpointResource("echo", 8000 + i));
                    }
                    CompletableFuture<Void> gate = gates.poll(3, TimeUnit.SECONDS);
                    assertNotNull(gate);
                    TimeUnit.MILLISECONDS.sleep(20);
                    assertEquals(1L, client.inspectAdsFlowControl().get("pendingResponses"));
                    gate.complete(null);
                    for (int i = 0; i < 16; i++) {
                        String token = batches + "-" + i;
                        assertFalse(server.await(r -> token.equals(r.getResponseNonce()))
                                .hasErrorDetail());
                        assertEquals(endpointResource("echo", 8000 + i), watcher.updates.poll(3, TimeUnit.SECONDS));
                    }
                    latency[(int) Math.min(1000, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before))]++;
                    batches++;
                    if (batches % 8 == 1) {
                        server.send(XdsResourceType.EDS, "bad", "reject", endpointResource("echo", 0));
                        assertTrue(server.await(r -> "reject".equals(r.getResponseNonce()))
                                .hasErrorDetail());
                        assertNotNull(watcher.errors.poll(3, TimeUnit.SECONDS));
                        rejected++;
                    }
                    if (System.nanoTime() >= nextReconnect) {
                        server.current().onCompleted();
                        server.await(r -> r.getResponseNonce().isEmpty()
                                && !r.getVersionInfo().isEmpty());
                        assertNotNull(watcher.errors.poll(3, TimeUnit.SECONDS));
                        nextReconnect = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                    }
                    if (System.nanoTime() >= nextSample) {
                        Map<String, Long> stats = client.inspectAdsFlowControl();
                        assertTrue(stats.get("pendingResponses") <= 1);
                        reporter.publishEntry(
                                "sample",
                                "batches=" + batches + " heapBytes="
                                        + (Runtime.getRuntime().totalMemory()
                                                - Runtime.getRuntime().freeMemory())
                                        + " streams=" + server.streams.get() + " " + stats);
                        nextSample = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                    }
                } while (System.nanoTime() < deadline);
                assertEquals(
                        16L * batches + rejected, client.inspectAdsFlowControl().get("receivedResponses"));
            }
            client.close();
            assertTrue(stateExecutor(client).awaitTermination(3, TimeUnit.SECONDS));
            assertEquals(0L, client.inspectAdsFlowControl().get("pendingResponseBytes"));
            assertEquals(0L, client.inspectAdsFlowControl().get("pendingResponses"));
            long cumulative = 0;
            int p99 = 0;
            while (p99 < 1000 && (cumulative += latency[p99]) * 100 < batches * 99L) p99++;
            reporter.publishEntry(
                    "result",
                    "elapsedMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                            + " batches=" + batches + " rejected=" + rejected + " streams=" + server.streams.get()
                            + " batchP99Millis=" + p99 + " " + client.inspectAdsFlowControl());
        }
    }

    @Test
    void adsWaitsForTheWholeResponseBeforeReadingAgain() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Watcher<Listener> a = new Watcher<>();
            Watcher<Listener> b = new Watcher<>();
            try (AutoCloseable first = client.watch(XdsResourceType.LDS, "a", a);
                    AutoCloseable second = client.watch(XdsResourceType.LDS, "b", b)) {
                server.await(r -> r.getResourceNamesCount() == 2);
                try (CallbackPause pause = new CallbackPause(client)) {
                    server.send(XdsResourceType.LDS, "1", "initial", listenerResource("a"), listenerResource("b"));
                    server.await(r -> "initial".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                    server.send(
                            XdsResourceType.LDS,
                            "2",
                            "bad",
                            Listener.newBuilder().setName("a").build(),
                            listenerResource("b"));
                    server.send(XdsResourceType.LDS, "3", "removed");
                    server.send(XdsResourceType.LDS, "4", "restored", listenerResource("a"));
                    assertNull(
                            server.requests.poll(400, TimeUnit.MILLISECONDS),
                            "The next response must wait for callback completion, even after the first ACK");
                    Map<String, Long> pending = client.inspectAdsFlowControl();
                    assertEquals(1L, pending.get("pendingResponses"));
                    assertEquals(1L, pending.get("receivedResponses"));
                    assertTrue(pending.get("maxResourceBytes") > 0);
                    assertTrue(pending.get("pendingResponseBytes") > pending.get("maxResourceBytes"));
                    assertEquals(pending.get("maxResponseBytes"), pending.get("pendingResponseBytes"));
                    assertTrue(pending.get("pendingMillis") > 0);
                    assertEquals(
                            2,
                            client.snapshot(XdsResourceType.LDS)
                                    .get(3, TimeUnit.SECONDS)
                                    .size());
                    second.close();
                    server.await(r -> r.getResourceNamesCount() == 1 && "initial".equals(r.getResponseNonce()));
                }
                assertEquals(
                        "1",
                        server.await(r -> "bad".equals(r.getResponseNonce()) && r.hasErrorDetail())
                                .getVersionInfo());
                server.await(r -> "removed".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                server.await(r -> "restored".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                assertEquals(listenerResource("a"), a.updates.poll(3, TimeUnit.SECONDS));
                assertNotNull(a.errors.poll(3, TimeUnit.SECONDS));
                assertNotNull(a.absent.poll(3, TimeUnit.SECONDS));
                assertEquals(listenerResource("a"), a.updates.poll(3, TimeUnit.SECONDS));
                assertTrue(b.updates.isEmpty());
                assertEquals(1, server.streams.get());
            }
        }
    }

    @Test
    void resourceDiagnosticsDistinguishRequestsRejectionsLastGoodAndExplicitDeletion() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Watcher<Cluster> watcher = new Watcher<>();
            Cluster valid = clusterResource("cluster");
            Cluster invalid =
                    valid.toBuilder().setLbPolicy(Cluster.LbPolicy.MAGLEV).build();
            String key = XdsResourceType.CDS.getTypeUrl() + ":cluster";
            try (AutoCloseable watch =
                    client.watch(XdsResourceType.CDS, "cluster", watcher, XdsLoadBalance::validate)) {
                server.await(r -> r.getResourceNamesList().contains("cluster"));
                client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
                assertEquals(
                        ResourceStatus.REQUESTED,
                        client.getResourceMetadata().get(key).getStatus());
                server.send(XdsResourceType.CDS, "1", "initial-rejection", invalid);
                server.await(r -> "initial-rejection".equals(r.getResponseNonce()) && r.hasErrorDetail());
                client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
                assertEquals(
                        ResourceStatus.NACKED_WITHOUT_RESOURCE,
                        client.getResourceMetadata().get(key).getStatus());
                assertTrue(client.getResourceMetadata().get(key).getRejection().contains("MAGLEV"));
                server.send(XdsResourceType.CDS, "2", "accepted", valid);
                server.await(r -> "accepted".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
                assertEquals(
                        ResourceStatus.ACKED,
                        client.getResourceMetadata().get(key).getStatus());
                server.send(XdsResourceType.CDS, "3", "last-good", invalid);
                server.await(r -> "last-good".equals(r.getResponseNonce()) && r.hasErrorDetail());
                assertEquals(
                        valid,
                        client.snapshot(XdsResourceType.CDS)
                                .get(3, TimeUnit.SECONDS)
                                .get("cluster"));
                assertEquals(
                        ResourceStatus.NACKED_WITH_LAST_GOOD,
                        client.getResourceMetadata().get(key).getStatus());
                assertEquals("2", client.getResourceMetadata().get(key).getVersion());
                server.send(XdsResourceType.CDS, "4", "deleted");
                server.await(r -> "deleted".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                assertTrue(client.snapshot(XdsResourceType.CDS)
                        .get(3, TimeUnit.SECONDS)
                        .isEmpty());
                assertEquals(
                        ResourceStatus.ABSENT,
                        client.getResourceMetadata().get(key).getStatus());
            }
            client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
            assertFalse(client.getResourceMetadata().containsKey(key));
        }
    }

    @Test
    void subscriptionValidationRejectsCachedPoliciesNacksUpdatesAndEndsWithItsOwner() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Watcher<Cluster> discovery = new Watcher<>();
            Watcher<Cluster> execution = new Watcher<>();
            Cluster unsupported = clusterResource("cluster").toBuilder()
                    .setLbPolicy(Cluster.LbPolicy.MAGLEV)
                    .build();
            try (AutoCloseable diagnostic = client.watch(XdsResourceType.CDS, "cluster", discovery)) {
                server.await(r -> r.getResourceNamesList().contains("cluster"));
                server.send(XdsResourceType.CDS, "1", "diagnostic", unsupported);
                assertEquals(unsupported, discovery.updates.poll(3, TimeUnit.SECONDS));
                try (AutoCloseable nativeCall =
                        client.watch(XdsResourceType.CDS, "cluster", execution, XdsLoadBalance::validate)) {
                    assertNotNull(execution.errors.poll(3, TimeUnit.SECONDS));
                    assertEquals(1, execution.rejections.get());
                    assertTrue(execution.updates.isEmpty(), "A strict consumer cannot use an invalid cached resource");
                    Cluster valid = clusterResource("cluster");
                    server.send(XdsResourceType.CDS, "2", "valid", valid);
                    assertEquals(valid, discovery.updates.poll(3, TimeUnit.SECONDS));
                    assertEquals(valid, execution.updates.poll(3, TimeUnit.SECONDS));
                    server.await(r -> "valid".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                    Cluster bad = valid.toBuilder()
                            .setLbPolicy(Cluster.LbPolicy.LEAST_REQUEST)
                            .setLeastRequestLbConfig(
                                    Cluster.LeastRequestLbConfig.newBuilder().setChoiceCount(UInt32Value.of(0)))
                            .build();
                    server.send(XdsResourceType.CDS, "3", "invalid", bad);
                    DiscoveryRequest rejected =
                            server.await(r -> "invalid".equals(r.getResponseNonce()) && r.hasErrorDetail());
                    assertEquals("2", rejected.getVersionInfo());
                    assertEquals(
                            valid,
                            client.snapshot(XdsResourceType.CDS)
                                    .get(3, TimeUnit.SECONDS)
                                    .get("cluster"));
                    assertTrue(execution.updates.isEmpty());
                    assertTrue(discovery.updates.isEmpty());
                }
                client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
                server.send(XdsResourceType.CDS, "4", "discovery-only", unsupported);
                assertEquals(unsupported, discovery.updates.poll(3, TimeUnit.SECONDS));
                server.await(r -> "discovery-only".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                assertTrue(execution.updates.isEmpty());
                assertEquals(1, server.streams.get());
            }
        }
    }

    @Test
    void sharedWatchersNackKeepsLastGoodAndExplicitDeletionRemovesIt() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Watcher<Listener> one = new Watcher<>();
            Watcher<Listener> two = new Watcher<>();
            try (AutoCloseable a = client.watch(XdsResourceType.LDS, "service", one);
                    AutoCloseable b = client.watch(XdsResourceType.LDS, "service", two)) {
                server.await(r -> r.getResourceNamesList().contains("service"));
                Listener resource = listenerResource("service");
                server.send(XdsResourceType.LDS, "1", "n1", resource);
                assertEquals(resource, one.updates.poll(5, TimeUnit.SECONDS));
                assertEquals(resource, two.updates.poll(5, TimeUnit.SECONDS));
                server.await(r -> "n1".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                server.send(XdsResourceType.LDS, "2", "bad", StringValue.of("wrong payload"));
                DiscoveryRequest nack = server.await(r -> "bad".equals(r.getResponseNonce()) && r.hasErrorDetail());
                assertEquals("1", nack.getVersionInfo());
                assertEquals(
                        resource,
                        client.snapshot(XdsResourceType.LDS)
                                .get(5, TimeUnit.SECONDS)
                                .get("service"));
                server.send(XdsResourceType.LDS, "3", "removed");
                assertNotNull(one.absent.poll(5, TimeUnit.SECONDS));
                assertTrue(client.snapshot(XdsResourceType.LDS)
                        .get(5, TimeUnit.SECONDS)
                        .isEmpty());
                assertEquals(1, server.streams.get());
            }
        }
    }

    @Test
    void anOlderFullStateResponseDoesNotDeclareANewSubscriptionAbsent() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Watcher<Listener> old = new Watcher<>();
            Watcher<Listener> added = new Watcher<>();
            try (AutoCloseable first = client.watch(XdsResourceType.LDS, "old", old)) {
                server.await(r -> r.getResourceNamesList().contains("old"));
                server.send(XdsResourceType.LDS, "1", "old", listenerResource("old"));
                assertNotNull(old.updates.poll(5, TimeUnit.SECONDS));
                server.await(r -> "old".equals(r.getResponseNonce()));
                try (AutoCloseable second = client.watch(XdsResourceType.LDS, "new", added)) {
                    server.await(r -> r.getResourceNamesList().contains("new"));
                    server.send(XdsResourceType.LDS, "2", "older-response", listenerResource("old"));
                    server.await(r -> "older-response".equals(r.getResponseNonce()));
                    client.snapshot(XdsResourceType.LDS).get(5, TimeUnit.SECONDS);
                    assertFalse(client.getResourceMetadata()
                            .get(XdsResourceType.LDS.getTypeUrl() + ":new")
                            .isAbsent());
                    assertTrue(added.absent.isEmpty());
                }
            }
        }
    }

    @Test
    void mixedResponseAppliesValidResourcesAndNacksOnlyTheInvalidOne() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Watcher<Cluster> good = new Watcher<>();
            Watcher<Cluster> bad = new Watcher<>();
            Cluster c1 = clusterResource("c1");
            Cluster c2 = clusterResource("c2");
            try (AutoCloseable a = client.watch(XdsResourceType.CDS, "c1", good, XdsLoadBalance::validate);
                    AutoCloseable b = client.watch(XdsResourceType.CDS, "c2", bad, XdsLoadBalance::validate)) {
                server.await(r -> r.getResourceNamesCount() == 2);
                server.send(XdsResourceType.CDS, "1", "both", c1, c2);
                assertEquals(c1, good.updates.poll(3, TimeUnit.SECONDS));
                assertEquals(c2, bad.updates.poll(3, TimeUnit.SECONDS));
                server.await(r -> "both".equals(r.getResponseNonce()) && !r.hasErrorDetail());

                Cluster c1v2 = c1.toBuilder()
                        .setLbPolicy(Cluster.LbPolicy.LEAST_REQUEST)
                        .build();
                Cluster maglev =
                        c2.toBuilder().setLbPolicy(Cluster.LbPolicy.MAGLEV).build();
                server.send(XdsResourceType.CDS, "2", "mixed", c1v2, maglev);
                DiscoveryRequest nack = server.await(r -> "mixed".equals(r.getResponseNonce()) && r.hasErrorDetail());
                assertEquals("1", nack.getVersionInfo(), "A NACK reports the last fully accepted version");
                assertTrue(nack.getErrorDetail().getMessage().contains("c2"));
                assertFalse(nack.getErrorDetail().getMessage().contains("c1:"));
                assertEquals(c1v2, good.updates.poll(3, TimeUnit.SECONDS), "The valid resource is applied");
                assertEquals(c1v2, client.acceptedResources(XdsResourceType.CDS).get("c1"));
                assertEquals(c2, client.acceptedResources(XdsResourceType.CDS).get("c2"));
                assertNotNull(bad.errors.poll(3, TimeUnit.SECONDS));
                assertTrue(good.errors.isEmpty(), "An unrelated resource is not notified of the rejection");
                assertTrue(bad.updates.isEmpty());
                assertEquals(
                        c2,
                        client.snapshot(XdsResourceType.CDS)
                                .get(3, TimeUnit.SECONDS)
                                .get("c2"),
                        "The rejected resource keeps its last-good value");
                XdsClient.ResourceMetadata m1 =
                        client.getResourceMetadata().get(XdsResourceType.CDS.getTypeUrl() + ":c1");
                XdsClient.ResourceMetadata m2 =
                        client.getResourceMetadata().get(XdsResourceType.CDS.getTypeUrl() + ":c2");
                assertEquals(ResourceStatus.ACKED, m1.getStatus());
                assertEquals("2", m1.getVersion());
                assertEquals(ResourceStatus.NACKED_WITH_LAST_GOOD, m2.getStatus());
                assertEquals("1", m2.getVersion());
                assertEquals("2", m2.getRejectedVersion());
                assertTrue(m2.getRejection().contains("MAGLEV"));

                // A later response fixes the resource and clears its rejection.
                server.send(XdsResourceType.CDS, "3", "fixed", c1v2, c2);
                server.await(r -> "fixed".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
                m2 = client.getResourceMetadata().get(XdsResourceType.CDS.getTypeUrl() + ":c2");
                assertEquals(ResourceStatus.ACKED, m2.getStatus());
                assertEquals("3", m2.getVersion());
            }
        }
    }

    @Test
    void unattributableFullStateFailureDoesNotDeleteResources() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Watcher<Listener> one = new Watcher<>();
            Watcher<Listener> two = new Watcher<>();
            try (AutoCloseable a = client.watch(XdsResourceType.LDS, "a", one);
                    AutoCloseable b = client.watch(XdsResourceType.LDS, "b", two)) {
                server.await(r -> r.getResourceNamesCount() == 2);
                server.send(XdsResourceType.LDS, "1", "n1", listenerResource("a"), listenerResource("b"));
                assertNotNull(one.updates.poll(3, TimeUnit.SECONDS));
                assertNotNull(two.updates.poll(3, TimeUnit.SECONDS));
                Listener a2 = listenerResource("a").toBuilder()
                        .setStatPrefix("updated")
                        .build();
                server.send(XdsResourceType.LDS, "2", "n2", a2, StringValue.of("unreadable"));
                server.await(r -> "n2".equals(r.getResponseNonce()) && r.hasErrorDetail());
                assertEquals(a2, one.updates.poll(3, TimeUnit.SECONDS));
                assertNotNull(two.errors.poll(3, TimeUnit.SECONDS));
                assertTrue(two.absent.isEmpty(), "An unreadable payload is never inferred as a deletion");
                assertNotNull(client.snapshot(XdsResourceType.LDS)
                        .get(3, TimeUnit.SECONDS)
                        .get("b"));
                assertTrue(one.errors.isEmpty());
                assertEquals(
                        ResourceStatus.ACKED,
                        metadata(client, XdsResourceType.LDS, "a").getStatus());
                assertEquals("2", metadata(client, XdsResourceType.LDS, "a").getVersion());
                assertNull(metadata(client, XdsResourceType.LDS, "a").getRejectedVersion());
                assertEquals(
                        ResourceStatus.NACKED_WITH_LAST_GOOD,
                        metadata(client, XdsResourceType.LDS, "b").getStatus());
                assertEquals("1", metadata(client, XdsResourceType.LDS, "b").getVersion());
                assertEquals("2", metadata(client, XdsResourceType.LDS, "b").getRejectedVersion());
            }
        }
    }

    @Test
    void poolSharesAcrossOwnersRejectsConflictingIdentityAndReleasesLastOwner() throws Exception {
        try (FakeAds server = new FakeAds()) {
            int baseline = XdsRuntimePool.activeRuntimeCount();
            try (XdsRuntimePool.Lease one = XdsRuntimePool.acquire(server.bootstrap("node"));
                    XdsRuntimePool.Lease two = XdsRuntimePool.acquire(server.bootstrap("node"))) {
                assertSame(one.getClient(), two.getClient());
                assertEquals(baseline + 1, XdsRuntimePool.activeRuntimeCount());
                assertThrows(IllegalStateException.class, () -> XdsRuntimePool.acquire(server.bootstrap("other-node")));
                BootstrapInfo rewritten = Bootstrapper.parse("{\"xds_servers\":[{\"server_uri\":\"localhost:"
                        + server.server.getPort()
                        + "\",\"channel_creds\":[{\"type\":\"insecure\"}],\"server_features\":[\"xds_v3\"]}],"
                        + "\"node\":{\"id\":\"node\",\"metadata\":{\"ANNOTATIONS\":{\"cloud\":\"allocated\"}}}}");
                assertThrows(IllegalStateException.class, () -> XdsRuntimePool.acquire(rewritten));
                one.close();
                assertEquals("IDLE", two.getClient().getConnectionState());
            }
            assertEquals(baseline, XdsRuntimePool.activeRuntimeCount());
        }
    }

    @Test
    void repeatedFailuresDoNotQueueUnboundedErrorsBehindASlowWatcher() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Watcher<Listener> watcher = new Watcher<>();
            try (AutoCloseable watch = client.watch(XdsResourceType.LDS, "service", watcher)) {
                server.await(r -> r.getResourceNamesList().contains("service"));
                try (CallbackPause pause = new CallbackPause(client)) {
                    for (int i = 0; i < 3; i++) {
                        server.current().onCompleted();
                        server.await(r -> r.getResourceNamesList().contains("service"));
                    }
                    server.send(XdsResourceType.LDS, "v1", "restored", listenerResource("service"));
                    server.await(r -> "restored".equals(r.getResponseNonce()));
                }
                assertNotNull(watcher.updates.poll(3, TimeUnit.SECONDS));
                assertEquals(1, watcher.errors.size());
                assertEquals(2L, client.inspectAdsFlowControl().get("coalescedStreamErrors"));
                assertEquals(0L, client.inspectAdsFlowControl().get("pendingStreamErrors"));
            }
        }
    }

    @Test
    void disconnectAfterAQueuedRecoveryRemainsObservable() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Watcher<Listener> watcher = new Watcher<>();
            try (AutoCloseable watch = client.watch(XdsResourceType.LDS, "service", watcher)) {
                server.await(r -> r.getResourceNamesList().contains("service"));
                try (CallbackPause pause = new CallbackPause(client)) {
                    server.current().onCompleted();
                    server.await(r -> r.getResourceNamesList().contains("service"));
                    server.send(XdsResourceType.LDS, "v1", "restored", listenerResource("service"));
                    server.await(r -> "restored".equals(r.getResponseNonce()));
                    server.current().onCompleted();
                    server.await(r -> r.getResourceNamesList().contains("service"));
                    assertEquals(2L, client.inspectAdsFlowControl().get("pendingStreamErrors"));
                }
                assertNotNull(watcher.errors.poll(3, TimeUnit.SECONDS));
                assertNotNull(watcher.updates.poll(3, TimeUnit.SECONDS));
                assertNotNull(watcher.errors.poll(3, TimeUnit.SECONDS));
                assertEquals(0L, client.inspectAdsFlowControl().get("pendingStreamErrors"));
            }
        }
    }

    @Test
    void reconnectRestoresSubscriptionsAndVersionWithFreshNonce() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Watcher<Listener> watcher = new Watcher<>();
            try (AutoCloseable ignored = client.watch(XdsResourceType.LDS, "service", watcher)) {
                server.await(r -> r.getResourceNamesList().contains("service"));
                server.send(XdsResourceType.LDS, "v1", "old-nonce", listenerResource("service"));
                assertNotNull(watcher.updates.poll(5, TimeUnit.SECONDS));
                server.await(r -> "old-nonce".equals(r.getResponseNonce()));
                server.current().onCompleted();
                DiscoveryRequest resubscribe =
                        server.await(r -> r.getResponseNonce().isEmpty() && "v1".equals(r.getVersionInfo()));
                assertEquals("node", resubscribe.getNode().getId());
                assertEquals(2, server.streams.get());
            }
        }
    }

    @Test
    void undispatchedStreamDoesNotTimeOutAndStartsOnlyAfterTransportRecovers() throws Exception {
        // Accept TCP but never complete HTTP/2: the ADS observer exists, yet it is not transport-ready.
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                XdsClient client = new XdsClient(bootstrap(listener.getLocalPort(), "node"), Duration.ofMillis(200))) {
            listener.setSoTimeout(5000);
            Watcher<Listener> missing = new Watcher<>();
            Watcher<Listener> cancelled = new Watcher<>();
            try (AutoCloseable watch = client.watch(XdsResourceType.LDS, "missing", missing);
                    AutoCloseable removed = client.watch(XdsResourceType.LDS, "cancelled", cancelled);
                    Socket stalled = listener.accept()) {
                assertNull(missing.absent.poll(800, TimeUnit.MILLISECONDS));
                assertEquals("CONNECTING", client.getConnectionState());
                assertTrue(missing.errors.isEmpty());
                assertNull(fetchTimer(client, XdsResourceType.LDS, "missing"));
                assertEquals(
                        ResourceStatus.REQUESTED,
                        metadata(client, XdsResourceType.LDS, "missing").getStatus());
                removed.close();
                client.snapshot(XdsResourceType.LDS).get(3, TimeUnit.SECONDS);

                int port = listener.getLocalPort();
                listener.close();
                stalled.close();
                try (FakeAds restored = new FakeAds(port)) {
                    DiscoveryRequest request =
                            restored.await(r -> r.getResourceNamesList().contains("missing"));
                    assertFalse(request.getResourceNamesList().contains("cancelled"));
                    awaitFetchTimer(client, XdsResourceType.LDS, "missing");
                    assertNotNull(missing.absent.poll(3, TimeUnit.SECONDS));
                    assertTrue(cancelled.absent.isEmpty());
                    assertTrue(cancelled.updates.isEmpty());
                }
            }
        }
    }

    @Test
    void disconnectCancelsFetchAndBackoffDoesNotSpendTheReconnectedWindow() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"), Duration.ofMillis(1000))) {
            Watcher<Listener> missing = new Watcher<>();
            Watcher<Listener> addedOffline = new Watcher<>();
            try (AutoCloseable watch = client.watch(XdsResourceType.LDS, "missing", missing)) {
                server.await(r -> r.getResourceNamesList().contains("missing"));
                ScheduledFuture<?> original = awaitFetchTimer(client, XdsResourceType.LDS, "missing");
                assertNull(missing.absent.poll(600, TimeUnit.MILLISECONDS));
                int port = server.server.getPort();
                server.close();
                assertNotNull(missing.errors.poll(3, TimeUnit.SECONDS));
                assertTrue(original.isCancelled(), "Disconnect cancels the partially spent fetch window");
                assertNull(fetchTimer(client, XdsResourceType.LDS, "missing"));
                try (AutoCloseable offline = client.watch(XdsResourceType.LDS, "offline", addedOffline)) {
                    assertNull(missing.absent.poll(1400, TimeUnit.MILLISECONDS));
                    assertTrue(addedOffline.absent.isEmpty());
                    assertNotNull(
                            missing.errors.poll(3, TimeUnit.SECONDS), "Repeated unavailable attempts use backoff");
                    assertNull(fetchTimer(client, XdsResourceType.LDS, "missing"));
                    assertNull(fetchTimer(client, XdsResourceType.LDS, "offline"));
                    try (FakeAds restored = new FakeAds(port)) {
                        restored.await(r -> r.getResourceNamesCount() == 2);
                        ScheduledFuture<?> restarted = awaitFetchTimer(client, XdsResourceType.LDS, "missing");
                        assertFalse(original == restarted);
                        assertNull(
                                missing.absent.poll(500, TimeUnit.MILLISECONDS), "Reconnect grants a full new window");
                        assertTrue(addedOffline.absent.isEmpty());
                        assertNotNull(missing.absent.poll(3, TimeUnit.SECONDS));
                        assertNotNull(addedOffline.absent.poll(3, TimeUnit.SECONDS));
                    }
                }
            }
        }
    }

    @Test
    void readyMissingResourceTimesOutOnceWithoutResettingForSharedWatches() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"), Duration.ofMillis(600))) {
            Watcher<Listener> first = new Watcher<>();
            Watcher<Listener> second = new Watcher<>();
            Watcher<Listener> late = new Watcher<>();
            try (AutoCloseable one = client.watch(XdsResourceType.LDS, "missing", first)) {
                server.await(r -> r.getResourceNamesList().contains("missing"));
                ScheduledFuture<?> timer = awaitFetchTimer(client, XdsResourceType.LDS, "missing");
                assertNull(first.absent.poll(300, TimeUnit.MILLISECONDS));
                try (AutoCloseable two = client.watch(XdsResourceType.LDS, "missing", second)) {
                    client.snapshot(XdsResourceType.LDS).get(3, TimeUnit.SECONDS);
                    assertSame(timer, fetchTimer(client, XdsResourceType.LDS, "missing"));
                    assertNotNull(first.absent.poll(3, TimeUnit.SECONDS));
                    assertNotNull(second.absent.poll(3, TimeUnit.SECONDS));
                    assertEquals(
                            ResourceStatus.ABSENT,
                            metadata(client, XdsResourceType.LDS, "missing").getStatus());
                    try (AutoCloseable three = client.watch(XdsResourceType.LDS, "missing", late)) {
                        assertNotNull(late.absent.poll(3, TimeUnit.SECONDS));
                        assertNull(fetchTimer(client, XdsResourceType.LDS, "missing"));
                        assertNull(first.absent.poll(800, TimeUnit.MILLISECONDS), "Terminal absence is not re-timed");
                        assertTrue(second.absent.isEmpty());
                        assertTrue(late.absent.isEmpty());
                    }
                }
            }
        }
    }

    @Test
    void lastGoodRemainsUntimedButUncachedNackGetsAFullWindowAcrossReconnect() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"), Duration.ofMillis(500))) {
            Watcher<Cluster> cached = new Watcher<>();
            Watcher<Cluster> rejected = new Watcher<>();
            Watcher<Cluster> missing = new Watcher<>();
            try (AutoCloseable one = client.watch(XdsResourceType.CDS, "cached", cached, XdsLoadBalance::validate);
                    AutoCloseable two =
                            client.watch(XdsResourceType.CDS, "rejected", rejected, XdsLoadBalance::validate);
                    AutoCloseable three = client.watch(XdsResourceType.CDS, "missing", missing)) {
                server.await(r -> r.getResourceNamesCount() == 3);
                server.send(
                        XdsResourceType.CDS,
                        "1",
                        "mixed",
                        clusterResource("cached"),
                        clusterResource("rejected").toBuilder()
                                .setLbPolicy(Cluster.LbPolicy.MAGLEV)
                                .build());
                server.await(r -> "mixed".equals(r.getResponseNonce()) && r.hasErrorDetail());
                assertNotNull(cached.updates.poll(3, TimeUnit.SECONDS));
                assertNotNull(rejected.errors.poll(3, TimeUnit.SECONDS));
                assertNull(fetchTimer(client, XdsResourceType.CDS, "cached"));
                assertNull(fetchTimer(client, XdsResourceType.CDS, "rejected"));
                server.send(
                        XdsResourceType.CDS,
                        "2",
                        "last-good",
                        clusterResource("cached").toBuilder()
                                .setLbPolicy(Cluster.LbPolicy.MAGLEV)
                                .build(),
                        clusterResource("rejected").toBuilder()
                                .setLbPolicy(Cluster.LbPolicy.MAGLEV)
                                .build());
                server.await(r -> "last-good".equals(r.getResponseNonce()) && r.hasErrorDetail());
                assertNull(fetchTimer(client, XdsResourceType.CDS, "cached"));
                assertNotNull(missing.absent.poll(3, TimeUnit.SECONDS), "An unrelated resource still times out");
                server.current().onCompleted();
                server.await(r -> r.getResponseNonce().isEmpty() && r.getResourceNamesCount() == 3);
                assertNull(fetchTimer(client, XdsResourceType.CDS, "cached"));
                awaitFetchTimer(client, XdsResourceType.CDS, "rejected");
                assertNull(fetchTimer(client, XdsResourceType.CDS, "missing"));
                assertNull(rejected.absent.poll(200, TimeUnit.MILLISECONDS), "Reconnect grants a full new window");
                assertEquals(
                        ResourceStatus.NACKED_WITHOUT_RESOURCE,
                        metadata(client, XdsResourceType.CDS, "rejected").getStatus());
                assertNotNull(rejected.absent.poll(3, TimeUnit.SECONDS));
                client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
                assertEquals(
                        ResourceStatus.ABSENT,
                        metadata(client, XdsResourceType.CDS, "rejected").getStatus());
                assertNull(metadata(client, XdsResourceType.CDS, "rejected").getRejectedVersion());
                assertNull(metadata(client, XdsResourceType.CDS, "rejected").getRejection());
                assertTrue(cached.absent.isEmpty());
                assertTrue(missing.absent.isEmpty());
                assertEquals(
                        ResourceStatus.NACKED_WITH_LAST_GOOD,
                        metadata(client, XdsResourceType.CDS, "cached").getStatus());
            }
        }
    }

    @Test
    void fullStateOmissionDeletesPreviouslyReceivedInvalidButNotUnseenResources() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Watcher<Listener> good = new Watcher<>();
            Watcher<Listener> bad = new Watcher<>();
            Watcher<Listener> unseen = new Watcher<>();
            try (AutoCloseable a = client.watch(XdsResourceType.LDS, "a", good);
                    AutoCloseable b = client.watch(XdsResourceType.LDS, "b", bad);
                    AutoCloseable c = client.watch(XdsResourceType.LDS, "c", unseen)) {
                server.await(r -> r.getResourceNamesCount() == 3);
                server.send(
                        XdsResourceType.LDS,
                        "1",
                        "invalid-b",
                        listenerResource("a"),
                        Listener.newBuilder().setName("b").build());
                server.await(r -> "invalid-b".equals(r.getResponseNonce()) && r.hasErrorDetail());
                assertNotNull(bad.errors.poll(3, TimeUnit.SECONDS));
                assertEquals(
                        ResourceStatus.NACKED_WITHOUT_RESOURCE,
                        metadata(client, XdsResourceType.LDS, "b").getStatus());
                assertNull(fetchTimer(client, XdsResourceType.LDS, "b"));

                server.send(
                        XdsResourceType.LDS, "2", "unreadable", listenerResource("a"), StringValue.of("unreadable"));
                server.await(r -> "unreadable".equals(r.getResponseNonce()) && r.hasErrorDetail());
                client.snapshot(XdsResourceType.LDS).get(3, TimeUnit.SECONDS);
                assertTrue(bad.absent.isEmpty(), "Unattributable failures suppress deletion inference");
                assertEquals("1", metadata(client, XdsResourceType.LDS, "b").getRejectedVersion());
                assertEquals(
                        ResourceStatus.ACKED,
                        metadata(client, XdsResourceType.LDS, "a").getStatus());

                server.send(XdsResourceType.LDS, "3", "omitted-invalid", listenerResource("a"));
                server.await(r -> "omitted-invalid".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                assertNotNull(bad.absent.poll(3, TimeUnit.SECONDS));
                client.snapshot(XdsResourceType.LDS).get(3, TimeUnit.SECONDS);
                assertEquals(
                        ResourceStatus.ABSENT,
                        metadata(client, XdsResourceType.LDS, "b").getStatus());
                assertNull(metadata(client, XdsResourceType.LDS, "b").getRejection());
                assertNull(metadata(client, XdsResourceType.LDS, "b").getRejectedVersion());
                assertEquals(
                        ResourceStatus.REQUESTED,
                        metadata(client, XdsResourceType.LDS, "c").getStatus());
                assertTrue(unseen.absent.isEmpty());
            }
        }
    }

    @Test
    void ignoreResourceDeletionKeepsNamedRejectionOnFullStateOmission() throws Exception {
        try (FakeAds server = new FakeAds()) {
            BootstrapInfo bootstrap = Bootstrapper.parse(
                    "{\"xds_servers\":[{\"server_uri\":\"localhost:" + server.server.getPort()
                            + "\",\"channel_creds\":[{\"type\":\"insecure\"}],"
                            + "\"server_features\":[\"xds_v3\",\"ignore_resource_deletion\"]}],\"node\":{\"id\":\"node\"}}");
            try (XdsClient client = new XdsClient(bootstrap, Duration.ofMillis(300))) {
                Watcher<Listener> rejected = new Watcher<>();
                try (AutoCloseable watch = client.watch(XdsResourceType.LDS, "b", rejected)) {
                    server.await(r -> r.getResourceNamesList().contains("b"));
                    server.send(
                            XdsResourceType.LDS,
                            "1",
                            "invalid",
                            Listener.newBuilder().setName("b").build());
                    server.await(r -> "invalid".equals(r.getResponseNonce()) && r.hasErrorDetail());
                    assertNotNull(rejected.errors.poll(3, TimeUnit.SECONDS));
                    server.send(XdsResourceType.LDS, "2", "omitted");
                    server.await(r -> "omitted".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                    client.snapshot(XdsResourceType.LDS).get(3, TimeUnit.SECONDS);
                    assertEquals(
                            ResourceStatus.NACKED_WITHOUT_RESOURCE,
                            metadata(client, XdsResourceType.LDS, "b").getStatus());
                    assertEquals("1", metadata(client, XdsResourceType.LDS, "b").getRejectedVersion());
                    assertNull(fetchTimer(client, XdsResourceType.LDS, "b"));
                    assertNull(rejected.absent.poll(500, TimeUnit.MILLISECONDS));
                }
            }
        }
    }

    @Test
    void absentThenNamedInvalidReplaysErrorToNewWatchAndRecoversOnValidUpdate() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"), Duration.ofMillis(300))) {
            Watcher<Cluster> first = new Watcher<>();
            Watcher<Cluster> late = new Watcher<>();
            try (AutoCloseable a = client.watch(XdsResourceType.CDS, "cluster", first, XdsLoadBalance::validate)) {
                server.await(r -> r.getResourceNamesList().contains("cluster"));
                assertNotNull(first.absent.poll(3, TimeUnit.SECONDS));
                assertEquals(
                        ResourceStatus.ABSENT,
                        metadata(client, XdsResourceType.CDS, "cluster").getStatus());
                Cluster valid = clusterResource("cluster");
                Cluster invalid =
                        valid.toBuilder().setLbPolicy(Cluster.LbPolicy.MAGLEV).build();
                server.send(XdsResourceType.CDS, "1", "invalid-after-absent", invalid);
                server.await(r -> "invalid-after-absent".equals(r.getResponseNonce()) && r.hasErrorDetail());
                assertNotNull(first.errors.poll(3, TimeUnit.SECONDS));
                assertFalse(metadata(client, XdsResourceType.CDS, "cluster").isAbsent());
                try (AutoCloseable b = client.watch(XdsResourceType.CDS, "cluster", late, XdsLoadBalance::validate)) {
                    Throwable error = late.errors.poll(3, TimeUnit.SECONDS);
                    assertNotNull(error);
                    assertTrue(error.getMessage().contains("MAGLEV"));
                    assertNull(fetchTimer(client, XdsResourceType.CDS, "cluster"));
                    assertNull(late.absent.poll(500, TimeUnit.MILLISECONDS));
                    assertTrue(first.absent.isEmpty());
                    assertEquals(
                            ResourceStatus.NACKED_WITHOUT_RESOURCE,
                            metadata(client, XdsResourceType.CDS, "cluster").getStatus());
                    assertEquals(
                            "1",
                            metadata(client, XdsResourceType.CDS, "cluster").getRejectedVersion());
                    server.send(XdsResourceType.CDS, "2", "recovered", valid);
                    server.await(r -> "recovered".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                    assertEquals(valid, first.updates.poll(3, TimeUnit.SECONDS));
                    assertEquals(valid, late.updates.poll(3, TimeUnit.SECONDS));
                    client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
                    assertEquals(
                            ResourceStatus.ACKED,
                            metadata(client, XdsResourceType.CDS, "cluster").getStatus());
                    assertEquals(
                            "2",
                            metadata(client, XdsResourceType.CDS, "cluster").getVersion());
                    assertNull(metadata(client, XdsResourceType.CDS, "cluster").getRejectedVersion());
                    assertNull(metadata(client, XdsResourceType.CDS, "cluster").getRejection());
                }
            }
        }
    }

    @Test
    void edsPartialResponsesRetainEachNamedRejectionVersion() throws Exception {
        ClusterLoadAssignment a =
                ClusterLoadAssignment.newBuilder().setClusterName("a").build();
        ClusterLoadAssignment b =
                ClusterLoadAssignment.newBuilder().setClusterName("b").build();
        assertPartialRejectionVersions(
                XdsResourceType.EDS,
                a,
                b,
                a.toBuilder()
                        .addEndpoints(LocalityLbEndpoints.newBuilder().setPriority(1))
                        .build(),
                b.toBuilder()
                        .addEndpoints(LocalityLbEndpoints.newBuilder().setPriority(1))
                        .build());
    }

    @Test
    void rdsPartialResponsesRetainEachNamedRejectionVersion() throws Exception {
        RouteConfiguration a = RouteConfiguration.newBuilder().setName("a").build();
        RouteConfiguration b = RouteConfiguration.newBuilder().setName("b").build();
        assertPartialRejectionVersions(
                XdsResourceType.RDS,
                a,
                b,
                a.toBuilder()
                        .addVirtualHosts(VirtualHost.newBuilder().setName("invalid"))
                        .build(),
                b.toBuilder()
                        .addVirtualHosts(VirtualHost.newBuilder().setName("invalid"))
                        .build());
    }

    private static <T extends Message> void assertPartialRejectionVersions(
            XdsResourceType<T> type, T a, T b, T invalidA, T invalidB) throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Watcher<T> first = new Watcher<>();
            Watcher<T> second = new Watcher<>();
            Watcher<T> unseen = new Watcher<>();
            try (AutoCloseable one = client.watch(type, "a", first);
                    AutoCloseable two = client.watch(type, "b", second);
                    AutoCloseable three = client.watch(type, "c", unseen)) {
                server.await(r -> r.getResourceNamesCount() == 3);
                server.send(type, "1", "both", a, b);
                server.await(r -> "both".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                assertEquals(a, first.updates.poll(3, TimeUnit.SECONDS));
                assertEquals(b, second.updates.poll(3, TimeUnit.SECONDS));
                server.send(type, "2", "invalid-b", invalidB);
                server.await(r -> "invalid-b".equals(r.getResponseNonce()) && r.hasErrorDetail());
                assertNotNull(second.errors.poll(3, TimeUnit.SECONDS));
                String reason = metadata(client, type, "b").getRejection();
                assertEquals("2", metadata(client, type, "b").getRejectedVersion());

                server.send(type, "3", "only-valid-a", a);
                server.await(r -> "only-valid-a".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                client.snapshot(type).get(3, TimeUnit.SECONDS);
                assertEquals(
                        ResourceStatus.NACKED_WITH_LAST_GOOD,
                        metadata(client, type, "b").getStatus());
                assertEquals("1", metadata(client, type, "b").getVersion());
                assertEquals("2", metadata(client, type, "b").getRejectedVersion());
                assertEquals(reason, metadata(client, type, "b").getRejection());
                assertEquals("3", metadata(client, type, "a").getVersion());
                assertNull(metadata(client, type, "a").getRejectedVersion());

                server.send(type, "4", "only-invalid-a", invalidA);
                DiscoveryRequest nack =
                        server.await(r -> "only-invalid-a".equals(r.getResponseNonce()) && r.hasErrorDetail());
                assertEquals("3", nack.getVersionInfo());
                client.snapshot(type).get(3, TimeUnit.SECONDS);
                assertEquals("4", metadata(client, type, "a").getRejectedVersion());
                assertEquals("2", metadata(client, type, "b").getRejectedVersion());
                assertEquals(reason, metadata(client, type, "b").getRejection());

                server.send(type, "5", "unreadable-with-valid-a", a, StringValue.of("unreadable"));
                server.await(r -> "unreadable-with-valid-a".equals(r.getResponseNonce()) && r.hasErrorDetail());
                client.snapshot(type).get(3, TimeUnit.SECONDS);
                assertEquals(ResourceStatus.ACKED, metadata(client, type, "a").getStatus());
                assertNull(metadata(client, type, "a").getRejectedVersion());
                assertEquals("2", metadata(client, type, "b").getRejectedVersion());
                assertEquals("5", metadata(client, type, "c").getRejectedVersion());
                server.send(type, "6", "unreadable-with-invalid-a", invalidA, StringValue.of("unreadable"));
                server.await(r -> "unreadable-with-invalid-a".equals(r.getResponseNonce()) && r.hasErrorDetail());
                client.snapshot(type).get(3, TimeUnit.SECONDS);
                assertEquals("6", metadata(client, type, "a").getRejectedVersion());
                assertEquals("2", metadata(client, type, "b").getRejectedVersion());
                assertEquals("6", metadata(client, type, "c").getRejectedVersion());
                server.send(type, "7", "fixed-b", b);
                server.await(r -> "fixed-b".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                client.snapshot(type).get(3, TimeUnit.SECONDS);
                assertEquals("7", metadata(client, type, "b").getVersion());
                assertEquals(ResourceStatus.ACKED, metadata(client, type, "b").getStatus());
                assertNull(metadata(client, type, "b").getRejection());
                assertNull(metadata(client, type, "b").getRejectedVersion());
                assertEquals("6", metadata(client, type, "a").getRejectedVersion());
                assertEquals(
                        ResourceStatus.REQUESTED, metadata(client, type, "c").getStatus());
                assertNull(metadata(client, type, "c").getRejectedVersion());
            }
        }
    }

    @Test
    void serverRotationPreservesCachedResourceVersionsAndOriginsUntilEachUpdate() throws Exception {
        try (FakeAds primary = new FakeAds();
                FakeAds backup = new FakeAds()) {
            BootstrapInfo bootstrap = bootstrap(primary, backup);
            try (XdsClient client = new XdsClient(bootstrap)) {
                Watcher<RouteConfiguration> first = new Watcher<>();
                Watcher<RouteConfiguration> second = new Watcher<>();
                RouteConfiguration a =
                        RouteConfiguration.newBuilder().setName("a").build();
                RouteConfiguration b =
                        RouteConfiguration.newBuilder().setName("b").build();
                try (AutoCloseable one = client.watch(XdsResourceType.RDS, "a", first);
                        AutoCloseable two = client.watch(XdsResourceType.RDS, "b", second)) {
                    primary.await(r -> r.getResourceNamesCount() == 2);
                    primary.send(XdsResourceType.RDS, "primary-v1", "initial", a, b);
                    primary.await(r -> "initial".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                    assertEquals(a, first.updates.poll(3, TimeUnit.SECONDS));
                    assertEquals(b, second.updates.poll(3, TimeUnit.SECONDS));
                    long acceptedAt = metadata(client, XdsResourceType.RDS, "b").getAcceptedAt();
                    primary.current().onCompleted();
                    primary.await(r -> r.getResponseNonce().isEmpty() && "primary-v1".equals(r.getVersionInfo()));
                    primary.current().onCompleted();
                    primary.await(r -> r.getResponseNonce().isEmpty() && "primary-v1".equals(r.getVersionInfo()));
                    assertTrue(backup.requests.isEmpty(), "All requested values are cached");
                    try (AutoCloseable missing = client.watch(XdsResourceType.EDS, "pending", new Watcher<>())) {
                        DiscoveryRequest resubscribe = backup.await(
                                r -> XdsResourceType.RDS.getTypeUrl().equals(r.getTypeUrl())
                                        && r.getResourceNamesCount() == 2);
                        assertEquals("", resubscribe.getVersionInfo());
                        assertEquals("", resubscribe.getResponseNonce());
                    }
                    RouteConfiguration a2 = a.toBuilder()
                            .setValidateClusters(com.google.protobuf.BoolValue.of(true))
                            .build();
                    backup.send(XdsResourceType.RDS, "backup-v2", "only-a", a2);
                    backup.await(r -> "only-a".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                    assertEquals(a2, first.updates.poll(3, TimeUnit.SECONDS));
                    client.snapshot(XdsResourceType.RDS).get(3, TimeUnit.SECONDS);
                    assertEquals(
                            "backup-v2",
                            metadata(client, XdsResourceType.RDS, "a").getVersion());
                    assertEquals(
                            "primary-v1",
                            metadata(client, XdsResourceType.RDS, "b").getVersion());
                    assertEquals(
                            acceptedAt,
                            metadata(client, XdsResourceType.RDS, "b").getAcceptedAt());
                    assertSame(bootstrap.getServers().get(1), origin(client, XdsResourceType.RDS, "a"));
                    assertSame(bootstrap.getServers().get(0), origin(client, XdsResourceType.RDS, "b"));
                    assertNull(fetchTimer(client, XdsResourceType.RDS, "b"));
                    RouteConfiguration invalidB = b.toBuilder()
                            .addVirtualHosts(VirtualHost.newBuilder().setName("invalid"))
                            .build();
                    backup.send(XdsResourceType.RDS, "backup-v3", "invalid-b", invalidB);
                    backup.await(r -> "invalid-b".equals(r.getResponseNonce()) && r.hasErrorDetail());
                    client.snapshot(XdsResourceType.RDS).get(3, TimeUnit.SECONDS);
                    assertEquals(
                            "primary-v1",
                            metadata(client, XdsResourceType.RDS, "b").getVersion());
                    assertEquals(
                            "backup-v3",
                            metadata(client, XdsResourceType.RDS, "b").getRejectedVersion());
                    assertSame(bootstrap.getServers().get(0), origin(client, XdsResourceType.RDS, "b"));
                    backup.send(XdsResourceType.RDS, "backup-v4", "fixed-b", b);
                    backup.await(r -> "fixed-b".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                    client.snapshot(XdsResourceType.RDS).get(3, TimeUnit.SECONDS);
                    assertEquals(
                            "backup-v4",
                            metadata(client, XdsResourceType.RDS, "b").getVersion());
                    assertSame(bootstrap.getServers().get(1), origin(client, XdsResourceType.RDS, "b"));
                    assertNull(metadata(client, XdsResourceType.RDS, "b").getRejectedVersion());
                }
            }
        }
    }

    @Test
    void confirmedAbsenceSatisfiesTheCacheUntilANewSubscriptionNeedsFallback() throws Exception {
        try (FakeAds primary = new FakeAds();
                FakeAds backup = new FakeAds();
                XdsClient client = new XdsClient(bootstrap(primary, backup), Duration.ofMillis(350))) {
            Watcher<ClusterLoadAssignment> missing = new Watcher<>();
            try (AutoCloseable watch = client.watch(XdsResourceType.EDS, "gone", missing)) {
                primary.await(r -> r.getResourceNamesList().contains("gone"));
                assertNotNull(missing.absent.poll(3, TimeUnit.SECONDS));
                primary.current().onCompleted();
                primary.await(r -> r.getResourceNamesList().contains("gone"));
                assertTrue(backup.requests.isEmpty());
                try (AutoCloseable other = client.watch(XdsResourceType.EDS, "new", new Watcher<>())) {
                    DiscoveryRequest request =
                            backup.await(r -> r.getResourceNamesList().contains("new"));
                    assertTrue(request.getResourceNamesList().contains("gone"));
                    assertTrue(request.getResponseNonce().isEmpty());
                    assertTrue(request.getVersionInfo().isEmpty());
                    assertTrue(missing.errors.isEmpty());
                }
            }
        }
    }

    @Test
    void backupReportsConnectivityErrorsOnlyAfterItsPreResponseRetryFails() throws Exception {
        try (FakeAds primary = new FakeAds();
                FakeAds backup = new FakeAds();
                XdsClient client = new XdsClient(bootstrap(primary, backup))) {
            Watcher<ClusterLoadAssignment> watcher = new Watcher<>();
            try (AutoCloseable watch = client.watch(XdsResourceType.EDS, "a", watcher)) {
                primary.await(r -> r.getResourceNamesList().contains("a"));
                primary.current().onCompleted();
                backup.await(r -> r.getResourceNamesList().contains("a"));
                backup.send(XdsResourceType.EDS, "v1", "ready", endpointResource("a", 8000));
                backup.await(r -> "ready".equals(r.getResponseNonce()));
                assertEquals(endpointResource("a", 8000), watcher.updates.poll(3, TimeUnit.SECONDS));
                backup.current().onCompleted();
                backup.await(r -> r.getResponseNonce().isEmpty() && "v1".equals(r.getVersionInfo()));
                assertTrue(watcher.errors.isEmpty());
                backup.current().onCompleted();
                assertNotNull(watcher.errors.poll(3, TimeUnit.SECONDS));
                assertEquals(
                        endpointResource("a", 8000),
                        client.snapshot(XdsResourceType.EDS)
                                .get(3, TimeUnit.SECONDS)
                                .get("a"));
            }
        }
    }

    @Test
    void edsValidatesEffectiveWeightsAndPrimaryTransport() throws Exception {
        ClusterLoadAssignment.Builder assignment = endpointResource("blue", 8080).toBuilder();
        LocalityLbEndpoints.Builder first = assignment.getEndpointsBuilder(0);
        first.clearLoadBalancingWeight();
        LocalityLbEndpoints.Builder second = assignment
                .addEndpointsBuilder()
                .setLocality(Locality.newBuilder().setZone("b"))
                .setLoadBalancingWeight(UInt32Value.of(-2));
        assertEquals(assignment.build(), XdsResourceType.EDS.parse(Any.pack(assignment.build())));
        second.setLoadBalancingWeight(UInt32Value.of(-1));
        assertThrows(IOException.class, () -> XdsResourceType.EDS.parse(Any.pack(assignment.build())));
        first.setLoadBalancingWeight(UInt32Value.of(0));
        assertEquals(assignment.build(), XdsResourceType.EDS.parse(Any.pack(assignment.build())));
        first.setLoadBalancingWeight(UInt32Value.of(1));
        second.setPriority(1);
        Endpoint.Builder endpoint = first.getLbEndpointsBuilder(0).getEndpointBuilder();
        endpoint.addAdditionalAddressesBuilder()
                .getAddressBuilder()
                .getSocketAddressBuilder()
                .setAddress("2001:db8::1")
                .setPortValue(8080);
        assertEquals(assignment.build(), XdsResourceType.EDS.parse(Any.pack(assignment.build())));
        endpoint.getAddressBuilder().getSocketAddressBuilder().setProtocol(SocketAddress.Protocol.UDP);
        assertThrows(IOException.class, () -> XdsResourceType.EDS.parse(Any.pack(assignment.build())));
    }

    @Test
    void threeServersRecoverInPriorityOrderWhileAnotherDeliveryIsPending() throws Exception {
        try (FakeAds primary = new FakeAds();
                FakeAds middle = new FakeAds();
                FakeAds last = new FakeAds()) {
            BootstrapInfo config = bootstrap(primary, middle, last);
            try (XdsClient client = new XdsClient(config)) {
                CompletableFuture<Void> gate = new CompletableFuture<>();
                Watcher<ClusterLoadAssignment> watcher = new Watcher<ClusterLoadAssignment>() {
                    public void onChanged(ClusterLoadAssignment value) {
                        if (value.equals(endpointResource("a", 8000))) client.trackDiscoveryHandoff(gate);
                        super.onChanged(value);
                    }
                };
                try (AutoCloseable watch = client.watch(XdsResourceType.EDS, "a", watcher)) {
                    primary.await(r -> r.getResourceNamesList().contains("a"));
                    primary.current().onCompleted();
                    middle.await(r -> r.getResourceNamesList().contains("a"));
                    middle.current().onCompleted();
                    last.await(r -> r.getResourceNamesList().contains("a"));
                    last.send(XdsResourceType.EDS, "last", "last", endpointResource("a", 8000));
                    last.await(r -> "last".equals(r.getResponseNonce()));
                    assertEquals(endpointResource("a", 8000), watcher.updates.poll(3, TimeUnit.SECONDS));
                    primary.await(r -> r.getResourceNamesList().contains("a"));
                    middle.await(r -> r.getResourceNamesList().contains("a"));
                    try (AutoCloseable extra = client.watch(XdsResourceType.EDS, "new", new Watcher<>())) {
                        primary.await(r -> r.getResourceNamesList().contains("new"));
                        middle.await(r -> r.getResourceNamesList().contains("new"));
                        // This lower-priority frame is on the wire while its previous delivery holds the read credit.
                        last.send(XdsResourceType.EDS, "late", "late", endpointResource("a", 9999));
                        middle.send(XdsResourceType.EDS, "middle", "middle", endpointResource("a", 8001));
                        assertTrue(last.cancelled.await(3, TimeUnit.SECONDS));
                        assertTrue(watcher.updates.isEmpty());
                        gate.complete(null);
                        middle.await(r -> "middle".equals(r.getResponseNonce()));
                        assertEquals(endpointResource("a", 8001), watcher.updates.poll(3, TimeUnit.SECONDS));
                        assertSame(config.getServers().get(1), origin(client, XdsResourceType.EDS, "a"));
                        primary.send(XdsResourceType.EDS, "primary", "primary", endpointResource("a", 8002));
                        primary.await(r -> "primary".equals(r.getResponseNonce()));
                        assertEquals(endpointResource("a", 8002), watcher.updates.poll(3, TimeUnit.SECONDS));
                        assertSame(config.getServers().get(0), origin(client, XdsResourceType.EDS, "a"));
                        assertTrue(watcher.errors.isEmpty());
                    }
                } finally {
                    gate.complete(null);
                }
            }
        }
    }

    @Test
    void serverRotationRestartsUncachedNamedNackWhenBackupDoesNotReturnIt() throws Exception {
        try (FakeAds primary = new FakeAds();
                FakeAds backup = new FakeAds();
                XdsClient client = new XdsClient(bootstrap(primary, backup), Duration.ofMillis(1000))) {
            Watcher<ClusterLoadAssignment> rejected = new Watcher<>();
            try (AutoCloseable watch = client.watch(XdsResourceType.EDS, "missing", rejected)) {
                primary.await(r -> r.getResourceNamesList().contains("missing"));
                primary.send(
                        XdsResourceType.EDS,
                        "primary-v1",
                        "invalid",
                        ClusterLoadAssignment.newBuilder()
                                .setClusterName("missing")
                                .addEndpoints(LocalityLbEndpoints.newBuilder().setPriority(1))
                                .build());
                primary.await(r -> "invalid".equals(r.getResponseNonce()) && r.hasErrorDetail());
                assertNotNull(rejected.errors.poll(3, TimeUnit.SECONDS));
                assertNull(fetchTimer(client, XdsResourceType.EDS, "missing"));
                assertNull(
                        rejected.absent.poll(1200, TimeUnit.MILLISECONDS),
                        "The current stream's named NACK stops its timer");
                primary.current().onCompleted();
                primary.await(r -> r.getResponseNonce().isEmpty()
                        && r.getResourceNamesList().contains("missing"));
                primary.current().onCompleted();
                backup.await(r -> r.getResourceNamesList().contains("missing"));
                awaitFetchTimer(client, XdsResourceType.EDS, "missing");
                backup.send(XdsResourceType.EDS, "backup-v1", "empty");
                backup.await(r -> "empty".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                assertNull(rejected.absent.poll(300, TimeUnit.MILLISECONDS), "The new stream receives a full window");
                assertNotNull(rejected.absent.poll(3, TimeUnit.SECONDS));
                client.snapshot(XdsResourceType.EDS).get(3, TimeUnit.SECONDS);
                assertEquals(
                        ResourceStatus.ABSENT,
                        metadata(client, XdsResourceType.EDS, "missing").getStatus());
                assertNull(metadata(client, XdsResourceType.EDS, "missing").getRejectedVersion());
                assertNull(metadata(client, XdsResourceType.EDS, "missing").getRejection());
            }
        }
    }

    @Test
    void longUnicodeNamesProduceBoundedUtf8NackAndDoNotBreakSubsequentUpdates() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            // Supplementary CJK characters require four UTF-8 bytes and must not be split at the budget boundary.
            StringBuilder nameBuilder = new StringBuilder(500_000);
            for (int i = 0; i < 250_000; i++) nameBuilder.appendCodePoint(0x20000);
            String longName = nameBuilder.toString();
            String watched = longName + "-watched";
            Watcher<Cluster> watcher = new Watcher<>();
            try (AutoCloseable watch = client.watch(XdsResourceType.CDS, watched, watcher, XdsLoadBalance::validate)) {
                server.await(r -> r.getResourceNamesList().contains(watched));
                List<Message> invalid = new ArrayList<>();
                invalid.add(Cluster.newBuilder().setName(watched).build());
                for (int i = 0; i < 9; i++) {
                    invalid.add(Cluster.newBuilder().setName(longName + "-" + i).build());
                }
                server.send(XdsResourceType.CDS, "1", "long-invalid", invalid.toArray(new Message[0]));
                DiscoveryRequest nack =
                        server.await(r -> "long-invalid".equals(r.getResponseNonce()) && r.hasErrorDetail());
                String description = nack.getErrorDetail().getMessage();
                int descriptionBytes = description.getBytes(StandardCharsets.UTF_8).length;
                assertTrue(descriptionBytes <= 4096);
                assertTrue(descriptionBytes > 4000, "Multiple truncated names still exercise the final wire budget");
                assertEquals(
                        description, new String(description.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
                assertTrue(description.contains(longName.substring(0, 256) + "..."));
                assertFalse(description.contains(watched));
                assertEquals(
                        Collections.singletonList(watched),
                        nack.getResourceNamesList(),
                        "Subscription names remain exact");
                assertNotNull(watcher.errors.poll(3, TimeUnit.SECONDS));
                assertEquals(
                        ResourceStatus.NACKED_WITHOUT_RESOURCE,
                        metadata(client, XdsResourceType.CDS, watched).getStatus());
                Cluster valid = clusterResource(watched);
                server.send(XdsResourceType.CDS, "2", "recovered", valid);
                server.await(r -> "recovered".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                assertEquals(valid, watcher.updates.poll(3, TimeUnit.SECONDS));
                client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
                assertEquals(
                        ResourceStatus.ACKED,
                        metadata(client, XdsResourceType.CDS, watched).getStatus());
                assertNull(metadata(client, XdsResourceType.CDS, watched).getRejectedVersion());
                assertEquals(1, server.streams.get(), "The bounded NACK does not terminate the ADS stream");
            }
        }
    }

    @Test
    void cancelAndCloseCancelTimersAndTerminateTheStateExecutor() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"), Duration.ofSeconds(5))) {
            Watcher<Listener> removed = new Watcher<>();
            try (AutoCloseable watch = client.watch(XdsResourceType.LDS, "removed", removed)) {
                server.await(r -> r.getResourceNamesList().contains("removed"));
                ScheduledFuture<?> timer = awaitFetchTimer(client, XdsResourceType.LDS, "removed");
                watch.close();
                client.snapshot(XdsResourceType.LDS).get(3, TimeUnit.SECONDS);
                assertTrue(timer.isCancelled());
                assertTrue(client.getResourceMetadata().isEmpty());
                assertEquals("IDLE", client.getConnectionState());
            }
            Watcher<Listener> closing = new Watcher<>();
            try (AutoCloseable watch = client.watch(XdsResourceType.LDS, "closing", closing)) {
                server.await(r -> r.getResourceNamesList().contains("closing"));
                ScheduledFuture<?> timer = awaitFetchTimer(client, XdsResourceType.LDS, "closing");
                ScheduledExecutorService executor = stateExecutor(client);
                client.close();
                assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS), "Shutdown must not retain delayed timers");
                assertTrue(timer.isCancelled());
                assertEquals("CLOSED", client.getConnectionState());
                assertTrue(client.getResourceMetadata().isEmpty());
                assertTrue(removed.absent.isEmpty());
                assertTrue(closing.absent.isEmpty());
                assertThrows(IllegalStateException.class, () -> client.watch(XdsResourceType.LDS, "late", closing));
            }
        }
    }

    @Test
    void changingEdsServiceInPlaceRetainsOnlyThePublishedAssignmentWhileResolving() throws Exception {
        Cluster a = clusterResource("a");
        try (GraphAds f = new GraphAds(a, endpointResource("a", 8080))) {
            Snapshot original = f.graph.getSnapshot();
            for (String name : new String[] {"b", "c"}) {
                Cluster next = a.toBuilder()
                        .setEdsClusterConfig(a.getEdsClusterConfig().toBuilder().setServiceName(name))
                        .build();
                f.server.send(XdsResourceType.CDS, name, name, next);
                DiscoveryRequest pending =
                        f.server.await(r -> XdsResourceType.EDS.getTypeUrl().equals(r.getTypeUrl())
                                && r.getResourceNamesList().contains(name));
                assertTrue(pending.getResourceNamesList().contains("a"));
                assertEquals(2, pending.getResourceNamesCount());
                assertSame(original, f.graph.getSnapshot());
                assertEquals("1", original.getResourceVersion(XdsResourceType.CDS, "a"));
            }
            f.server.send(XdsResourceType.EDS, "late", "late", endpointResource("b", 8081));
            f.ack("late", false);
            f.server.send(XdsResourceType.EDS, "empty", "empty", endpointResource("a"));
            Snapshot empty = await(f.snapshots, s -> "empty".equals(s.getResourceVersion(XdsResourceType.EDS, "a")));
            assertEquals("1", empty.getResourceVersion(XdsResourceType.CDS, "a"));
            assertTrue(empty.getEndpoints().get("a").getEndpointsList().stream()
                    .allMatch(l -> l.getLbEndpointsCount() == 0));
            f.server.send(XdsResourceType.EDS, "ready", "ready", endpointResource("c", 8082));
            Snapshot ready = await(f.snapshots, s -> s.getEndpoints().containsKey("c"));
            assertEquals(Collections.singleton("c"), ready.getEndpoints().keySet());
            assertEquals("c", ready.getResourceVersion(XdsResourceType.CDS, "a"));
            f.server.await(r -> XdsResourceType.EDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().equals(Collections.singletonList("c")));
        }
    }

    @Test
    void namedRejectionOfReplacementEdsRetiresOldServiceAndRecovers() throws Exception {
        Cluster a = clusterResource("a");
        try (GraphAds f = new GraphAds(a, endpointResource("a", 8080))) {
            Cluster next = a.toBuilder()
                    .setEdsClusterConfig(a.getEdsClusterConfig().toBuilder().setServiceName("b"))
                    .build();
            f.server.send(XdsResourceType.CDS, "2", "rename", next);
            f.server.await(r -> r.getResourceNamesList().contains("b"));
            f.server.send(XdsResourceType.EDS, "bad", "bad", endpointResource("b", 0));
            f.ack("bad", true);
            Snapshot rejected =
                    await(f.snapshots, s -> next.equals(s.getClusters().get("a")));
            assertFalse(rejected.isReady());
            assertTrue(rejected.getEndpoints().isEmpty());
            assertNull(f.graph.getWaitingFor());
            f.server.await(r -> XdsResourceType.EDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().equals(Collections.singletonList("b")));
            f.server.send(XdsResourceType.EDS, "3", "ready", endpointResource("b", 8081));
            Snapshot ready = await(f.snapshots, Snapshot::isReady);
            assertEquals(Collections.singleton("b"), ready.getEndpoints().keySet());
        }
    }

    @Test
    void simultaneousPolicyAndServiceChangeCannotReuseOldAssignment() throws Exception {
        Cluster a = clusterResource("a");
        try (GraphAds f = new GraphAds(a, endpointResource("a", 8080))) {
            Cluster next = a.toBuilder()
                    .setEdsClusterConfig(a.getEdsClusterConfig().toBuilder().setServiceName("b"))
                    .setLbPolicy(Cluster.LbPolicy.LEAST_REQUEST)
                    .build();
            f.server.send(XdsResourceType.CDS, "2", "changed", next);
            Snapshot pending =
                    await(f.snapshots, s -> next.equals(s.getClusters().get("a")));
            assertTrue(pending.getEndpoints().isEmpty());
            f.server.await(r -> XdsResourceType.EDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().equals(Collections.singletonList("b")));
            f.server.send(XdsResourceType.EDS, "3", "ready", endpointResource("b", 8081));
            await(f.snapshots, s -> s.getEndpoints().containsKey("b"));
        }
    }

    @Test
    void routeSwitchKeepsThePublishedPathUntilItsOwnDependenciesResolve() throws Exception {
        try (GraphAds f = new GraphAds(clusterResource("a"), endpointResource("a", 8080))) {
            Snapshot original = f.graph.getSnapshot();
            f.server.send(XdsResourceType.LDS, "2", "new-rds-name", listenerResource(f.target.authority()));
            f.server.await(r -> XdsResourceType.RDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().contains("route"));
            // The server can receive the subscription before the graph callback publishes its pending dependency.
            Awaitility.await()
                    .pollDelay(Duration.ZERO)
                    .pollInterval(Duration.ofMillis(5))
                    .atMost(Duration.ofSeconds(3))
                    .untilAsserted(() -> assertEquals("RDS", f.graph.getWaitingFor()));
            assertSame(original, f.graph.getSnapshot(), "An unresolved RDS reference must not withdraw A");
            assertTrue(f.graph.getCandidateGeneration() > original.getRouteGeneration());
            RouteConfiguration route = RouteConfiguration.newBuilder()
                    .setName("route")
                    .addVirtualHosts(virtualHost("*", "unrelated"))
                    .addVirtualHosts(virtualHost(f.target.authority(), "b"))
                    .build();
            f.server.send(XdsResourceType.RDS, "3", "select-b", route);
            DiscoveryRequest subscriptions =
                    f.server.await(r -> XdsResourceType.CDS.getTypeUrl().equals(r.getTypeUrl())
                            && r.getResourceNamesList().contains("b"));
            assertEquals(2, subscriptions.getResourceNamesCount());
            assertTrue(subscriptions.getResourceNamesList().contains("a"));
            assertFalse(subscriptions.getResourceNamesList().contains("unrelated"));
            assertSame(original, f.graph.getSnapshot());
            f.server.send(XdsResourceType.CDS, "4", "pending-b", clusterResource("a"), clusterResource("b"));
            f.server.await(r -> XdsResourceType.EDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().contains("b"));
            Snapshot pending = f.graph.getSnapshot();
            assertTrue(pending.isReady());
            assertEquals(Collections.singleton("a"), pending.getClusters().keySet());
            assertEquals("graph-lds", pending.getResourceVersion(XdsResourceType.LDS, f.target.authority()));
            assertNull(pending.getResourceVersion(XdsResourceType.RDS, "route"));
            assertNull(pending.getResourceVersion(XdsResourceType.CDS, "b"));
            try (XdsResourceGraph.ClusterLease lease = pending.retainCluster(current -> "a")) {
                assertEquals("a", lease.getCluster());
                assertThrows(IllegalArgumentException.class, () -> pending.retainCluster(current -> "b"));
            }
            f.server.send(
                    XdsResourceType.RDS,
                    "5",
                    "select-c",
                    route.toBuilder()
                            .setVirtualHosts(1, virtualHost(f.target.authority(), "c"))
                            .build());
            f.server.await(r -> XdsResourceType.CDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().contains("c")
                    && !r.getResourceNamesList().contains("b"));
            f.server.send(XdsResourceType.EDS, "6", "late-b", endpointResource("b", 8081));
            f.ack("late-b", false);
            f.server.send(XdsResourceType.CDS, "7", "pending-c", clusterResource("a"), clusterResource("c"));
            f.server.await(r -> XdsResourceType.EDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().contains("c"));
            assertEquals(
                    Collections.singleton("a"),
                    f.graph.getSnapshot().getClusters().keySet());
            f.server.send(XdsResourceType.EDS, "8", "ready-c", endpointResource("c", 8082));
            Snapshot ready =
                    await(f.snapshots, s -> s.isReady() && s.getClusters().containsKey("c"));
            assertEquals(Collections.singleton("c"), ready.getEndpoints().keySet());
            assertEquals("5", ready.getResourceVersion(XdsResourceType.RDS, "route"));
            assertEquals("8", ready.getResourceVersion(XdsResourceType.EDS, "c"));
            assertEquals(f.graph.getCandidateGeneration(), ready.getRouteGeneration());
            assertNull(f.graph.getWaitingFor());
            assertFalse(f.graph.inspectResourceNames().contains(XdsResourceType.CDS.getTypeUrl() + ":a"));
            assertFalse(f.graph.inspectResourceNames().contains(XdsResourceType.EDS.getTypeUrl() + ":b"));
            assertTrue(f.errors.isEmpty());
        }
    }

    @Test
    void namedRejectionCompletesTheGraphWithoutReroutingTheFailedBranch() throws Exception {
        try (GraphAds f = new GraphAds(clusterResource("a"), endpointResource("a", 8080))) {
            RouteConfiguration route = RouteConfiguration.newBuilder()
                    .setName("weighted")
                    .addVirtualHosts(VirtualHost.newBuilder()
                            .setName("echo")
                            .addDomains("*")
                            .addRoutes(Route.newBuilder()
                                    .setMatch(RouteMatch.newBuilder().setPrefix("/"))
                                    .setRoute(RouteAction.newBuilder()
                                            .setWeightedClusters(WeightedCluster.newBuilder()
                                                    .addClusters(weight("a", 95))
                                                    .addClusters(weight("b", 5))))))
                    .build();
            Listener next = Listener.newBuilder()
                    .setName(f.target.authority())
                    .setApiListener(ApiListener.newBuilder()
                            .setApiListener(Any.pack(HttpConnectionManager.newBuilder()
                                    .setRouteConfig(route)
                                    .build())))
                    .build();
            f.server.send(XdsResourceType.LDS, "2", "weighted", next);
            f.server.await(r -> r.getResourceNamesList().contains("b"));
            f.server.send(
                    XdsResourceType.CDS,
                    "3",
                    "bad-b",
                    clusterResource("a"),
                    clusterResource("b").toBuilder()
                            .setLbPolicy(Cluster.LbPolicy.MAGLEV)
                            .build());
            f.ack("bad-b", true);
            Snapshot failed = await(f.snapshots, s -> s.getRoutes().containsKey("weighted"));
            assertNull(f.graph.getWaitingFor());
            assertFalse(failed.isReady());
            assertTrue(failed.getEndpoints().containsKey("a"));
            assertFalse(failed.getClusters().containsKey("b"));
            try (XdsResourceGraph.ClusterLease selected = failed.retainCluster(s -> "b")) {
                assertEquals("b", selected.getCluster());
                assertNull(selected.getSnapshot().getClusters().get(selected.getCluster()));
            }
            f.server.send(XdsResourceType.CDS, "4", "fix-b", clusterResource("a"), clusterResource("b"));
            f.server.await(r -> XdsResourceType.EDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().contains("b"));
            f.server.send(XdsResourceType.EDS, "5", "ready-b", endpointResource("b", 8081));
            Snapshot recovered =
                    await(f.snapshots, s -> s.isReady() && s.getEndpoints().containsKey("b"));
            assertEquals(failed.getRouteGeneration(), recovered.getRouteGeneration());
            assertTrue(f.graph.getRetainedClusters().isEmpty());
        }
    }

    @Test
    void emptyEndpointsAndCdsRevocationTakeEffectWhileReplacementIsPending() throws Exception {
        try (GraphAds f = new GraphAds(clusterResource("a"), endpointResource("a", 8080))) {
            f.sendRoute("b", "new-lds");
            f.server.await(r -> XdsResourceType.CDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().contains("b"));
            ClusterLoadAssignment empty =
                    ClusterLoadAssignment.newBuilder().setClusterName("a").build();
            f.server.send(XdsResourceType.EDS, "2", "empty-a", empty);
            await(f.snapshots, s -> empty.equals(s.getEndpoints().get("a")));
            f.server.send(XdsResourceType.CDS, "3", "withdraw-a", clusterResource("b"));
            Snapshot withdrawn = await(f.snapshots, s -> !s.getClusters().containsKey("a"));
            assertFalse(withdrawn.isReady());
            assertTrue(withdrawn.getEndpoints().isEmpty());
            assertFalse(withdrawn.getClusters().containsKey("b"));
            f.server.send(XdsResourceType.EDS, "4", "ready-b", endpointResource("b", 9090));
            await(f.snapshots, s -> s.isReady() && s.getEndpoints().containsKey("b"));
        }
    }

    private static VirtualHost virtualHost(String domain, String cluster) {
        return VirtualHost.newBuilder()
                .setName(cluster)
                .addDomains(domain)
                .addRoutes(Route.newBuilder()
                        .setMatch(RouteMatch.newBuilder().setPrefix("/"))
                        .setRoute(RouteAction.newBuilder().setCluster(cluster)))
                .build();
    }

    @Test
    void dependencyGraphWaitsForBothWeightedClustersAndReleasesUnusedSubscriptions() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            BlockingQueue<Snapshot> snapshots = new LinkedBlockingQueue<>();
            BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
            DiscoveryTarget target = new DiscoveryTarget("echo.test.svc.cluster.local", 7070, "tri");
            try (XdsResourceGraph graph =
                    new XdsResourceGraph(client, server.bootstrap("node"), target, snapshots::add, errors::add)) {
                server.await(r -> r.getResourceNamesList().contains(target.authority()));
                RouteConfiguration route = RouteConfiguration.newBuilder()
                        .setName("route")
                        .addVirtualHosts(VirtualHost.newBuilder()
                                .setName("echo")
                                .addDomains("*")
                                .addRoutes(Route.newBuilder()
                                        .setMatch(RouteMatch.newBuilder().setPrefix("/"))
                                        .setRoute(RouteAction.newBuilder()
                                                .setWeightedClusters(WeightedCluster.newBuilder()
                                                        .addClusters(weight("c1", 20))
                                                        .addClusters(weight("c2", 80))))))
                        .build();
                HttpConnectionManager hcm =
                        HttpConnectionManager.newBuilder().setRouteConfig(route).build();
                server.send(
                        XdsResourceType.LDS,
                        "1",
                        "lds",
                        Listener.newBuilder()
                                .setName(target.authority())
                                .setApiListener(ApiListener.newBuilder().setApiListener(Any.pack(hcm)))
                                .build());
                server.await(
                        r -> XdsResourceType.CDS.getTypeUrl().equals(r.getTypeUrl()) && r.getResourceNamesCount() == 2);
                Cluster c1 = clusterResource("c1");
                Cluster c2 = clusterResource("c2");
                server.send(XdsResourceType.CDS, "1", "cds", c1, c2);
                server.await(
                        r -> XdsResourceType.EDS.getTypeUrl().equals(r.getTypeUrl()) && r.getResourceNamesCount() == 2);
                server.send(
                        XdsResourceType.EDS,
                        "1",
                        "eds-one",
                        ClusterLoadAssignment.newBuilder().setClusterName("c1").build());
                server.await(r -> "eds-one".equals(r.getResponseNonce()));
                // The wire cache advances, but no invocation may select a partially resolved weighted route.
                assertEquals(
                        Collections.singleton("c1"),
                        client.snapshot(XdsResourceType.EDS)
                                .get(3, TimeUnit.SECONDS)
                                .keySet());
                ((ExecutorService) field(client, "callbacks")).submit(() -> {}).get(3, TimeUnit.SECONDS);
                assertFalse(graph.getSnapshot().isReady());
                assertTrue(graph.getSnapshot().getRoutes().isEmpty());
                assertTrue(snapshots.stream().noneMatch(s -> s.getEndpoints().containsKey("c1")));
                server.send(
                        XdsResourceType.EDS,
                        "2",
                        "eds-two",
                        ClusterLoadAssignment.newBuilder().setClusterName("c2").build());
                Snapshot ready = await(snapshots, Snapshot::isReady);
                assertEquals(2, ready.getEndpoints().size());
                server.send(XdsResourceType.CDS, "2", "remove-c1", c2);
                server.await(r -> XdsResourceType.EDS.getTypeUrl().equals(r.getTypeUrl())
                        && r.getResourceNamesCount() == 1
                        && r.getResourceNames(0).equals("c2"));
                Snapshot removed = await(
                        snapshots,
                        snapshot -> snapshot.getClusters().keySet().equals(Collections.singleton("c2"))
                                && snapshot.getEndpoints().keySet().equals(Collections.singleton("c2")));
                assertFalse(removed.isReady());
                assertTrue(errors.isEmpty());
            }
        }
    }

    @Test
    void acceptedRingCdsNacksDuplicateEdsBeforeItsGraphCallbackAndKeepsAdjacentLastGood() throws Exception {
        Cluster rr = clusterResource("cluster");
        Cluster ring = rr.toBuilder().setLbPolicy(Cluster.LbPolicy.RING_HASH).build();
        ClusterLoadAssignment initial = endpointResource("cluster", 8080);
        ClusterLoadAssignment duplicate = endpointResource("cluster", 8080, 8080);
        ClusterLoadAssignment next = endpointResource("cluster", 8081);
        try (GraphAds fixture = new GraphAds(rr, initial)) {
            try (CallbackPause ignored = new CallbackPause(fixture.client, 3)) {
                fixture.server.send(XdsResourceType.CDS, "2", "ring-before-callback", ring);
                fixture.ack("ring-before-callback", false);
                assertEquals(rr, fixture.graph.getSnapshot().getClusters().get("cluster"));
                assertEquals(
                        ring,
                        fixture.client.acceptedResources(XdsResourceType.CDS).get("cluster"));

                fixture.server.send(XdsResourceType.EDS, "2", "duplicate-after-ring", duplicate);
                DiscoveryRequest nack = fixture.ack("duplicate-after-ring", true);
                assertEquals("1", nack.getVersionInfo());
                assertTrue(nack.getErrorDetail().getMessage().contains("duplicate EDS socket"));
                assertEquals(
                        initial,
                        fixture.client.acceptedResources(XdsResourceType.EDS).get("cluster"));
                assertEquals(
                        ResourceStatus.NACKED_WITH_LAST_GOOD,
                        metadata(fixture.client, XdsResourceType.EDS, "cluster").getStatus());

                fixture.server.send(XdsResourceType.EDS, "3", "adjacent-valid", next);
                fixture.ack("adjacent-valid", false);
                fixture.server.send(XdsResourceType.EDS, "4", "adjacent-invalid", duplicate);
                assertEquals("3", fixture.ack("adjacent-invalid", true).getVersionInfo());
                assertEquals(
                        next,
                        fixture.client.acceptedResources(XdsResourceType.EDS).get("cluster"));
                assertEquals(
                        "3",
                        metadata(fixture.client, XdsResourceType.EDS, "cluster").getVersion());
                assertEquals(
                        "4",
                        metadata(fixture.client, XdsResourceType.EDS, "cluster").getRejectedVersion());
                assertEquals(initial, fixture.graph.getSnapshot().getEndpoints().get("cluster"));
            }
            Snapshot published =
                    await(fixture.snapshots, s -> next.equals(s.getEndpoints().get("cluster")));
            assertEquals(ring, published.getClusters().get("cluster"));
            assertTrue(published.isReady());
            assertEquals(2, fixture.errors.size());
            assertTrue(
                    fixture.snapshots.stream()
                            .noneMatch(s -> duplicate.equals(s.getEndpoints().get("cluster"))),
                    "The rejected EDS must never be published as a ring snapshot");
        }
    }

    @Test
    void acceptedRoundRobinCdsAllowsDuplicateEdsAndNextRingCdsUsesCommittedEdsBeforeCallbacks() throws Exception {
        Cluster rr = clusterResource("cluster");
        Cluster ring = rr.toBuilder().setLbPolicy(Cluster.LbPolicy.RING_HASH).build();
        ClusterLoadAssignment initial = endpointResource("cluster", 8080);
        ClusterLoadAssignment duplicate = endpointResource("cluster", 8080, 8080);
        try (GraphAds fixture = new GraphAds(ring, initial)) {
            try (CallbackPause ignored = new CallbackPause(fixture.client, 2)) {
                fixture.server.send(XdsResourceType.CDS, "2", "rr-before-callback", rr);
                fixture.ack("rr-before-callback", false);
                assertEquals(ring, fixture.graph.getSnapshot().getClusters().get("cluster"));
                fixture.server.send(XdsResourceType.EDS, "2", "duplicate-under-rr", duplicate);
                fixture.ack("duplicate-under-rr", false);
                assertEquals(initial, fixture.graph.getSnapshot().getEndpoints().get("cluster"));
                assertEquals(
                        duplicate,
                        fixture.client.acceptedResources(XdsResourceType.EDS).get("cluster"));
                fixture.server.send(XdsResourceType.CDS, "3", "ring-against-committed-eds", ring);
                assertEquals(
                        "2", fixture.ack("ring-against-committed-eds", true).getVersionInfo());
                assertEquals(
                        rr,
                        fixture.client.acceptedResources(XdsResourceType.CDS).get("cluster"));
                assertEquals(
                        ResourceStatus.NACKED_WITH_LAST_GOOD,
                        metadata(fixture.client, XdsResourceType.CDS, "cluster").getStatus());
                assertEquals(
                        "2",
                        metadata(fixture.client, XdsResourceType.CDS, "cluster").getVersion());
            }
            Snapshot published = await(
                    fixture.snapshots, s -> duplicate.equals(s.getEndpoints().get("cluster")));
            assertEquals(rr, published.getClusters().get("cluster"));
            assertEquals(1, fixture.errors.size());
        }
    }

    @Test
    void laterCdsValidatorNackCannotPublishCandidatePolicyIntoEdsValidationContext() throws Exception {
        Cluster rr = clusterResource("cluster");
        Cluster ring = rr.toBuilder().setLbPolicy(Cluster.LbPolicy.RING_HASH).build();
        ClusterLoadAssignment duplicate = endpointResource("cluster", 8080, 8080);
        for (boolean initiallyRing : new boolean[] {false, true}) {
            Cluster initial = initiallyRing ? ring : rr;
            Cluster candidate = initiallyRing ? rr : ring;
            try (GraphAds fixture = new GraphAds(initial, endpointResource("cluster", 8080));
                    AutoCloseable laterValidator =
                            fixture.client.watch(XdsResourceType.CDS, "cluster", new Watcher<>(), resource -> {
                                if (resource.equals(candidate))
                                    throw new IllegalArgumentException("late CDS rejection");
                            });
                    CallbackPause ignored = new CallbackPause(fixture.client, 1)) {
                fixture.client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
                fixture.server.send(XdsResourceType.CDS, "2", "later-validator-nack", candidate);
                DiscoveryRequest rejected = fixture.ack("later-validator-nack", true);
                assertTrue(
                        rejected.getErrorDetail().getMessage().contains("late CDS rejection"),
                        "The graph validator accepts the candidate; a later subscriber rejects it");
                assertEquals("1", rejected.getVersionInfo());
                assertEquals(
                        initial,
                        fixture.client.acceptedResources(XdsResourceType.CDS).get("cluster"));
                fixture.server.send(XdsResourceType.EDS, "2", "eds-after-cds-nack", duplicate);
                fixture.ack("eds-after-cds-nack", initiallyRing);
                assertEquals(initial, fixture.graph.getSnapshot().getClusters().get("cluster"));
                assertEquals(
                        initiallyRing ? endpointResource("cluster", 8080) : duplicate,
                        fixture.client.acceptedResources(XdsResourceType.EDS).get("cluster"));
            }
        }
    }

    @Test
    void unrelatedDiagnosticRingClusterDoesNotImposeItsPolicyOnRoundRobinGraph() throws Exception {
        Cluster rr = clusterResource("cluster");
        Cluster unrelated = clusterResource("unrelated").toBuilder()
                .setLbPolicy(Cluster.LbPolicy.RING_HASH)
                .setEdsClusterConfig(Cluster.EdsClusterConfig.newBuilder()
                        .setEdsConfig(ads())
                        .setServiceName("cluster"))
                .build();
        ClusterLoadAssignment duplicate = endpointResource("cluster", 8080, 8080);
        try (GraphAds fixture = new GraphAds(rr, endpointResource("cluster", 8080));
                AutoCloseable diagnostic = fixture.client.watch(XdsResourceType.CDS, "unrelated", new Watcher<>())) {
            fixture.client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
            fixture.server.send(XdsResourceType.CDS, "2", "unrelated-ring", rr, unrelated);
            fixture.ack("unrelated-ring", false);
            fixture.server.send(XdsResourceType.EDS, "2", "unrelated-ring-eds", duplicate);
            fixture.ack("unrelated-ring-eds", false);
            await(fixture.snapshots, s -> duplicate.equals(s.getEndpoints().get("cluster")));
            assertTrue(fixture.errors.isEmpty());
        }
    }

    @Test
    void retainedRingClusterStillValidatesSharedEdsUntilItsLeaseIsReleased() throws Exception {
        Cluster ring = clusterResource("cluster").toBuilder()
                .setLbPolicy(Cluster.LbPolicy.RING_HASH)
                .build();
        Cluster rr = clusterResource("other").toBuilder()
                .setEdsClusterConfig(Cluster.EdsClusterConfig.newBuilder()
                        .setEdsConfig(ads())
                        .setServiceName("cluster"))
                .build();
        ClusterLoadAssignment duplicate = endpointResource("cluster", 8080, 8080);
        try (GraphAds fixture = new GraphAds(ring, endpointResource("cluster", 8080));
                XdsResourceGraph.ClusterLease retained =
                        fixture.graph.getSnapshot().retainCluster(s -> "cluster");
                AutoCloseable diagnostic = fixture.client.watch(XdsResourceType.CDS, "cluster", new Watcher<>())) {
            fixture.sendRoute("other", "route-away");
            fixture.server.await(r -> XdsResourceType.CDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().contains("other"));
            fixture.server.send(XdsResourceType.CDS, "2", "retained-ring-and-rr", ring, rr);
            fixture.ack("retained-ring-and-rr", false);
            await(fixture.snapshots, s -> s.getClusters().containsKey("other") && s.isReady());
            assertEquals(Collections.singletonMap("cluster", 1), fixture.graph.getRetainedClusters());
            fixture.server.send(XdsResourceType.EDS, "2", "retained-ring-eds", duplicate);
            fixture.ack("retained-ring-eds", true);
            retained.close();
            fixture.client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
            assertTrue(fixture.graph.getRetainedClusters().isEmpty());
            assertEquals(
                    ring,
                    fixture.client.acceptedResources(XdsResourceType.CDS).get("cluster"),
                    "An independent diagnostic keeps the ring resource accepted, but not retained by this graph");
            fixture.server.send(XdsResourceType.EDS, "3", "released-ring-eds", duplicate);
            fixture.ack("released-ring-eds", false);
            Snapshot published = await(
                    fixture.snapshots, s -> duplicate.equals(s.getEndpoints().get("cluster")));
            assertEquals(Collections.singleton("other"), published.getClusters().keySet());
            assertEquals(1, fixture.errors.size());
        }
    }

    @Test
    void binaryGraphDoesNotApplyTripleRingEndpointValidation() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            DiscoveryTarget target = new DiscoveryTarget("echo.test.svc.cluster.local", 7071, "dubbo");
            BlockingQueue<Snapshot> snapshots = new LinkedBlockingQueue<>();
            BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
            try (XdsResourceGraph graph =
                    new XdsResourceGraph(client, server.bootstrap("node"), target, snapshots::add, errors::add)) {
                server.await(r -> r.getResourceNamesList().contains(target.defaultCluster()));
                Cluster ring = clusterResource(target.defaultCluster()).toBuilder()
                        .setLbPolicy(Cluster.LbPolicy.RING_HASH)
                        .build();
                server.send(XdsResourceType.CDS, "1", "binary-ring", ring);
                server.await(r -> XdsResourceType.EDS.getTypeUrl().equals(r.getTypeUrl())
                        && r.getResourceNamesList().contains(target.defaultCluster()));
                ClusterLoadAssignment duplicate = endpointResource(target.defaultCluster(), 20880, 20880);
                server.send(XdsResourceType.EDS, "1", "binary-eds", duplicate);
                server.await(r -> "binary-eds".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                assertEquals(
                        duplicate,
                        await(snapshots, Snapshot::isReady).getEndpoints().get(target.defaultCluster()));
                assertTrue(errors.isEmpty());
            }
        }
    }

    @Test
    void committedResourceViewIsImmutableAndTracksReplayDeletionCancellationAndClose() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            Cluster initial = clusterResource("cluster");
            Cluster ring =
                    initial.toBuilder().setLbPolicy(Cluster.LbPolicy.RING_HASH).build();
            try (AutoCloseable first = client.watch(XdsResourceType.CDS, "cluster", new Watcher<>());
                    CallbackPause ignored = new CallbackPause(client, 4)) {
                server.await(r -> r.getResourceNamesList().contains("cluster"));
                server.send(XdsResourceType.CDS, "1", "view-initial", initial);
                server.await(r -> "view-initial".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                Map<String, Cluster> old = client.acceptedResources(XdsResourceType.CDS);
                assertEquals(initial, old.get("cluster"));
                assertThrows(UnsupportedOperationException.class, () -> old.clear());
                try (AutoCloseable replay = client.watch(XdsResourceType.CDS, "cluster", new Watcher<>(), resource -> {
                    throw new IllegalArgumentException("strict replay rejection");
                })) {
                    client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
                    assertEquals(
                            initial,
                            client.acceptedResources(XdsResourceType.CDS).get("cluster"));
                }
                client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
                // Duplicate names invalidate a candidate even after all of its validators succeeded.
                server.send(XdsResourceType.CDS, "2", "view-duplicate-name", ring, ring);
                server.await(r -> "view-duplicate-name".equals(r.getResponseNonce()) && r.hasErrorDetail());
                assertEquals(
                        initial, client.acceptedResources(XdsResourceType.CDS).get("cluster"));
                server.send(XdsResourceType.CDS, "3", "view-updated", ring);
                server.await(r -> "view-updated".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                assertEquals(initial, old.get("cluster"), "Previously returned views are immutable snapshots");
                assertEquals(ring, client.acceptedResources(XdsResourceType.CDS).get("cluster"));
                server.send(XdsResourceType.CDS, "4", "view-deleted");
                server.await(r -> "view-deleted".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                assertTrue(client.acceptedResources(XdsResourceType.CDS).isEmpty());
                server.send(XdsResourceType.CDS, "5", "view-restored", initial);
                server.await(r -> "view-restored".equals(r.getResponseNonce()) && !r.hasErrorDetail());
            }
            client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
            assertTrue(
                    client.acceptedResources(XdsResourceType.CDS).isEmpty(),
                    "Last watch cancellation retires the view");
            try (AutoCloseable closing = client.watch(XdsResourceType.CDS, "cluster", new Watcher<>())) {
                server.await(r -> r.getResourceNamesList().contains("cluster"));
                server.send(XdsResourceType.CDS, "6", "view-before-close", ring);
                server.await(r -> "view-before-close".equals(r.getResponseNonce()) && !r.hasErrorDetail());
                assertEquals(ring, client.acceptedResources(XdsResourceType.CDS).get("cluster"));
                client.close();
                assertTrue(stateExecutor(client).awaitTermination(3, TimeUnit.SECONDS));
                assertTrue(client.acceptedResources(XdsResourceType.CDS).isEmpty());
            }
        }
    }

    @Test
    void delayedCommitAndReplayCarryTheirOwnEffectiveVersionNotTheLatestMetadata() throws Exception {
        try (FakeAds server = new FakeAds();
                XdsClient client = new XdsClient(server.bootstrap("node"))) {
            VersionWatcher<Listener> first = new VersionWatcher<>();
            VersionWatcher<Listener> replay = new VersionWatcher<>();
            Listener v1 = listenerResource("listener");
            Listener v2 = v1.toBuilder().setStatPrefix("v2").build();
            try (AutoCloseable watch = client.watch(XdsResourceType.LDS, "listener", first);
                    CallbackPause pause = new CallbackPause(client, 1)) {
                server.await(r -> r.getResourceNamesList().contains("listener"));
                server.send(XdsResourceType.LDS, "V1", "nonce-one", v1);
                server.await(r -> "nonce-one".equals(r.getResponseNonce()));
                try (AutoCloseable cached = client.watch(XdsResourceType.LDS, "listener", replay)) {
                    client.snapshot(XdsResourceType.LDS).get(3, TimeUnit.SECONDS);
                    server.send(XdsResourceType.LDS, "V2", "nonce-two", v2);
                    server.await(r -> "nonce-two".equals(r.getResponseNonce()));
                    client.snapshot(XdsResourceType.LDS).get(3, TimeUnit.SECONDS);
                    assertEquals(
                            "V2",
                            metadata(client, XdsResourceType.LDS, "listener").getVersion());
                    pause.close();
                    for (VersionWatcher<Listener> watcher : java.util.Arrays.asList(first, replay)) {
                        assertEquals(v1, watcher.updates.poll(3, TimeUnit.SECONDS));
                        XdsClient.ResourceMetadata captured = watcher.changes.poll(3, TimeUnit.SECONDS);
                        assertEquals("V1", captured.getVersion());
                        assertEquals("nonce-one", captured.getNonce());
                        assertEquals(v2, watcher.updates.poll(3, TimeUnit.SECONDS));
                        assertEquals(
                                "V2", watcher.changes.poll(3, TimeUnit.SECONDS).getVersion());
                        assertEquals("V1", captured.getVersion());
                    }
                    server.send(
                            XdsResourceType.LDS,
                            "V3",
                            "rejected",
                            Listener.newBuilder().setName("listener").build());
                    server.await(r -> "rejected".equals(r.getResponseNonce()) && r.hasErrorDetail());
                    assertNotNull(first.errors.poll(3, TimeUnit.SECONDS));
                    VersionWatcher<Listener> afterNack = new VersionWatcher<>();
                    try (AutoCloseable late = client.watch(XdsResourceType.LDS, "listener", afterNack)) {
                        assertEquals(v2, afterNack.updates.poll(3, TimeUnit.SECONDS));
                        XdsClient.ResourceMetadata captured = afterNack.changes.poll(3, TimeUnit.SECONDS);
                        assertEquals("V2", captured.getVersion());
                        assertEquals("V3", captured.getRejectedVersion());
                        assertEquals(ResourceStatus.NACKED_WITH_LAST_GOOD, captured.getStatus());
                    }
                }
            }
        }
    }

    @Test
    void graphVersionsFollowDelayedResourcesAndVersionOnlyUpdatesWithoutRepeatingLegacyChanges() throws Exception {
        ClusterLoadAssignment initial = endpointResource("cluster", 8080);
        ClusterLoadAssignment v2 = endpointResource("cluster", 8081);
        ClusterLoadAssignment v3 = endpointResource("cluster", 8082);
        try (GraphAds fixture = new GraphAds(clusterResource("cluster"), initial);
                XdsResourceGraph.ClusterLease lease =
                        fixture.graph.getSnapshot().retainCluster(s -> "cluster")) {
            Snapshot retained = lease.getSelectedSnapshot();
            Watcher<ClusterLoadAssignment> legacy = new Watcher<>();
            try (AutoCloseable watch = fixture.client.watch(XdsResourceType.EDS, "cluster", legacy)) {
                assertEquals(initial, legacy.updates.poll(3, TimeUnit.SECONDS));
                try (CallbackPause pause = new CallbackPause(fixture.client, 2)) {
                    fixture.server.send(XdsResourceType.EDS, "V2", "queued-two", v2);
                    fixture.ack("queued-two", false);
                    fixture.server.send(XdsResourceType.EDS, "V3", "queued-three", v3);
                    fixture.ack("queued-three", false);
                    fixture.server.send(XdsResourceType.EDS, "V4", "identical-four", v3);
                    fixture.ack("identical-four", false);
                    assertSame(retained, fixture.graph.getSnapshot());
                }
                Snapshot two =
                        await(fixture.snapshots, s -> v2.equals(s.getEndpoints().get("cluster")));
                Snapshot three = await(
                        fixture.snapshots, s -> "V3".equals(s.getResourceVersion(XdsResourceType.EDS, "cluster")));
                Snapshot four = await(
                        fixture.snapshots, s -> "V4".equals(s.getResourceVersion(XdsResourceType.EDS, "cluster")));
                assertEquals("V2", two.getResourceVersion(XdsResourceType.EDS, "cluster"));
                assertEquals(v3, four.getEndpoints().get("cluster"));
                assertSame(three.getEndpoints(), four.getEndpoints());
                assertSame(three.getRouteTables(), four.getRouteTables());
                assertSame(three.getFaultFilters(), four.getFaultFilters());
                assertEquals(v2, legacy.updates.poll(3, TimeUnit.SECONDS));
                assertEquals(v3, legacy.updates.poll(3, TimeUnit.SECONDS));
                assertTrue(legacy.updates.isEmpty(), "Version-only acceptance cannot repeat legacy onChanged");
                assertThrows(UnsupportedOperationException.class, () -> four.getResourceVersions()
                        .clear());
                fixture.server.send(
                        XdsResourceType.EDS,
                        "V5",
                        "nack-five",
                        v3.toBuilder()
                                .setEndpoints(0, v3.getEndpoints(0).toBuilder().setPriority(1))
                                .build());
                fixture.ack("nack-five", true);
                assertNotNull(legacy.errors.poll(3, TimeUnit.SECONDS));
                assertSame(four, fixture.graph.getSnapshot());
                assertEquals("V4", four.getResourceVersion(XdsResourceType.EDS, "cluster"));
                assertEquals("1", retained.getResourceVersion(XdsResourceType.EDS, "cluster"));
                fixture.server.send(XdsResourceType.CDS, "gone", "absent-cds");
                fixture.ack("absent-cds", false);
                Snapshot absent = await(fixture.snapshots, s -> s.getClusters().isEmpty());
                assertNull(absent.getResourceVersion(XdsResourceType.CDS, "cluster"));
                assertNull(absent.getResourceVersion(XdsResourceType.EDS, "cluster"));
                assertTrue(
                        fixture.graph.inspectResourceNames().contains(XdsResourceType.CDS.getTypeUrl() + ":cluster"));
                assertFalse(
                        fixture.graph.inspectResourceNames().contains(XdsResourceType.EDS.getTypeUrl() + ":cluster"));
                assertEquals("1", retained.getResourceVersion(XdsResourceType.CDS, "cluster"));
                assertEquals("1", lease.getSelectedSnapshot().getResourceVersion(XdsResourceType.EDS, "cluster"));
            }
        }
    }

    @Test
    void retiringAWatchRemovesGraphVersionEvidenceButNotTheLeasedSnapshot() throws Exception {
        try (GraphAds fixture = new GraphAds(clusterResource("cluster"), endpointResource("cluster", 8080));
                XdsResourceGraph.ClusterLease lease =
                        fixture.graph.getSnapshot().retainCluster(s -> "cluster")) {
            Snapshot original = lease.getSelectedSnapshot();
            fixture.sendRoute("other", "new-route");
            fixture.server.await(r -> XdsResourceType.CDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().contains("other"));
            fixture.server.send(
                    XdsResourceType.CDS, "2", "new-clusters", clusterResource("cluster"), clusterResource("other"));
            fixture.ack("new-clusters", false);
            fixture.server.await(r -> XdsResourceType.EDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().contains("other"));
            fixture.server.send(XdsResourceType.EDS, "2", "new-endpoints", endpointResource("other", 9090));
            fixture.ack("new-endpoints", false);
            await(fixture.snapshots, s -> s.getClusters().containsKey("other") && s.isReady());
            assertTrue(fixture.graph.inspectResourceNames().contains(XdsResourceType.CDS.getTypeUrl() + ":cluster"));
            lease.close();
            Snapshot current = fixture.graph.getSnapshot();
            assertNull(current.getResourceVersion(XdsResourceType.CDS, "cluster"));
            assertNull(current.getResourceVersion(XdsResourceType.EDS, "cluster"));
            assertFalse(fixture.graph.inspectResourceNames().contains(XdsResourceType.CDS.getTypeUrl() + ":cluster"));
            assertEquals("1", original.getResourceVersion(XdsResourceType.CDS, "cluster"));
            assertEquals("1", original.getResourceVersion(XdsResourceType.EDS, "cluster"));
        }
    }

    private static final class VersionWatcher<T> implements ResourceWatcher<T> {
        final BlockingQueue<T> updates = new LinkedBlockingQueue<>();
        final BlockingQueue<XdsClient.ResourceMetadata> changes = new LinkedBlockingQueue<>();
        final BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();

        @Override
        public void onChanged(T resource) {
            updates.add(resource);
        }

        @Override
        public void onChanged(T resource, XdsClient.ResourceMetadata metadata) {
            onChanged(resource);
            changes.add(metadata);
        }

        @Override
        public void onAbsent() {}

        @Override
        public void onError(Throwable error) {
            errors.add(error);
        }
    }

    /** Blocks only the real client's callback executor, never the ADS protocol executor or graph lock. */
    private static final class CallbackPause implements AutoCloseable {
        private final CountDownLatch release = new CountDownLatch(1);
        private final ExecutorService executor;

        CallbackPause(XdsClient client) throws Exception {
            this(client, 0);
        }

        // Cross-resource validation tests intentionally inject extra transport credits so they can still
        // exercise multiple commits ahead of graph publication. Flow-control tests use the real window.
        CallbackPause(XdsClient client, int extraCredits) throws Exception {
            if (extraCredits > 0) {
                stateExecutor(client)
                        .submit(() -> {
                            ((ClientCallStreamObserver<?>) field(client, "stream")).request(extraCredits);
                            return null;
                        })
                        .get(3, TimeUnit.SECONDS);
            }
            executor = (ExecutorService) field(client, "callbacks");
            CountDownLatch entered = new CountDownLatch(1);
            executor.execute(() -> {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            });
            if (!entered.await(3, TimeUnit.SECONDS)) {
                release.countDown();
                throw new AssertionError("Callback executor did not reach the barrier");
            }
        }

        @Override
        public void close() throws Exception {
            release.countDown();
            executor.submit(() -> {}).get(3, TimeUnit.SECONDS);
        }
    }

    private static final class GraphAds implements AutoCloseable {
        final FakeAds server = new FakeAds();
        final XdsClient client = new XdsClient(server.bootstrap("node"));
        final BlockingQueue<Snapshot> snapshots = new LinkedBlockingQueue<>();
        final BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
        final XdsResourceGraph graph;
        final DiscoveryTarget target = new DiscoveryTarget("echo.test.svc.cluster.local", 7070, "tri");

        GraphAds(Cluster cluster, ClusterLoadAssignment endpoints) throws Exception {
            graph = new XdsResourceGraph(client, server.bootstrap("node"), target, snapshots::add, errors::add);
            server.await(r -> r.getResourceNamesList().contains(target.authority()));
            sendRoute(cluster.getName(), "graph-lds");
            server.await(r -> XdsResourceType.CDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().contains(cluster.getName()));
            server.send(XdsResourceType.CDS, "1", "graph-cds", cluster);
            server.await(r -> XdsResourceType.EDS.getTypeUrl().equals(r.getTypeUrl())
                    && r.getResourceNamesList().contains(endpoints.getClusterName()));
            server.send(XdsResourceType.EDS, "1", "graph-eds", endpoints);
            ack("graph-eds", false);
            await(snapshots, Snapshot::isReady);
            assertTrue(errors.isEmpty());
        }

        void sendRoute(String clusterName, String nonce) {
            RouteConfiguration route = RouteConfiguration.newBuilder()
                    .setName("route")
                    .addVirtualHosts(VirtualHost.newBuilder()
                            .setName("echo")
                            .addDomains("*")
                            .addRoutes(Route.newBuilder()
                                    .setMatch(RouteMatch.newBuilder().setPrefix("/"))
                                    .setRoute(RouteAction.newBuilder().setCluster(clusterName))))
                    .build();
            server.send(
                    XdsResourceType.LDS,
                    nonce,
                    nonce,
                    Listener.newBuilder()
                            .setName(target.authority())
                            .setApiListener(ApiListener.newBuilder()
                                    .setApiListener(Any.pack(HttpConnectionManager.newBuilder()
                                            .setRouteConfig(route)
                                            .build())))
                            .build());
        }

        DiscoveryRequest ack(String nonce, boolean rejected) throws Exception {
            DiscoveryRequest request = server.await(r -> nonce.equals(r.getResponseNonce()));
            assertEquals(rejected, request.hasErrorDetail(), request.toString());
            // ACK can reach the server before metadata refresh; the barrier only runs on the test thread.
            client.snapshot(XdsResourceType.CDS).get(3, TimeUnit.SECONDS);
            return request;
        }

        @Override
        public void close() throws Exception {
            graph.close();
            client.close();
            assertTrue(stateExecutor(client).awaitTermination(3, TimeUnit.SECONDS));
            server.close();
        }
    }

    private static ClusterLoadAssignment endpointResource(String name, int... ports) {
        LocalityLbEndpoints.Builder locality =
                LocalityLbEndpoints.newBuilder().setLoadBalancingWeight(UInt32Value.of(1));
        for (int port : ports) {
            locality.addLbEndpoints(LbEndpoint.newBuilder()
                    .setEndpoint(Endpoint.newBuilder()
                            .setAddress(Address.newBuilder()
                                    .setSocketAddress(SocketAddress.newBuilder()
                                            .setAddress("127.0.0.1")
                                            .setPortValue(port)))));
        }
        return ClusterLoadAssignment.newBuilder()
                .setClusterName(name)
                .addEndpoints(locality)
                .build();
    }

    private static BootstrapInfo bootstrap(int port, String node) throws Exception {
        return Bootstrapper.parse("{\"xds_servers\":[{\"server_uri\":\"127.0.0.1:" + port
                + "\",\"channel_creds\":[{\"type\":\"insecure\"}],\"server_features\":[\"xds_v3\"]}],"
                + "\"node\":{\"id\":\"" + node + "\"}}");
    }

    private static BootstrapInfo bootstrap(FakeAds... servers) throws Exception {
        List<String> entries = new ArrayList<>();
        for (FakeAds ads : servers) {
            entries.add("{\"server_uri\":\"localhost:" + ads.server.getPort()
                    + "\",\"channel_creds\":[{\"type\":\"insecure\"}],\"server_features\":[\"xds_v3\"]}");
        }
        return Bootstrapper.parse("{\"xds_servers\":[" + String.join(",", entries) + "],\"node\":{\"id\":\"node\"}}");
    }

    private static Object origin(XdsClient client, XdsResourceType<?> type, String name) throws Exception {
        return stateExecutor(client)
                .submit(() -> {
                    Map<?, ?> types = (Map<?, ?>) field(client, "types");
                    Map<?, ?> origins = (Map<?, ?>) field(types.get(type.getTypeUrl()), "origins");
                    return origins.get(name);
                })
                .get(3, TimeUnit.SECONDS);
    }

    private static XdsClient.ResourceMetadata metadata(XdsClient client, XdsResourceType<?> type, String name) {
        return client.getResourceMetadata().get(type.getTypeUrl() + ":" + name);
    }

    private static ScheduledExecutorService stateExecutor(XdsClient client) throws Exception {
        return (ScheduledExecutorService) field(client, "stateExecutor");
    }

    private static ScheduledFuture<?> awaitFetchTimer(XdsClient client, XdsResourceType<?> type, String name) {
        // Receiving a subscription at the server can precede the client's asynchronous onReady callback.
        // Wait for both conditions before measuring the fetch window or checking timer identity.
        return Awaitility.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(5))
                .atMost(Duration.ofSeconds(3))
                .until(() -> fetchTimer(client, type, name), timer -> timer != null);
    }

    private static ScheduledFuture<?> fetchTimer(XdsClient client, XdsResourceType<?> type, String name)
            throws Exception {
        // Inspect on the protocol executor, without adding a production API or mocking gRPC's readiness contract.
        return stateExecutor(client)
                .submit(() -> {
                    Map<?, ?> types = (Map<?, ?>) field(client, "types");
                    Map<?, ?> subscriptions = (Map<?, ?>) field(types.get(type.getTypeUrl()), "subscriptions");
                    Object subscription = subscriptions.get(name);
                    return subscription == null ? null : (ScheduledFuture<?>) field(subscription, "timer");
                })
                .get(3, TimeUnit.SECONDS);
    }

    private static Object field(Object object, String name) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    private static Listener listenerResource(String name) {
        HttpConnectionManager hcm = HttpConnectionManager.newBuilder()
                .setRds(Rds.newBuilder().setRouteConfigName("route").setConfigSource(ads()))
                .build();
        return Listener.newBuilder()
                .setName(name)
                .setApiListener(ApiListener.newBuilder().setApiListener(Any.pack(hcm)))
                .build();
    }

    private static Cluster clusterResource(String name) {
        return Cluster.newBuilder()
                .setName(name)
                .setType(Cluster.DiscoveryType.EDS)
                .setEdsClusterConfig(Cluster.EdsClusterConfig.newBuilder().setEdsConfig(ads()))
                .build();
    }

    private static ConfigSource ads() {
        return ConfigSource.newBuilder()
                .setAds(AggregatedConfigSource.getDefaultInstance())
                .build();
    }

    private static WeightedCluster.ClusterWeight weight(String name, int weight) {
        return WeightedCluster.ClusterWeight.newBuilder()
                .setName(name)
                .setWeight(UInt32Value.of(weight))
                .build();
    }

    private static <T> T await(BlockingQueue<T> queue, Predicate<T> predicate) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            T value = queue.poll(100, TimeUnit.MILLISECONDS);
            if (value != null && predicate.test(value)) {
                return value;
            }
        }
        throw new AssertionError("Timed out awaiting protocol state");
    }

    private static class Watcher<T> implements ResourceWatcher<T> {
        final AtomicInteger rejections = new AtomicInteger();

        @Override
        public void onRejected(Throwable error) {
            rejections.incrementAndGet();
            onError(error);
        }

        final BlockingQueue<T> updates = new LinkedBlockingQueue<>();
        final BlockingQueue<Boolean> absent = new LinkedBlockingQueue<>();
        final BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();

        @Override
        public void onChanged(T resource) {
            updates.add(resource);
        }

        @Override
        public void onAbsent() {
            absent.add(true);
        }

        @Override
        public void onError(Throwable error) {
            errors.add(error);
        }
    }

    private static final class FakeAds implements AutoCloseable {
        final BlockingQueue<DiscoveryRequest> requests = new LinkedBlockingQueue<>();
        final CopyOnWriteArrayList<StreamObserver<DiscoveryResponse>> responses = new CopyOnWriteArrayList<>();
        final AtomicInteger streams = new AtomicInteger();
        final CountDownLatch cancelled = new CountDownLatch(1);
        final Server server;

        FakeAds() throws Exception {
            this(0);
        }

        FakeAds(int port) throws Exception {
            server = NettyServerBuilder.forPort(port)
                    .addService(new AggregatedDiscoveryServiceGrpc.AggregatedDiscoveryServiceImplBase() {
                        @Override
                        public StreamObserver<DiscoveryRequest> streamAggregatedResources(
                                StreamObserver<DiscoveryResponse> response) {
                            ((ServerCallStreamObserver<DiscoveryResponse>) response)
                                    .setOnCancelHandler(cancelled::countDown);
                            responses.add(response);
                            streams.incrementAndGet();
                            return new StreamObserver<DiscoveryRequest>() {
                                @Override
                                public void onNext(DiscoveryRequest value) {
                                    requests.add(value);
                                }

                                @Override
                                public void onError(Throwable error) {}

                                @Override
                                public void onCompleted() {
                                    response.onCompleted();
                                }
                            };
                        }
                    })
                    .build()
                    .start();
        }

        BootstrapInfo bootstrap(String node) throws Exception {
            return Bootstrapper.parse("{\"xds_servers\":[{\"server_uri\":\"localhost:" + server.getPort()
                    + "\",\"channel_creds\":[{\"type\":\"insecure\"}],\"server_features\":[\"xds_v3\"]}],"
                    + "\"node\":{\"id\":\"" + node + "\"}}");
        }

        DiscoveryRequest await(Predicate<DiscoveryRequest> predicate) throws Exception {
            return XdsClientTest.await(requests, predicate);
        }

        StreamObserver<DiscoveryResponse> current() {
            return responses.get(responses.size() - 1);
        }

        void send(XdsResourceType<?> type, String version, String nonce, Message... resources) {
            DiscoveryResponse.Builder response = DiscoveryResponse.newBuilder()
                    .setTypeUrl(type.getTypeUrl())
                    .setVersionInfo(version)
                    .setNonce(nonce);
            for (Message resource : resources) {
                response.addResources(Any.pack(resource));
            }
            current().onNext(response.build());
        }

        @Override
        public void close() throws Exception {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}

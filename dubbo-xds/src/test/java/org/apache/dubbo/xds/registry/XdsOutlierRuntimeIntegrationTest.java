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
package org.apache.dubbo.xds.registry;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.stream.ClientCallStreamObserver;
import org.apache.dubbo.common.stream.ClientResponseObserver;
import org.apache.dubbo.common.stream.StreamObserver;
import org.apache.dubbo.registry.client.ServiceDiscoveryRegistryDirectory;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.ProxyFactory;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.xds.client.XdsResourceType;
import org.apache.dubbo.xds.fixture.DubboWireEchoTriple;
import org.apache.dubbo.xds.fixture.WireEcho;
import org.apache.dubbo.xds.fixture.WireMessage;
import org.apache.dubbo.xds.registry.XdsRetryTest.Business;
import org.apache.dubbo.xds.registry.XdsRetryTest.Fixture;
import org.apache.dubbo.xds.registry.XdsRetryTest.Request;
import org.apache.dubbo.xds.traffic.XdsLoadBalance;
import org.apache.dubbo.xds.traffic.XdsOutlierDetector;
import org.apache.dubbo.xds.traffic.XdsOutlierRuntime;
import org.apache.dubbo.xds.traffic.XdsRouteSelection;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.google.protobuf.Duration;
import com.google.protobuf.UInt32Value;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.CircuitBreakers;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.OutlierDetection;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.grpc.xds.shaded.io.envoyproxy.envoy.type.v3.FractionalPercent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.xds.registry.XdsLeastRequestTest.*;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/** Fake ADS acceptance through real Triple dispatch/terminal callbacks and the reference LB. */
class XdsOutlierRuntimeIntegrationTest {
    @BeforeEach
    @AfterEach
    void clearContext() {
        RpcContext.removeContext();
    }

    @Test
    void acceptedCdsRealAdmissionTimerEjectionExcludesSocketAndRecoversWithoutConnectionStateChanges()
            throws Exception {
        try (Fixture f = new Fixture()) {
            Cluster cluster = configured(f, 200);
            int badPort = blue(f).getPort();
            endpoints(f, badPort, f.replacementPort);
            XdsOutlierRuntime runtime = runtime(f);
            f.blue.code = TriRpcStatus.Code.PERMISSION_DENIED;
            f.blue.failures = 100;
            // RR may start on either socket; observe an actual failing dispatch, not a cursor seed.
            Throwable failed = null;
            for (int n = 0; n < 8 && failed == null; n++) {
                try {
                    f.remote.sync("bad");
                } catch (Exception error) {
                    failed = error;
                }
            }
            assertNotNull(failed, "The failing socket must receive a real transport attempt");
            assertEquals(TriRpcStatus.Code.PERMISSION_DENIED, TriRpcStatus.getStatus(failed).code);
            await().until(() -> socket(runtime, badPort).isEjected());
            assertEquals(
                    3, f.directory.getAllInvokers().size(), "Ejection does not delete discovery or destroy transport");
            int badCalls = f.blue.calls.get();
            for (int n = 0; n < 5; n++) assertEquals("replacement:healthy", f.remote.sync("healthy"));
            assertEquals(badCalls, f.blue.calls.get());
            await().until(() -> !socket(runtime, badPort).isEjected());
            f.blue.failures = 0;
            boolean recovered = false;
            for (int n = 0; n < 4; n++) recovered |= f.remote.sync("recovered").equals("blue:recovered");
            assertTrue(recovered);
            assertEquals(cluster, blue(f).getSnapshot().getClusters().get(cluster.getName()));
        }
    }

    @Test
    void invalidSupportedCdsFieldsNackWithoutChangingLastGoodOrActiveDetector() throws Exception {
        try (Fixture f = new Fixture()) {
            Cluster accepted = configured(f, 3600000);
            assertEquals("blue:init", f.remote.sync("init"));
            XdsOutlierRuntime runtime = runtime(f);
            long generation = runtime.snapshot().get(0).getGeneration();
            int rejected = f.ads.rejected.get();
            Cluster invalid = accepted.toBuilder()
                    .setOutlierDetection(accepted.getOutlierDetection().toBuilder()
                            .setFailurePercentageThreshold(UInt32Value.of(101)))
                    .build();
            f.ads.clusterOverrides.put(accepted.getName(), invalid);
            f.ads.send(XdsResourceType.CDS.getTypeUrl());
            await().until(() -> f.ads.rejected.get() > rejected);
            assertEquals(accepted, blue(f).getSnapshot().getClusters().get(accepted.getName()));
            assertEquals("blue:last-good", f.remote.sync("last-good"));
            assertEquals(generation, socket(runtime, blue(f).getPort()).getGeneration());
        }
    }

    @Test
    void retriesCountEachTransportAttemptAndLocalCircuitEdsAndSyntheticFaultDoNotCount() throws Exception {
        try (Fixture f = new Fixture()) {
            Cluster cluster = configured(f, 3600000);
            f.blue.failures = 2;
            assertEquals("blue:retry", f.remote.call(new Request("retry")).get(2, TimeUnit.SECONDS));
            XdsOutlierRuntime runtime = runtime(f);
            int port = blue(f).getPort();
            await().until(() -> socket(runtime, port).getActiveFailures() == 2
                    && socket(runtime, port).getActiveSuccesses() == 1);
            long failures = socket(runtime, port).getActiveFailures();
            long successes = socket(runtime, port).getActiveSuccesses();
            policy(
                    f,
                    cluster.toBuilder()
                            .setCircuitBreakers(CircuitBreakers.newBuilder()
                                    .addThresholds(CircuitBreakers.Thresholds.newBuilder()
                                            .setMaxRequests(UInt32Value.of(0))))
                            .build());
            assertThrows(Exception.class, () -> f.remote.sync("circuit"));
            assertEquals(failures, socket(runtime, port).getActiveFailures());
            policy(f, cluster);
            ClusterLoadAssignment assignment =
                    blue(f).getSnapshot().getEndpoints().get(cluster.getName());
            f.ads.clusterAssignments.put(
                    cluster.getName(),
                    assignment.toBuilder()
                            .setPolicy(ClusterLoadAssignment.Policy.newBuilder()
                                    .addDropOverloads(ClusterLoadAssignment.Policy.DropOverload.newBuilder()
                                            .setCategory("all")
                                            .setDropPercentage(FractionalPercent.newBuilder()
                                                    .setNumerator(100)
                                                    .setDenominator(FractionalPercent.DenominatorType.HUNDRED))))
                            .build());
            f.ads.send(XdsResourceType.EDS.getTypeUrl());
            await().until(() ->
                    blue(f).getSnapshot().getEndpoints().get(cluster.getName()).hasPolicy());
            assertThrows(Exception.class, () -> f.remote.sync("eds"));
            assertEquals(failures, socket(runtime, port).getActiveFailures());
            f.ads.clusterAssignments.put(cluster.getName(), assignment);
            f.ads.send(XdsResourceType.EDS.getTypeUrl());
            await().until(() ->
                    !blue(f).getSnapshot().getEndpoints().get(cluster.getName()).hasPolicy());
            XdsFaultExecutionTest.install(f, XdsFaultExecutionTest.abort(14), f.ads.routeOverride);
            assertThrows(Exception.class, () -> f.remote.sync("synthetic"));
            assertEquals(failures, socket(runtime, port).getActiveFailures());
            assertEquals(successes, socket(runtime, port).getActiveSuccesses());
            assertEquals(3, f.blue.calls.get());
        }
    }

    @Test
    void streamingRecordsOnlyRealTerminalExactlyOnceAndUnaryCancellationIsAnIndependentOutcome() throws Exception {
        try (Fixture f = new Fixture()) {
            configured(f, 3600000);
            f.blue.keepStream = true;
            Events events = new Events();
            f.remote.watch("held", events);
            assertEquals("held", events.values.poll(2, TimeUnit.SECONDS));
            XdsOutlierRuntime runtime = runtime(f);
            int port = blue(f).getPort();
            assertEquals(0, socket(runtime, port).getActiveSuccesses());
            assertEquals(0, socket(runtime, port).getActiveFailures());
            events.writer.onError(TriRpcStatus.CANCELLED.asException());
            await().until(() -> socket(runtime, port).getActiveFailures() == 1);
            f.blue.streamObserver.onCompleted();
            assertEquals(
                    1,
                    socket(runtime, port).getActiveFailures(),
                    "Late completion cannot count stream establishment or success");
            Events completed = new Events();
            f.remote.watch("completed", completed);
            assertEquals("completed", completed.values.poll(2, TimeUnit.SECONDS));
            assertEquals(0, socket(runtime, port).getActiveSuccesses());
            f.blue.streamObserver.onCompleted();
            assertEquals("done", completed.values.poll(2, TimeUnit.SECONDS));
            await().until(() -> socket(runtime, port).getActiveSuccesses() == 1);
            CompletableFuture<String> held = new CompletableFuture<>();
            f.blue.responses.put("unary", held);
            CompletableFuture<String> pending = f.remote.call(new Request("unary"));
            await().until(() -> f.blue.calls.get() == 3);
            pending.cancel(true);
            await().until(() -> socket(runtime, port).getActiveFailures() == 2);
            complete(held, "late");
            assertEquals(1, socket(runtime, port).getActiveSuccesses());
        }
    }

    @Test
    void referencesAreIsolatedAndMetadataWithoutLbCannotCountInBusinessDetector() throws Exception {
        try (Fixture f = new Fixture()) {
            configured(f, 3600000);
            assertEquals("blue:one", f.remote.sync("one"));
            XdsOutlierRuntime one = runtime(f);
            ServiceDiscoveryRegistryDirectory<Business> directory =
                    new ServiceDiscoveryRegistryDirectory<>(Business.class, f.directory.getUrl());
            directory.setRegistry(f.registry);
            directory.setProtocol(f.protocol);
            directory.buildRouterChain(f.directory.getConsumerUrl());
            directory.subscribe(f.directory.getConsumerUrl());
            await().until(() -> directory.getAllInvokers().size() == 2);
            Invoker<Business> reference = f.consumerCluster().join(directory, true);
            try {
                Business other = f.application
                        .getExtensionLoader(ProxyFactory.class)
                        .getAdaptiveExtension()
                        .getProxy(reference);
                assertEquals("blue:two", other.sync("two"));
                XdsOutlierRuntime two = loadBalance(reference).getOutlierRuntime();
                int port = blue(f).getPort();
                assertNotSame(one, two);
                assertEquals(1, socket(one, port).getActiveSuccesses());
                assertEquals(1, socket(two, port).getActiveSuccesses());
                XdsEndpoint endpoint = blue(f);
                MetadataEntryOptions options = new MetadataEntryOptions(
                        f.directory.getConsumerUrl(), f.directory.getUrl(), endpoint.getTarget());
                assertNotNull(new PointToPointMetadataFetcher(f.application).fetch(endpoint, endpoint, options));
                assertEquals(1, socket(one, port).getActiveSuccesses());
                assertEquals(1, socket(two, port).getActiveSuccesses());
                reference.destroy();
                assertTrue(two.snapshot().isEmpty());
                assertEquals("blue:alive", f.remote.sync("alive"));
                assertEquals(2, socket(one, port).getActiveSuccesses());
            } finally {
                reference.destroy();
            }
        }
    }

    @Test
    void acceptedDisableReenableAndSocketRemovalRetireLateUnaryCallbacks() throws Exception {
        try (Fixture f = new Fixture(Collections.singletonMap("timeout", "5000"))) {
            Cluster enabled = configured(f, 3600000);
            CompletableFuture<String> old = new CompletableFuture<>();
            f.blue.responses.put("old", old);
            CompletableFuture<String> pending = f.remote.call(new Request("old"));
            await().until(() -> f.blue.calls.get() == 1);
            XdsOutlierRuntime runtime = runtime(f);
            int port = blue(f).getPort();
            policy(f, enabled.toBuilder().clearOutlierDetection().build());
            assertEquals("blue:disabled", f.remote.sync("disabled"));
            complete(old, "old");
            assertEquals("old", pending.get(2, TimeUnit.SECONDS));
            assertTrue(runtime.snapshot().isEmpty());
            policy(f, enabled);
            assertEquals("blue:new", f.remote.sync("new"));
            assertEquals(1, socket(runtime, port).getActiveSuccesses());
            CompletableFuture<String> removed = new CompletableFuture<>();
            f.blue.responses.put("removed", removed);
            CompletableFuture<String> draining = f.remote.call(new Request("removed"));
            await().until(() -> f.blue.calls.get() == 4);
            f.ads.emptyClusters.add(enabled.getName());
            f.ads.send(XdsResourceType.EDS.getTypeUrl());
            await().until(() -> runtime.snapshot().stream()
                    .noneMatch(value -> value.getAddress().getPort() == port));
            f.ads.emptyClusters.remove(enabled.getName());
            f.ads.send(XdsResourceType.EDS.getTypeUrl());
            await().until(() -> runtime.snapshot().stream()
                    .anyMatch(value -> value.getAddress().getPort() == port));
            complete(removed, "draining");
            assertEquals("draining", draining.get(2, TimeUnit.SECONDS));
            assertEquals(
                    0, socket(runtime, port).getActiveSuccesses(), "Retired permit cannot count a re-added socket");
        }
    }

    @Test
    void rapidAcceptedCdsDisableReenableCannotHideTheEpochFromPolling() throws Exception {
        try (Fixture f = new Fixture(Collections.singletonMap("timeout", "5000"))) {
            Cluster enabled = configured(f, 3600000);
            CompletableFuture<String> held = new CompletableFuture<>();
            f.blue.responses.put("rapid", held);
            CompletableFuture<String> pending = f.remote.call(new Request("rapid"));
            await().until(() -> f.blue.calls.get() == 1);
            XdsOutlierRuntime runtime = runtime(f);
            int port = blue(f).getPort();
            long generation = socket(runtime, port).getGeneration();
            // Hold only the consumer runtime: both accepted producer publications still complete.
            // No runtime retain/pick or maintenance is allowed to observe the middle state.
            synchronized (runtime) {
                policy(f, enabled.toBuilder().clearOutlierDetection().build());
                policy(f, enabled);
                complete(held, "late");
                assertEquals("late", pending.get(2, TimeUnit.SECONDS));
                assertEquals(0, socket(runtime, port).getActiveSuccesses());
            }
            await().until(() -> socket(runtime, port).getGeneration() != generation);
            assertEquals("blue:new-epoch", f.remote.sync("new-epoch"));
            assertEquals(1, socket(runtime, port).getActiveSuccesses());
        }
    }

    @Test
    void rapidAcceptedEdsRemoveReaddCannotReviveAnOldUnaryPermit() throws Exception {
        try (Fixture f = new Fixture(Collections.singletonMap("timeout", "5000"))) {
            Cluster enabled = configured(f, 3600000);
            CompletableFuture<String> held = new CompletableFuture<>();
            f.blue.responses.put("rapid-eds", held);
            CompletableFuture<String> pending = f.remote.call(new Request("rapid-eds"));
            await().until(() -> f.blue.calls.get() == 1);
            XdsEndpoint observer = blue(f);
            XdsOutlierRuntime runtime = runtime(f);
            int port = observer.getPort();
            long generation = socket(runtime, port).getGeneration();
            synchronized (runtime) {
                rapidRemoveReadd(f, observer, enabled);
                complete(held, "late-eds");
                assertEquals("late-eds", pending.get(2, TimeUnit.SECONDS));
                assertEquals(0, socket(runtime, port).getActiveSuccesses());
            }
            await().until(() -> socket(runtime, port).getGeneration() != generation);
            assertEquals("blue:fresh-eds", f.remote.sync("fresh-eds"));
            assertEquals(1, socket(runtime, port).getActiveSuccesses());
        }
    }

    @Test
    void retainedCallsPreserveTheirEpochAcrossRouteRemovalButNotWithdrawAndReadd() throws Exception {
        try (Fixture f = new Fixture(Collections.singletonMap("timeout", "5000"))) {
            Cluster enabled = configured(f, 3600000);
            CompletableFuture<String> held = new CompletableFuture<>();
            CompletableFuture<String> keeper = new CompletableFuture<>();
            f.blue.responses.put("retained", held);
            f.blue.responses.put("keeper", keeper);
            CompletableFuture<String> pending = f.remote.call(new Request("retained"));
            CompletableFuture<String> keeping = f.remote.call(new Request("keeper"));
            await().until(() -> f.blue.calls.get() == 2);
            XdsEndpoint observer = blue(f);
            XdsOutlierRuntime runtime = runtime(f);
            int port = observer.getPort();
            long generation = socket(runtime, port).getGeneration();
            synchronized (runtime) {
                f.onlyGreen();
                assertTrue(f.subscribed(enabled.getName(), XdsResourceType.CDS.getTypeUrl()));
                complete(held, "retained-ok");
                assertEquals("retained-ok", pending.get(2, TimeUnit.SECONDS));
                assertEquals(1, socket(runtime, port).getActiveSuccesses());
                assertEquals(generation, socket(runtime, port).getGeneration());
                rapidRemoveReadd(f, observer, enabled);
                complete(keeper, "retired");
                assertEquals("retired", keeping.get(2, TimeUnit.SECONDS));
                assertEquals(1, socket(runtime, port).getActiveSuccesses(), "Withdrawn retained permit stays invalid");
            }
            await().until(() -> runtime.snapshot().isEmpty());
        }
    }

    @Test
    void bidiTerminalRacesCountOnceAndRapidPolicyEpochInvalidatesTheOldStream() throws Exception {
        try (Fixture f = new Fixture()) {
            Cluster enabled = configured(f, 3600000);
            Events old = new Events();
            StreamObserver<String> oldWriter = f.remote.chat(old);
            oldWriter.onNext("old");
            assertEquals("blue:old", old.values.poll(2, TimeUnit.SECONDS));
            XdsOutlierRuntime runtime = runtime(f);
            int port = blue(f).getPort();
            synchronized (runtime) {
                policy(f, enabled.toBuilder().clearOutlierDetection().build());
                policy(f, enabled);
                oldWriter.onCompleted();
                old.writer.onError(TriRpcStatus.CANCELLED.asException());
                assertNotNull(old.values.poll(2, TimeUnit.SECONDS));
                assertEquals(0, socket(runtime, port).getActiveFailures());
                assertEquals(0, socket(runtime, port).getActiveSuccesses());
            }
            Events fresh = new Events();
            StreamObserver<String> writer = f.remote.chat(fresh);
            writer.onNext("fresh");
            assertEquals("blue:fresh", fresh.values.poll(2, TimeUnit.SECONDS));
            CompletableFuture<Void> completion = CompletableFuture.runAsync(writer::onCompleted);
            CompletableFuture<Void> cancellation = CompletableFuture.runAsync(() -> {
                try {
                    fresh.writer.onError(TriRpcStatus.CANCELLED.asException());
                } finally {
                    RpcContext.removeContext();
                }
            });
            CompletableFuture.allOf(completion, cancellation).get(2, TimeUnit.SECONDS);
            assertNotNull(fresh.values.poll(2, TimeUnit.SECONDS));
            await().until(() -> socket(runtime, port).getActiveSuccesses()
                            + socket(runtime, port).getActiveFailures()
                    == 1);
        }
    }

    @Test
    void nativeClientStreamTerminalRaceUsesAcceptedEpochAndCountsNeitherEstablishmentNorMessages() throws Exception {
        try (Fixture f = new Fixture();
                XdsLoadBalance lb = new XdsLoadBalance()) {
            Cluster enabled = configured(f, 3600000);
            XdsEndpoint endpoint = blue(f);
            java.util.concurrent.atomic.AtomicInteger started = new java.util.concurrent.atomic.AtomicInteger();
            DubboWireEchoTriple.WireEchoImplBase service = new DubboWireEchoTriple.WireEchoImplBase() {
                public StreamObserver<WireMessage> collect(StreamObserver<WireMessage> response) {
                    started.incrementAndGet();
                    return new StreamObserver<WireMessage>() {
                        public void onNext(WireMessage message) {}

                        public void onError(Throwable error) {
                            response.onError(error);
                        }

                        public void onCompleted() {
                            response.onNext(WireMessage.newBuilder()
                                    .setValue("collected")
                                    .build());
                            response.onCompleted();
                        }
                    };
                }
            };
            org.apache.dubbo.rpc.model.ServiceDescriptor descriptor = service.getServiceDescriptor();
            f.provider.getInternalModule().getServiceRepository().registerService(descriptor);
            URL providerUrl = URL.valueOf("tri://127.0.0.1:" + endpoint.getPort() + "/" + WireEcho.SERVICE_NAME)
                    .addParameter("interface", WireEcho.JAVA_SERVICE_NAME)
                    .addParameter("proxy", org.apache.dubbo.common.constants.CommonConstants.NATIVE_STUB);
            org.apache.dubbo.rpc.model.ProviderModel model = new org.apache.dubbo.rpc.model.ProviderModel(
                    providerUrl.getServiceKey(),
                    service,
                    descriptor,
                    new org.apache.dubbo.rpc.model.ServiceMetadata(),
                    WireEcho.class.getClassLoader());
            f.provider.getInternalModule().getServiceRepository().registerProvider(model);
            f.exporters.add(f.providerProtocol.export(service.getInvoker(
                    providerUrl.setScopeModel(f.provider.getInternalModule()).setServiceModel(model))));
            f.application.getInternalModule().getServiceRepository().registerService(descriptor);
            URL reference = providerUrl
                    .setScopeModel(f.application.getInternalModule())
                    .putAttribute(XdsEndpoint.ATTRIBUTE, endpoint);
            reference = reference.setServiceModel(
                    f.application.getInternalModule().registerInternalConsumer(WireEcho.class, reference, descriptor));
            Invoker<WireEcho> raw = f.protocol.refer(WireEcho.class, reference);
            // NativeSecurityProtocol already wraps this endpoint in exactly one admission invoker.
            Invoker<WireEcho> admitted = raw;
            // The native stub supplies the actual CLIENT_STREAM descriptor; select through the real reference LB.
            XdsRouteSelection route = org.mockito.Mockito.mock(XdsRouteSelection.class);
            org.mockito.Mockito.when(route.getSnapshot()).thenAnswer(ignored -> endpoint.getSnapshot());
            org.mockito.Mockito.when(route.getCluster()).thenReturn(enabled.getName());
            Invoker<WireEcho> routed = new org.apache.dubbo.rpc.protocol.InvokerWrapper<WireEcho>(admitted, reference) {
                public org.apache.dubbo.rpc.Result invoke(org.apache.dubbo.rpc.Invocation invocation) {
                    invocation.put(XdsRouteSelection.ATTRIBUTE, route);
                    return lb.select(Collections.singletonList(admitted), getUrl(), invocation)
                            .invoke(invocation);
                }
            };
            try {
                WireEcho stub = DubboWireEchoTriple.newStub(routed);
                java.util.concurrent.LinkedBlockingQueue<Object> terminal =
                        new java.util.concurrent.LinkedBlockingQueue<>();
                StreamObserver<WireMessage> responses = new StreamObserver<WireMessage>() {
                    public void onNext(WireMessage value) {}

                    public void onError(Throwable error) {
                        terminal.add(error);
                    }

                    public void onCompleted() {
                        terminal.add("done");
                    }
                };
                StreamObserver<WireMessage> old = stub.collect(responses);
                old.onNext(WireMessage.newBuilder().setValue("message").build());
                await().until(() -> started.get() == 1);
                XdsOutlierRuntime runtime = lb.getOutlierRuntime();
                int port = endpoint.getPort();
                assertEquals(0, socket(runtime, port).getActiveSuccesses());
                synchronized (runtime) {
                    policy(f, enabled.toBuilder().clearOutlierDetection().build());
                    policy(f, enabled);
                    old.onCompleted();
                    old.onError(TriRpcStatus.CANCELLED.asException());
                    assertNotNull(terminal.poll(2, TimeUnit.SECONDS));
                    assertEquals(
                            0,
                            socket(runtime, port).getActiveSuccesses()
                                    + socket(runtime, port).getActiveFailures());
                }
                StreamObserver<WireMessage> fresh = stub.collect(responses);
                fresh.onNext(WireMessage.newBuilder().setValue("fresh").build());
                await().until(() -> started.get() == 2);
                CompletableFuture<Void> success = CompletableFuture.runAsync(fresh::onCompleted);
                CompletableFuture<Void> cancel =
                        CompletableFuture.runAsync(() -> fresh.onError(TriRpcStatus.CANCELLED.asException()));
                CompletableFuture.allOf(success, cancel).get(2, TimeUnit.SECONDS);
                assertNotNull(terminal.poll(2, TimeUnit.SECONDS));
                await().until(() -> socket(runtime, port).getActiveSuccesses()
                                + socket(runtime, port).getActiveFailures()
                        == 1);
            } finally {
                routed.destroy();
            }
        }
    }

    private static void rapidRemoveReadd(Fixture f, XdsEndpoint observer, Cluster enabled) {
        String name = enabled.getName();
        f.ads.emptyClusters.add(name);
        f.ads.send(XdsResourceType.EDS.getTypeUrl());
        await().until(() -> observer.getSnapshot().getEndpoints().get(name).getEndpointsCount() == 0);
        f.ads.emptyClusters.remove(name);
        f.ads.send(XdsResourceType.EDS.getTypeUrl());
        await().until(() -> observer.getSnapshot().getEndpoints().get(name).getEndpointsCount() != 0);
    }

    private static void complete(CompletableFuture<String> future, String value) throws Exception {
        // Provider completion restores provider RpcContext; keep it off the consumer/test thread.
        CompletableFuture.runAsync(() -> {
                    try {
                        future.complete(value);
                    } finally {
                        RpcContext.removeContext();
                    }
                })
                .get(2, TimeUnit.SECONDS);
    }

    private static Cluster configured(Fixture f, long interval) throws Exception {
        Cluster cluster = blue(f).getCluster().toBuilder()
                .setOutlierDetection(OutlierDetection.newBuilder()
                        .setInterval(duration(interval))
                        .setBaseEjectionTime(duration(1200))
                        .setMaxEjectionTime(duration(1200))
                        .setMaxEjectionPercent(UInt32Value.of(100))
                        .setEnforcingSuccessRate(UInt32Value.of(0))
                        .setEnforcingFailurePercentage(UInt32Value.of(100))
                        .setFailurePercentageMinimumHosts(UInt32Value.of(1))
                        .setFailurePercentageRequestVolume(UInt32Value.of(1)))
                .build();
        policy(f, cluster);
        return cluster;
    }

    private static Duration duration(long millis) {
        return Duration.newBuilder()
                .setSeconds(millis / 1000)
                .setNanos((int) (millis % 1000) * 1000000)
                .build();
    }

    private static XdsOutlierRuntime runtime(Fixture f) throws Exception {
        return loadBalance(f.consumer).getOutlierRuntime();
    }

    private static XdsOutlierDetector.Snapshot socket(XdsOutlierRuntime runtime, int port) {
        List<XdsOutlierDetector.Snapshot> snapshots = runtime.snapshot();
        return snapshots.stream()
                .filter(snapshot -> snapshot.getAddress().getPort() == port)
                .findFirst()
                .orElseThrow(AssertionError::new);
    }

    private static final class Events implements ClientResponseObserver<String, String> {
        private final LinkedBlockingQueue<Object> values = new LinkedBlockingQueue<>();
        private ClientCallStreamObserver<String> writer;

        public void beforeStart(ClientCallStreamObserver<String> writer) {
            this.writer = writer;
        }

        public void onNext(String value) {
            values.add(value);
        }

        public void onError(Throwable error) {
            values.add(error);
        }

        public void onCompleted() {
            values.add("done");
        }
    }
}

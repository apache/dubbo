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
import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;
import org.apache.dubbo.common.diagnostics.DiagnosticSpan;
import org.apache.dubbo.common.stream.StreamObserver;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.CancellationContext;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;
import org.apache.dubbo.rpc.model.ConsumerModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.apache.dubbo.rpc.model.ServiceMetadata;
import org.apache.dubbo.rpc.protocol.tri.TripleInvoker;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.BootstrapInfo;
import org.apache.dubbo.xds.client.XdsClient;
import org.apache.dubbo.xds.client.XdsClient.ResourceMetadata;
import org.apache.dubbo.xds.client.XdsClient.ResourceWatcher;
import org.apache.dubbo.xds.client.XdsResourceGraph;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.client.XdsResourceType;
import org.apache.dubbo.xds.registry.DiscoveryTarget;
import org.apache.dubbo.xds.registry.XdsEndpoint;
import org.apache.dubbo.xds.security.XdsSecurityRuntime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import com.google.protobuf.Any;
import com.google.protobuf.Message;
import com.google.protobuf.UInt32Value;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.CircuitBreakers;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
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
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.Rds;
import io.grpc.xds.shaded.io.envoyproxy.envoy.type.v3.FractionalPercent;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class XdsAdmissionDiagnosticsTest {
    @Test
    void metadataWithoutRouteUsesAcceptedDispatchVersionsNotLiveClientOrEndpointBirthSnapshot() throws Exception {
        try (Fixture f = new Fixture()) {
            Snapshot birth = f.graph.getSnapshot();
            f.version(XdsResourceType.CDS, "business", "cds-v2");
            f.version(XdsResourceType.EDS, "eds-alias", "eds-v2");
            Snapshot accepted = f.graph.getSnapshot();
            RpcInvocation invocation = f.unary();
            assertNull(invocation.get(XdsRouteSelection.ATTRIBUTE));
            Result result = f.admission.invoke(invocation);
            Map<String, String> start = details(f.event("xds.attempt", "start"));
            assertEquals("pending", f.event("xds.attempt", "start").get("outcome"));
            assertEquals("lds-v1", start.get("ldsVersion"));
            assertEquals("unknown", start.get("rdsVersion"));
            assertEquals("cds-v2", start.get("cdsVersion"));
            assertEquals("eds-v2", start.get("edsVersion"));
            assertEquals(identity(accepted), start.get("configIdentity"));
            assertNotEquals(identity(birth), start.get("configIdentity"));
            assertEquals("127.0.0.1", start.get("endpointHost"));
            assertEquals("17070", start.get("endpointPort"));
            assertEquals("unknown", start.get("securityEpoch"));
            assertEquals("unknown", start.get("attempt"));
            assertEquals(0, f.events("xds.attempt", "terminal").size());
            f.version(XdsResourceType.CDS, "business", "cds-after-dispatch");
            f.response.complete(new AppResponse("payload-secret"));
            result.get(5, TimeUnit.SECONDS);
            assertEquals("cds-v2", details(f.event("xds.attempt", "terminal")).get("cdsVersion"));
            verify(f.client, never()).getResourceMetadata();
            assertEquals("cds-v1", birth.getResourceVersion(XdsResourceType.CDS, "business"));
            assertEquals("cds-v2", accepted.getResourceVersion(XdsResourceType.CDS, "business"));
            f.assertCounts(1, 1, 0, 0);
            assertFalse(f.recorder.snapshot(null, null, 0, 256).toString().contains("payload-secret"));
        }
    }

    @Test
    void retainedRouteAndCurrentDispatchVersionsHaveSeparateProvenanceAndHelperIsUnchanged() throws Exception {
        try (Fixture f = new Fixture()) {
            RpcInvocation invocation = f.unary();
            Snapshot retained = f.graph.getSnapshot();
            Map<String, String> headers = Collections.singletonMap(":path", "/hello");
            XdsRouteSelection selected =
                    new XdsRouteSelection(retained, XdsRouteTable.select(retained, headers), "business", headers);
            invocation.put(XdsRouteSelection.ATTRIBUTE, selected);
            f.publish(XdsResourceType.RDS, "routes", routes("new-route"), "rds-v2");
            f.version(XdsResourceType.CDS, "business", "cds-v2");
            Snapshot current = f.graph.getSnapshot();
            XdsDiagnostics.endpoint(invocation, f.endpoint);
            assertEquals(
                    "cds-v1", details(f.events("xds.endpoint", null).get(0)).get("cdsVersion"));
            f.admission.invoke(invocation);
            Map<String, String> dispatch = details(f.event("xds.attempt", "start"));
            assertEquals(identity(current), dispatch.get("configIdentity"));
            assertEquals("cds-v2", dispatch.get("cdsVersion"));
            assertEquals("rds-v2", dispatch.get("rdsVersion"));
            assertEquals(identity(retained), dispatch.get("routeConfigIdentity"));
            assertEquals("rds-v1", dispatch.get("routeRdsVersion"));
            assertEquals("old-route", dispatch.get("routeName"));
            f.response.complete(new AppResponse("ok"));
            assertEquals("rds-v1", details(f.event("xds.attempt", "terminal")).get("routeRdsVersion"));
            selected.close();
        }
    }

    @Test
    void unaryAsyncSuccessHasExactlyOneTerminalAndNoPrematureSuccess() throws Exception {
        try (Fixture f = new Fixture()) {
            RpcInvocation invocation = f.unary();
            Result result = f.admission.invoke(invocation);
            assertEquals(0, f.events("xds.admission", "terminal").size());
            assertEquals(0, f.events("xds.attempt", "terminal").size());
            assertEquals(1, f.active());
            f.assertCounts(1, 0, 0, 1);
            assertTrue(f.response.complete(new AppResponse("ok")));
            assertFalse(f.response.complete(new AppResponse(new IllegalStateException())));
            assertFalse(result.get(5, TimeUnit.SECONDS).hasException());
            f.assertTerminal("SUCCESS", true);
            f.assertCounts(1, 1, 0, 0);
        }
    }

    @Test
    void unaryAsyncBusinessAndExceptionalFailuresPreserveOriginalErrorsAndOneTerminal() throws Exception {
        for (boolean exceptional : new boolean[] {false, true}) {
            try (Fixture f = new Fixture()) {
                RpcInvocation invocation = f.unary();
                Result result = f.admission.invoke(invocation);
                RuntimeException error = new IllegalStateException("business-secret");
                if (exceptional) f.response.completeExceptionally(error);
                else f.response.complete(new AppResponse(error));
                if (exceptional) {
                    java.util.concurrent.ExecutionException failure = assertThrows(
                            java.util.concurrent.ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
                    assertSame(error, failure.getCause());
                } else {
                    assertSame(error, result.get(5, TimeUnit.SECONDS).getException());
                }
                f.assertTerminal("FAILURE", true);
                f.assertCounts(1, 0, 1, 0);
                assertFalse(f.recorder.snapshot(null, null, 0, 256).toString().contains("business-secret"));
            }
        }
    }

    @Test
    void synchronousDelegateFailureDoesNotDoubleReleaseOrCreateLocalAttempts() throws Exception {
        try (Fixture f = new Fixture()) {
            RuntimeException error = new IllegalStateException("original");
            f.delegate.action = ignored -> {
                throw error;
            };
            RpcInvocation invocation = f.unary();
            assertSame(error, assertThrows(RuntimeException.class, () -> f.admission.invoke(invocation)));
            f.assertTerminal("FAILURE", true);
            f.assertCounts(1, 0, 1, 0);
            assertNull(RpcDiagnostics.attempt(invocation));
        }
    }

    @Test
    void existingLocalAttemptIsReusedAndWireAttemptHeadersNeverCreateOrOverrideCounters() throws Exception {
        try (Fixture f = new Fixture()) {
            RpcInvocation invocation = f.unary();
            RpcDiagnostics.Attempt local = RpcDiagnostics.beginAttempt(f.url, invocation);
            invocation.setAttachment(RpcDiagnostics.ATTEMPT_ID, "forged-wire-attempt");
            invocation.setAttachment("grpc-previous-rpc-attempts", "2147483647");
            f.admission.invoke(invocation);
            f.response.complete(new AppResponse("ok"));
            assertSame(local, RpcDiagnostics.attempt(invocation));
            Map<String, String> terminal = details(f.event("xds.attempt", "terminal"));
            assertEquals(local.getId(), terminal.get("attemptId"));
            assertEquals("1", terminal.get("attempt"));
            assertEquals(1, f.events("attempt.start", null).size());
            assertEquals(0, f.events("attempt.complete", null).size());
            assertFalse(f.recorder.snapshot(null, null, 0, 256).toString().contains("forged-wire-attempt"));
            RpcDiagnostics.call(invocation).complete(null);
            assertEquals("1", details(f.events("call.complete", null).get(0)).get("attempts"));
        }
        try (Fixture f = new Fixture()) {
            RpcInvocation invocation = f.unary();
            invocation.setAttachment(RpcDiagnostics.ATTEMPT_ID, "forged-wire-attempt");
            invocation.setAttachment("grpc-previous-rpc-attempts", "99");
            f.admission.invoke(invocation);
            f.response.complete(new AppResponse("ok"));
            assertNull(RpcDiagnostics.attempt(invocation));
            assertEquals("unknown", details(f.event("xds.attempt", "terminal")).get("attempt"));
            RpcDiagnostics.call(invocation).complete(null);
            assertEquals("0", details(f.events("call.complete", null).get(0)).get("attempts"));
        }
    }

    @Test
    void protocolCreatedLocalAttemptIsUsedForTerminalWithoutAdmissionOwningIt() throws Exception {
        try (Fixture f = new Fixture()) {
            RpcInvocation invocation = f.unary();
            f.delegate.action = call -> {
                RpcDiagnostics.beginAttempt(f.url, call);
                return new AsyncRpcResult(f.response, call);
            };
            f.admission.invoke(invocation);
            DiagnosticSpan local = RpcDiagnostics.attempt(invocation);
            f.response.complete(new AppResponse("ok"));
            assertEquals(
                    local.getId(), details(f.event("xds.attempt", "terminal")).get("attemptId"));
            assertEquals(1, f.events("attempt.start", null).size());
            assertEquals(0, f.events("attempt.complete", null).size());
        }
    }

    @Test
    void streamEstablishmentIsNotTerminalAndOnCloseCompletesExactlyOnce() throws Exception {
        try (Fixture f = new Fixture()) {
            RpcInvocation invocation = f.stream();
            Result result = f.admission.invoke(invocation);
            CancellationContext lifecycle = lifecycle(invocation);
            assertNotNull(lifecycle);
            f.response.complete(new AppResponse("stream-established"));
            result.get(5, TimeUnit.SECONDS);
            assertEquals(0, f.events("xds.attempt", "terminal").size());
            assertEquals(0, f.events("xds.admission", "terminal").size());
            f.assertCounts(1, 0, 0, 1);
            assertEquals(1, f.active());
            f.delegate.onClose(invocation, null);
            f.delegate.onClose(invocation, TriRpcStatus.CANCELLED.asException());
            f.assertTerminal("SUCCESS", true);
            f.assertCounts(1, 1, 0, 0);
        }
    }

    @Test
    void streamEstablishmentFailureAndThrowAfterCancellationReleaseOnce() throws Exception {
        try (Fixture f = new Fixture()) {
            RpcInvocation invocation = f.stream();
            f.admission.invoke(invocation);
            f.response.complete(new AppResponse(new IllegalStateException("establishment-secret")));
            f.assertTerminal("FAILURE", true);
            f.assertCounts(1, 0, 1, 0);
        }
        try (Fixture f = new Fixture()) {
            RpcInvocation invocation = f.stream();
            RuntimeException cancelled = TriRpcStatus.CANCELLED.asException();
            f.delegate.action = call -> {
                lifecycle(call).cancel(cancelled);
                throw cancelled;
            };
            assertSame(cancelled, assertThrows(RuntimeException.class, () -> f.admission.invoke(invocation)));
            f.assertTerminal("CANCELLED", true);
            f.assertCounts(1, 0, 1, 0);
        }
    }

    @Test
    void cancelAndOnCloseRaceHaveOneMatchingDiagnosticStatsAndCircuitTerminal() throws Exception {
        try (Fixture f = new Fixture()) {
            ExecutorService workers = Executors.newFixedThreadPool(2);
            try {
                for (int i = 0; i < 24; i++) {
                    f.response = new CompletableFuture<>();
                    RpcInvocation invocation = f.stream();
                    f.admission.invoke(invocation);
                    f.response.complete(new AppResponse("established"));
                    CountDownLatch start = new CountDownLatch(1);
                    Future<?> cancel = workers.submit(() -> {
                        await(start);
                        lifecycle(invocation).cancel(TriRpcStatus.CANCELLED.asException());
                    });
                    Future<?> close = workers.submit(() -> {
                        await(start);
                        f.delegate.onClose(invocation, null);
                    });
                    start.countDown();
                    cancel.get(5, TimeUnit.SECONDS);
                    close.get(5, TimeUnit.SECONDS);
                    assertEquals(i + 1, f.events("xds.attempt", "terminal").size());
                    assertEquals(i + 1, f.events("xds.admission", "terminal").size());
                    assertEquals(0, f.active());
                }
                XdsLoadStats.Snapshot stats = f.stats.snapshot().get(0);
                long successes = f.events("xds.attempt", "terminal").stream()
                        .filter(event -> event.get("reason").equals("SUCCESS"))
                        .count();
                f.assertCounts(24, successes, 24 - successes, 0);
                assertEquals(24, stats.getSuccessful() + stats.getErrors());
            } finally {
                workers.shutdownNow();
                assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void cancellationInlineDuringListenerRegistrationKeepsDiagnosticStartBeforeTerminal() throws Exception {
        try (Fixture f = new Fixture()) {
            RpcInvocation invocation = f.stream();
            CancellationContext context = new CancellationContext() {
                @Override
                public void addListener(org.apache.dubbo.rpc.CancellationListener listener) {
                    super.addListener(listener);
                    cancel(null);
                }
            };
            invocation.put(TripleInvoker.STREAM_CANCELLATION_ATTRIBUTE, context);
            f.admission.invoke(invocation);
            f.response.complete(new AppResponse("established"));
            List<Map<String, Object>> events = f.events("xds.attempt", null);
            assertEquals(2, events.size());
            assertEquals("start", details(events.get(0)).get("phase"));
            assertEquals("pending", events.get(0).get("outcome"));
            assertEquals("terminal", details(events.get(1)).get("phase"));
            f.assertTerminal("CANCELLED", true);
            // Preserve the existing registration/dispatch and null-cause stats semantics.
            assertEquals(1, f.delegate.calls.get());
            f.assertCounts(1, 1, 0, 0);
        }
    }

    @Test
    void preCancelledStreamHasNoDispatchOrSuccessfulTerminalAndReleasesItsPermit() throws Exception {
        try (Fixture f = new Fixture()) {
            RpcInvocation invocation = f.stream();
            CancellationContext context = new CancellationContext();
            context.cancel(TriRpcStatus.CANCELLED.asException());
            invocation.put(TripleInvoker.STREAM_CANCELLATION_ATTRIBUTE, context);
            assertThrows(RuntimeException.class, () -> f.admission.invoke(invocation));
            f.assertTerminal("CANCELLED", false);
            assertEquals(0, f.delegate.calls.get());
            f.assertCounts(1, 0, 1, 0);
        }
    }

    @Test
    void edsDropAndCircuitRejectionNeverDispatchOrStartAttemptsAndDoNotReleaseOthersPermit() throws Exception {
        try (Fixture f = new Fixture()) {
            ClusterLoadAssignment dropped = f.assignment.toBuilder()
                    .setPolicy(ClusterLoadAssignment.Policy.newBuilder()
                            .addDropOverloads(ClusterLoadAssignment.Policy.DropOverload.newBuilder()
                                    .setCategory("overload")
                                    .setDropPercentage(
                                            FractionalPercent.newBuilder().setNumerator(100))))
                    .build();
            f.publish(XdsResourceType.EDS, "eds-alias", dropped, "drop-v2");
            assertThrows(XdsCircuitBreaker.DropException.class, () -> f.admission.invoke(f.unary()));
            f.assertTerminal("DROP", false);
            assertEquals(0, f.delegate.calls.get());
            f.assertCounts(0, 0, 0, 0);
            assertEquals(1, f.stats.snapshot().get(0).getEdsDrops());
        }
        try (Fixture f = new Fixture();
                XdsCircuitBreaker.Permit held = XdsCircuitBreaker.acquire(f.workload, f.cluster)) {
            assertThrows(XdsCircuitBreaker.DropException.class, () -> f.admission.invoke(f.unary()));
            assertEquals(
                    "CIRCUIT_REJECTED", f.event("xds.admission", "terminal").get("reason"));
            assertEquals(0, f.events("xds.attempt", null).size());
            assertEquals(0, f.delegate.calls.get());
            assertEquals(1, f.active());
            f.assertCounts(0, 0, 0, 0);
            assertEquals(1, f.stats.snapshot().get(0).getCircuitDrops());
            held.close();
            held.close();
            assertEquals(0, f.active());
        }
    }

    @Test
    void removedClusterFailsWithBoundedReasonAndNoDispatch() throws Exception {
        try (Fixture f = new Fixture()) {
            f.watchers.get(key(XdsResourceType.CDS, "business")).onAbsent();
            RuntimeException error = assertThrows(RuntimeException.class, () -> f.admission.invoke(f.unary()));
            assertEquals(TriRpcStatus.Code.UNAVAILABLE, TriRpcStatus.getStatus(error).code);
            f.assertTerminal("CLUSTER_REMOVED", false);
            assertEquals(0, f.delegate.calls.get());
            assertEquals(0, f.active());
        }
    }

    @Test
    void recorderRuntimeAndLinkageFailuresDoNotChangeSuccessFailureOrAccounting() throws Exception {
        for (Throwable diagnosticFailure : new Throwable[] {
            new IllegalStateException("diagnostic-secret"),
            new LinkageError("diagnostic-secret"),
            new AssertionError("diagnostic-secret")
        }) {
            for (boolean failed : new boolean[] {false, true}) {
                try (Fixture f = new Fixture()) {
                    f.recorder = spy(f.recorder);
                    doThrow(diagnosticFailure)
                            .when(f.recorder)
                            .record(anyString(), anyString(), startsWith("xds."), anyString(), anyString(), any());
                    RpcInvocation invocation = f.unary();
                    Result result = f.admission.invoke(invocation);
                    RuntimeException original = new IllegalArgumentException("business-secret");
                    f.response.complete(failed ? new AppResponse(original) : new AppResponse("ok"));
                    Result terminal = result.get(5, TimeUnit.SECONDS);
                    assertEquals(failed, terminal.hasException());
                    if (failed) assertSame(original, terminal.getException());
                    assertEquals(1, f.delegate.calls.get());
                    assertEquals(0, f.active());
                    f.assertCounts(1, failed ? 0 : 1, failed ? 1 : 0, 0);
                    assertFalse(
                            f.recorder.snapshot(null, null, 0, 256).toString().contains("diagnostic-secret"));
                }
            }
        }
    }

    @Test
    void optionalDiagnosticHelperLinkageDoesNotAlterDispatchOrTerminal() throws Exception {
        try (Fixture f = new Fixture();
                MockedStatic<XdsDiagnostics> broken = mockStatic(XdsDiagnostics.class)) {
            broken.when(() -> XdsDiagnostics.admission(
                            any(), any(), any(), anyString(), anyString(), any(), anyBoolean()))
                    .thenThrow(new LinkageError("optional-diagnostic-secret"));
            Result result = f.admission.invoke(f.unary());
            f.response.complete(new AppResponse("ok"));
            assertFalse(result.get(5, TimeUnit.SECONDS).hasException());
            f.assertCounts(1, 1, 0, 0);
            assertEquals(0, f.active());
        }
    }

    @Test
    void projectionIsBoundedScalarOnlyAndDoesNotReadSecretsOrCurrentSecurityEpoch() throws Exception {
        try (Fixture f = new Fixture()) {
            String largeVersion = String.join("", Collections.nCopies(1000, "version"));
            f.version(XdsResourceType.CDS, "business", largeVersion);
            when(f.security.getEpoch()).thenReturn(9000L);
            RpcInvocation invocation = f.unary();
            invocation.setAttachment("authorization", "credential-secret");
            invocation.setAttachment("nonce", "nonce-secret");
            f.admission.invoke(invocation);
            f.response.complete(new AppResponse("payload-secret"));
            for (Map<String, Object> event : f.events(null, null)) {
                if (!((String) event.get("stage")).startsWith("xds.")) continue;
                Map<String, String> projected = details(event);
                assertTrue(projected.size() <= 32);
                for (String value : projected.values())
                    assertTrue(value.length() <= XdsDiagnostics.MAX_IDENTITY_LENGTH);
                assertEquals("unknown", projected.get("securityEpoch"));
                assertEquals("endpoint-captured-unavailable", projected.get("securityEpochSource"));
            }
            assertEquals(
                    largeVersion.substring(0, 256),
                    details(f.event("xds.attempt", "terminal")).get("cdsVersion"));
            verify(f.security, times(1)).getEpoch(); // Endpoint construction only, not projection.
            verify(f.endpoint.getSecurity(), never()).currentCertificate(any());
            String capture = f.recorder.snapshot(null, null, 0, 256).toString();
            for (String secret : new String[] {"credential-secret", "nonce-secret", "payload-secret", largeVersion}) {
                assertFalse(capture.contains(secret));
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private static CancellationContext lifecycle(Invocation invocation) {
        return (CancellationContext) invocation.get(TripleInvoker.STREAM_CANCELLATION_ATTRIBUTE);
    }

    private static String identity(Snapshot snapshot) {
        return "local-snapshot@" + Integer.toHexString(System.identityHashCode(snapshot));
    }

    private static String key(XdsResourceType<?> type, String name) {
        return type.getTypeUrl() + "#" + name;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> details(Map<String, Object> event) {
        return (Map<String, String>) event.get("details");
    }

    public interface Service {
        String hello(String value);

        void stream(String value, StreamObserver<String> observer);
    }

    private static RouteConfiguration routes(String routeName) {
        return RouteConfiguration.newBuilder()
                .setName("routes")
                .addVirtualHosts(VirtualHost.newBuilder()
                        .addDomains("*")
                        .addRoutes(Route.newBuilder()
                                .setName(routeName)
                                .setMatch(RouteMatch.newBuilder().setPrefix("/"))
                                .setRoute(RouteAction.newBuilder().setCluster("business"))))
                .build();
    }

    private static final class Fixture implements AutoCloseable {
        private static final AtomicInteger IDS = new AtomicInteger();
        final FrameworkModel framework = new FrameworkModel();
        final ModuleModel module = framework.newApplication().getDefaultModule();
        final XdsClient client = mock(XdsClient.class);
        final XdsLoadStats stats = new XdsLoadStats();
        final XdsSecurityRuntime security = mock(XdsSecurityRuntime.class);
        final String workload = "admission-diagnostics-" + IDS.incrementAndGet();
        final Map<String, ResourceWatcher<Message>> watchers = new LinkedHashMap<>();
        final Map<String, Consumer<Message>> validators = new LinkedHashMap<>();
        final XdsResourceGraph graph;
        final XdsEndpoint endpoint;
        final ConsumerModel consumer;
        final URL url;
        final MemoryInvoker delegate;
        final XdsAdmissionInvoker<Object> admission;
        final Cluster cluster = Cluster.newBuilder()
                .setName("business")
                .setType(Cluster.DiscoveryType.EDS)
                .setEdsClusterConfig(Cluster.EdsClusterConfig.newBuilder().setServiceName("eds-alias"))
                .setCircuitBreakers(CircuitBreakers.newBuilder()
                        .addThresholds(CircuitBreakers.Thresholds.newBuilder().setMaxRequests(UInt32Value.of(1))))
                .build();
        final ClusterLoadAssignment assignment = ClusterLoadAssignment.newBuilder()
                .setClusterName("eds-alias")
                .addEndpoints(LocalityLbEndpoints.newBuilder()
                        .setLocality(Locality.newBuilder().setZone("zone"))
                        .setLoadBalancingWeight(UInt32Value.of(1))
                        .addLbEndpoints(LbEndpoint.newBuilder()
                                .setLoadBalancingWeight(UInt32Value.of(1))
                                .setEndpoint(Endpoint.newBuilder()
                                        .setAddress(Address.newBuilder()
                                                .setSocketAddress(SocketAddress.newBuilder()
                                                        .setAddress("127.0.0.1")
                                                        .setPortValue(17070))))))
                .build();
        CompletableFuture<AppResponse> response = new CompletableFuture<>();
        DiagnosticRecorder recorder = new DiagnosticRecorder();

        Fixture() throws Exception {
            URL reference = URL.valueOf("tri://127.0.0.1:17070/" + Service.class.getName())
                    .setScopeModel(module);
            ServiceDescriptor descriptor = module.getServiceRepository().registerService(Service.class);
            consumer = new ConsumerModel(
                    reference.getServiceKey(),
                    null,
                    descriptor,
                    module,
                    new ServiceMetadata(),
                    Collections.emptyMap(),
                    Service.class.getClassLoader());
            when(client.getLoadStats()).thenReturn(stats);
            when(client.watch(any(), anyString(), any(), any())).thenAnswer(call -> {
                String name = key(call.getArgument(0), call.getArgument(1));
                watchers.put(name, call.getArgument(2));
                validators.put(name, call.getArgument(3));
                return (AutoCloseable) () -> {
                    watchers.remove(name);
                    validators.remove(name);
                };
            });
            BootstrapInfo bootstrap = mock(BootstrapInfo.class);
            when(bootstrap.clientListenerName(anyString())).thenReturn("listener");
            when(bootstrap.getFingerprint()).thenReturn(workload);
            when(security.getBootstrap()).thenReturn(bootstrap);
            when(security.getEpoch()).thenReturn(7L);
            graph = new XdsResourceGraph(
                    client,
                    bootstrap,
                    new DiscoveryTarget("echo.test.svc.cluster.local", 7070, "tri"),
                    ignored -> {},
                    error -> fail(error));
            publish(
                    XdsResourceType.LDS,
                    "listener",
                    Listener.newBuilder()
                            .setName("listener")
                            .setApiListener(ApiListener.newBuilder()
                                    .setApiListener(Any.pack(HttpConnectionManager.newBuilder()
                                            .setRds(Rds.newBuilder().setRouteConfigName("routes"))
                                            .build())))
                            .build(),
                    "lds-v1");
            publish(XdsResourceType.RDS, "routes", routes("old-route"), "rds-v1");
            publish(XdsResourceType.CDS, "business", cluster, "cds-v1");
            publish(XdsResourceType.EDS, "eds-alias", assignment, "eds-v1");
            Snapshot initial = graph.getSnapshot();
            assertTrue(initial.isReady());
            LocalityLbEndpoints locality = assignment.getEndpoints(0);
            endpoint = new XdsEndpoint(
                    initial, cluster, locality, locality.getLbEndpoints(0), security, graph::getSnapshot);
            url = reference.putAttribute(XdsEndpoint.ATTRIBUTE, endpoint);
            delegate = new MemoryInvoker(url);
            delegate.action = invocation -> new AsyncRpcResult(response, invocation);
            admission = new XdsAdmissionInvoker<>(delegate, endpoint);
            recorder.enableDetailed(url.getServiceKey(), null, 60);
        }

        <T extends Message> void publish(XdsResourceType<T> type, String name, T resource, String version) {
            String key = key(type, name);
            assertNotNull(watchers.get(key), key);
            validators.get(key).accept(resource);
            watchers.get(key).onChanged(resource, metadata(version));
        }

        void version(XdsResourceType<?> type, String name, String version) {
            watchers.get(key(type, name)).onMetadataChanged(metadata(version));
        }

        private ResourceMetadata metadata(String version) {
            ResourceMetadata metadata = mock(ResourceMetadata.class);
            when(metadata.isPresent()).thenReturn(true);
            when(metadata.getVersion()).thenReturn(version);
            when(metadata.getNonce()).thenThrow(new AssertionError("Must not read nonce"));
            return metadata;
        }

        RpcInvocation unary() {
            return invocation(false);
        }

        RpcInvocation stream() {
            return invocation(true);
        }

        private RpcInvocation invocation(boolean streaming) {
            RpcInvocation invocation = new RpcInvocation(
                    streaming ? "stream" : "hello",
                    Service.class.getName(),
                    Service.class.getName(),
                    streaming ? new Class<?>[] {String.class, StreamObserver.class} : new Class<?>[] {String.class},
                    streaming
                            ? new Object[] {"argument-secret", mock(StreamObserver.class)}
                            : new Object[] {"argument-secret"});
            invocation.setServiceModel(consumer);
            assertNotNull(RpcDiagnostics.start(recorder, url.getServiceKey(), invocation, "consumer"));
            return invocation;
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> events(String stage, String phase) {
            List<Map<String, Object>> all = (List<Map<String, Object>>)
                    recorder.snapshot(null, null, 0, 256).get("events");
            List<Map<String, Object>> selected = new ArrayList<>();
            for (Map<String, Object> event : all) {
                if ((stage == null || stage.equals(event.get("stage")))
                        && (phase == null || phase.equals(details(event).get("phase")))) selected.add(event);
            }
            return selected;
        }

        Map<String, Object> event(String stage, String phase) {
            List<Map<String, Object>> matches = events(stage, phase);
            assertEquals(1, matches.size(), stage + " " + phase);
            return matches.get(0);
        }

        void assertTerminal(String reason, boolean dispatched) {
            Map<String, Object> terminal = event("xds.admission", "terminal");
            assertEquals(reason, terminal.get("reason"));
            assertEquals(reason.equals("SUCCESS") ? "success" : "failure", terminal.get("outcome"));
            assertEquals(Boolean.toString(dispatched), details(terminal).get("dispatched"));
            if (dispatched)
                assertEquals(reason, event("xds.attempt", "terminal").get("reason"));
            else assertTrue(events("xds.attempt", null).isEmpty());
            assertEquals(0, active());
        }

        long active() {
            return XdsCircuitBreaker.active(workload, cluster);
        }

        void assertCounts(long issued, long successes, long errors, long inProgress) {
            assertEquals(1, stats.snapshot().size());
            XdsLoadStats.Snapshot snapshot = stats.snapshot().get(0);
            assertEquals(issued, snapshot.getIssued());
            assertEquals(successes, snapshot.getSuccessful());
            assertEquals(errors, snapshot.getErrors());
            assertEquals(inProgress, snapshot.getInProgress());
        }

        @Override
        public void close() {
            admission.destroy();
            graph.close();
            stats.close();
            recorder.destroy();
            framework.destroy();
        }
    }

    private static final class MemoryInvoker implements Invoker<Object> {
        private final URL url;
        private final AtomicInteger calls = new AtomicInteger();
        private Function<Invocation, Result> action;

        private MemoryInvoker(URL url) {
            this.url = url;
        }

        @Override
        public Class<Object> getInterface() {
            return Object.class;
        }

        @Override
        public URL getUrl() {
            return url;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public void destroy() {}

        @Override
        public Result invoke(Invocation invocation) {
            calls.incrementAndGet();
            return action.apply(invocation);
        }

        private void onClose(Invocation invocation, Throwable error) {
            lifecycle(invocation).cancel(error);
        }
    }
}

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
import org.apache.dubbo.common.config.Configuration;
import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;
import org.apache.dubbo.registry.integration.DynamicDirectory;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.PreRoutingRouter.RoutingConflictException;
import org.apache.dubbo.rpc.cluster.Router;
import org.apache.dubbo.rpc.cluster.RouterChain;
import org.apache.dubbo.rpc.cluster.SingleRouterChain;
import org.apache.dubbo.rpc.cluster.router.AbstractRouter;
import org.apache.dubbo.rpc.cluster.router.RouterResult;
import org.apache.dubbo.rpc.cluster.router.RouterSnapshotNode;
import org.apache.dubbo.rpc.cluster.router.RouterSnapshotSwitcher;
import org.apache.dubbo.rpc.cluster.router.condition.ConditionStateRouter;
import org.apache.dubbo.rpc.cluster.router.state.BitList;
import org.apache.dubbo.rpc.cluster.router.state.StateRouter;
import org.apache.dubbo.rpc.cluster.router.tag.TagStateRouter;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;
import org.apache.dubbo.rpc.model.ConsumerModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.apache.dubbo.rpc.model.ServiceMetadata;
import org.apache.dubbo.rpc.protocol.tri.UnaryRetryState;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.BootstrapInfo;
import org.apache.dubbo.xds.client.XdsClient;
import org.apache.dubbo.xds.client.XdsClient.ResourceMetadata;
import org.apache.dubbo.xds.client.XdsClient.ResourceWatcher;
import org.apache.dubbo.xds.client.XdsResourceGraph;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.client.XdsResourceType;
import org.apache.dubbo.xds.registry.DiscoveryTarget;
import org.apache.dubbo.xds.registry.XdsEndpoint;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.google.protobuf.Any;
import com.google.protobuf.Message;
import com.google.protobuf.UInt32Value;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.Address;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.SocketAddress;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.Endpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LocalityLbEndpoints;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.listener.v3.ApiListener;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.listener.v3.Listener;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RetryPolicy;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.Route;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RouteAction;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RouteConfiguration;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RouteMatch;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.VirtualHost;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.WeightedCluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.http.fault.v3.FaultAbort;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.http.fault.v3.HTTPFault;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.HttpFilter;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.Rds;
import io.grpc.xds.shaded.io.envoyproxy.envoy.type.v3.FractionalPercent;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import static org.apache.dubbo.common.constants.CommonConstants.TAG_KEY;
import static org.apache.dubbo.rpc.Constants.FORCE_USE_TAG;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Resource-graph fixtures with deterministic draws, not a live Istio integration test. */
class XdsRouterTest {
    private static final String BLUE = "outbound|7070|blue|echo.test.svc.cluster.local";
    private static final String GREEN = "outbound|7070|green|echo.test.svc.cluster.local";

    @Test
    void unknownCombinationFailsAtReferenceConstruction() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new XdsRouter(URL.valueOf("tri://localhost/Business?xds.router-combination=merge")));
        assertDoesNotThrow(() -> new XdsRouter(URL.valueOf("tri://localhost/Business?xds.router-combination=strict")));
    }

    @Test
    void weighted95And5SelectionPrecedesNativeConditionFilteringInBothPaths() throws Exception {
        for (boolean snapshot : new boolean[] {false, true}) {
            for (long draw : new long[] {94, 95}) {
                try (Fixture f = new Fixture(false)) {
                    ConditionStateRouter<Object> condition =
                            new ConditionStateRouter<>(f.reference, "=> port = 17070", true, true);
                    SingleRouterChain<Object> chain =
                            f.chain(f.reference, Collections.singletonList(condition), Collections.emptyList(), true);
                    RpcInvocation invocation = f.invocation();
                    try (MockedStatic<ThreadLocalRandom> ignored = draw(draw)) {
                        if (draw == 94) {
                            assertEquals(Collections.singletonList(f.blue), f.execute(chain, invocation, snapshot));
                        } else {
                            RoutingConflictException conflict = assertThrows(
                                    RoutingConflictException.class, () -> f.execute(chain, invocation, snapshot));
                            assertTrue(conflict.getMessage().contains("configuration conflict"));
                            assertTrue(conflict.getMessage().contains("ConditionStateRouter"));
                            assertTrue(conflict.getMessage().contains(GREEN));
                        }
                    }
                    XdsRouteSelection selection = f.selection(invocation);
                    assertEquals(draw == 94 ? BLUE : GREEN, selection.getCluster());
                    assertEquals(1, f.graph.getRetainedClusters().get(selection.getCluster()));
                    selection.close();
                    assertTrue(f.graph.getRetainedClusters().isEmpty());
                    assertEquals(2, f.available.size(), "Filtering must not change the registry universe");
                }
            }
        }
    }

    @Test
    void legacyStateFirstFilteringIsNotEquivalentToSelectingThenValidating() throws Exception {
        try (Fixture f = new Fixture(false)) {
            ConditionStateRouter<Object> condition =
                    new ConditionStateRouter<>(f.reference, "=> port = 17070", true, true);
            condition.notify(f.available);
            BitList<Invoker<Object>> legacySubset =
                    condition.route(f.available.clone(), f.reference, f.invocation(), false, null);
            assertEquals(Collections.singletonList(f.blue), legacySubset);
            XdsRouter legacy = new XdsRouter(f.reference);
            RpcInvocation legacyCall = f.invocation();
            try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                assertTrue(legacy.route(legacySubset, f.reference, legacyCall).isEmpty());
            }
            assertEquals(GREEN, f.selection(legacyCall).getCluster());
            f.selection(legacyCall).close();
            RpcInvocation earlyCall = f.invocation();
            SingleRouterChain<Object> chain =
                    f.chain(f.reference, Collections.singletonList(condition), Collections.emptyList(), true);
            try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                assertThrows(RoutingConflictException.class, () -> f.execute(chain, earlyCall, false));
            }
            assertEquals(GREEN, f.selection(earlyCall).getCluster());
            f.selection(earlyCall).close();
        }
    }

    @Test
    void nativeTagConflictCannotTurnASelectedFivePercentClusterIntoTheOtherCluster() throws Exception {
        for (boolean snapshot : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(false)) {
                URL blue = f.blue.getUrl().addParameter(TAG_KEY, "blue");
                URL green = f.green.getUrl().addParameter(TAG_KEY, "green");
                when(f.blue.getUrl()).thenReturn(blue);
                when(f.green.getUrl()).thenReturn(green);
                SingleRouterChain<Object> chain = f.chain(
                        f.reference,
                        Collections.singletonList(new TagStateRouter<>(f.reference)),
                        Collections.emptyList(),
                        true);
                RpcInvocation invocation = f.invocation();
                invocation.setAttachment(TAG_KEY, "blue");
                invocation.setAttachment(FORCE_USE_TAG, "true");
                try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                    RoutingConflictException conflict =
                            assertThrows(RoutingConflictException.class, () -> f.execute(chain, invocation, snapshot));
                    assertTrue(conflict.getMessage().contains("TagStateRouter"));
                }
                assertEquals(GREEN, f.selection(invocation).getCluster());
                f.selection(invocation).close();
            }
        }
    }

    @Test
    void selectedEmptyFivePercentDoesNotRunStateOrFallbackToNinetyFivePercent() throws Exception {
        for (boolean snapshot : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(true)) {
                StateRouter<Object> state = mock(StateRouter.class);
                SingleRouterChain<Object> chain = f.chain(
                        f.reference, Collections.singletonList(state), Collections.singletonList(f.fallback()), false);
                RpcInvocation invocation = f.invocation();
                try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                    assertTrue(f.execute(chain, invocation, snapshot).isEmpty());
                }
                verify(state, never()).route(any(), any(), any(), anyBoolean(), any());
                assertEquals(GREEN, f.selection(invocation).getCluster());
                assertEquals(1, f.graph.getRetainedClusters().get(GREEN));
                f.selection(invocation).close();
            }
        }
    }

    @Test
    void restrictEmptySubsetIsTerminalRatherThanReselectingOrCallingAnOrdinaryFallback() throws Exception {
        for (boolean snapshot : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(false)) {
                URL restrict = f.reference.addParameter(XdsRouter.ROUTER_COMBINATION_KEY, "restrict");
                SingleRouterChain<Object> chain = f.chain(
                        restrict,
                        Collections.singletonList(new ConditionStateRouter<>(restrict, "=> port = 17070", true, true)),
                        Collections.singletonList(f.fallback()),
                        false);
                RpcInvocation invocation = f.invocation();
                try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                    assertTrue(f.execute(chain, invocation, snapshot).isEmpty());
                }
                assertEquals(GREEN, f.selection(invocation).getCluster());
                f.selection(invocation).close();
            }
        }
    }

    @Test
    void ordinaryEarlyStopCannotExpandAcrossClustersOrClearStrictCandidates() throws Exception {
        for (boolean snapshot : new boolean[] {false, true}) {
            for (boolean restrict : new boolean[] {false, true}) {
                try (Fixture f = new Fixture(false)) {
                    URL reference = restrict
                            ? f.reference.addParameter(XdsRouter.ROUTER_COMBINATION_KEY, "restrict")
                            : f.reference;
                    Router terminal = new AbstractRouter(reference) {
                        @Override
                        public <T> RouterResult<Invoker<T>> route(
                                List<Invoker<T>> candidates, URL url, Invocation invocation, boolean print) {
                            if (restrict) candidates.add((Invoker<T>) f.blue);
                            else candidates.clear();
                            return new RouterResult<>(false, candidates, "terminal");
                        }
                    };
                    SingleRouterChain<Object> chain =
                            f.chain(reference, Collections.emptyList(), Collections.singletonList(terminal), true);
                    RpcInvocation invocation = f.invocation();
                    try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                        assertThrows(RoutingConflictException.class, () -> f.execute(chain, invocation, snapshot));
                    }
                    assertEquals(GREEN, f.selection(invocation).getCluster());
                    f.selection(invocation).close();
                }
            }
        }
    }

    @Test
    void restrictPermitsNarrowingButCannotRestoreAnAlreadyRemovedSameClusterEndpoint() throws Exception {
        for (boolean snapshot : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(false)) {
                f.addGreenEndpoint();
                URL restrict = f.reference.addParameter(XdsRouter.ROUTER_COMBINATION_KEY, "restrict");
                StateRouter<Object> condition = new ConditionStateRouter<>(restrict, "=> port = 17071", true, true);
                RpcInvocation allowed = f.invocation();
                try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                    assertEquals(
                            Collections.singletonList(f.green),
                            f.execute(
                                    f.chain(
                                            restrict,
                                            Collections.singletonList(condition),
                                            Collections.emptyList(),
                                            true),
                                    allowed,
                                    snapshot));
                }
                f.selection(allowed).close();
                Router restore = new AbstractRouter(restrict) {
                    @Override
                    public <T> List<Invoker<T>> route(List<Invoker<T>> candidates, URL url, Invocation invocation) {
                        candidates.add((Invoker<T>) f.otherGreen);
                        return candidates;
                    }
                };
                RpcInvocation rejected = f.invocation();
                try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                    SingleRouterChain<Object> chain = f.chain(
                            restrict, Collections.singletonList(condition), Collections.singletonList(restore), true);
                    assertThrows(RoutingConflictException.class, () -> f.execute(chain, rejected, snapshot));
                }
                f.selection(rejected).close();
            }
        }
    }

    @Test
    void retryAndFaultResumeKeepClusterLeaseAndHashAcrossAnAsynchronousRouteUpdate() throws Exception {
        for (boolean snapshot : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(false)) {
                SingleRouterChain<Object> chain =
                        f.chain(f.reference, Collections.emptyList(), Collections.emptyList(), true);
                RpcInvocation invocation = f.invocation();
                try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                    assertEquals(Collections.singletonList(f.green), f.execute(chain, invocation, snapshot));
                }
                XdsRouteSelection original = f.selection(invocation);
                CompletableFuture.runAsync(() -> f.routes(false)).get(5, TimeUnit.SECONDS);
                assertNotSame(original.getSnapshot(), original.getCurrentSnapshot());
                assertEquals(1, f.graph.getRetainedClusters().get(GREEN));
                try (UnaryRetryState retry = new UnaryRetryState()) {
                    invocation.put(UnaryRetryState.ATTRIBUTE, new UnaryRetryState.Attempt(retry));
                    assertEquals(Collections.singletonList(f.green), f.execute(chain, invocation, snapshot));
                    invocation.getAttributes().remove(UnaryRetryState.ATTRIBUTE);
                    invocation.put(XdsFaultExecutor.RESUME_ATTRIBUTE, Boolean.TRUE);
                    assertEquals(Collections.singletonList(f.green), f.execute(chain, invocation, snapshot));
                }
                XdsRouteSelection retained = f.selection(invocation);
                assertEquals(GREEN, retained.getCluster());
                assertSame(original.getRoute(), retained.getRoute());
                assertEquals(original.getRequestHash(), retained.getRequestHash());
                assertEquals(original.getHeaders(), retained.getHeaders());
                assertEquals(1, f.graph.getRetainedClusters().get(GREEN), "Retry must not acquire another lease");
                retained.close();
                assertTrue(f.graph.getRetainedClusters().isEmpty());
                RpcInvocation fresh = f.invocation();
                assertEquals(Collections.singletonList(f.blue), f.execute(chain, fresh, snapshot));
                assertEquals(BLUE, f.selection(fresh).getCluster());
                f.selection(fresh).close();
            }
        }
    }

    @Test
    void snapshotPrintsSelectionBeforeNativeStateRouterWithoutExecutingSelectionAgain() throws Exception {
        try (Fixture f = new Fixture(false)) {
            SingleRouterChain<Object> chain = f.chain(
                    f.reference,
                    Collections.singletonList(new ConditionStateRouter<>(f.reference, "=> port = 17071", true, true)),
                    Collections.emptyList(),
                    true);
            RpcInvocation invocation = f.invocation();
            ThreadLocalRandom random = mock(ThreadLocalRandom.class);
            when(random.nextLong(100)).thenReturn(95L);
            try (MockedStatic<ThreadLocalRandom> mocked = mockStatic(ThreadLocalRandom.class)) {
                mocked.when(ThreadLocalRandom::current).thenReturn(random);
                RouterSnapshotNode<Object> snapshot = chain.buildRouterSnapshot(f.reference, f.available, invocation);
                assertEquals(Collections.singletonList(f.green), snapshot.getChainOutputInvokers());
                assertTrue(snapshot.toString().indexOf("XdsRouter")
                        < snapshot.toString().indexOf("ConditionStateRouter"));
                verify(random, times(1)).nextLong(100);
            }
            assertEquals(1, f.graph.getRetainedClusters().get(GREEN));
            f.selection(invocation).close();
        }
    }

    @Test
    void strictDirectoryRejectionStopsTheRealClusterBeforeFaultRetryOrTransport() throws Exception {
        for (boolean snapshot : new boolean[] {false, true}) {
            for (boolean transientConflict : new boolean[] {false, true}) {
                for (boolean fault : new boolean[] {false, true}) {
                    try (Fixture f = new Fixture(false)) {
                        f.callPolicies(fault);
                        AtomicInteger routed = new AtomicInteger();
                        Router conflicting = new AbstractRouter(f.reference) {
                            @Override
                            public <T> List<Invoker<T>> route(
                                    List<Invoker<T>> candidates, URL url, Invocation invocation) {
                                if (routed.incrementAndGet() == 1 || !transientConflict) {
                                    candidates.clear();
                                }
                                return candidates;
                            }
                        };
                        TestDynamicDirectory directory = f.directory(conflicting);
                        Invoker<Object> cluster = new XdsCluster().join(directory, false);
                        try (MockedConstruction<XdsFaultExecutor> faults = mockConstruction(XdsFaultExecutor.class);
                                MockedConstruction<XdsRetryExecutor> retries =
                                        mockConstruction(XdsRetryExecutor.class)) {
                            RpcContext.getServiceContext().setNeedPrintRouterSnapshot(snapshot);
                            RpcInvocation rejected = f.invocation();
                            try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                                RoutingConflictException conflict =
                                        assertThrows(RoutingConflictException.class, () -> cluster.invoke(rejected));
                                assertTrue(conflict.getMessage().contains(GREEN));
                            }
                            XdsRouteSelection selected = f.selection(rejected);
                            assertNotNull(selected, "Reject after xDS has already selected a cluster");
                            assertNotNull(selected.getRoute().getRetryPolicy());
                            assertEquals(
                                    fault,
                                    !selected.getRoute()
                                            .getFaultPolicies(selected.getSnapshot(), GREEN)
                                            .isEmpty());
                            assertEquals(1, routed.get(), "Rejected calls must not be listed again for fault or retry");
                            assertTrue(faults.constructed().isEmpty(), "Rejected calls must not enter fault execution");
                            assertTrue(
                                    retries.constructed().isEmpty(), "Rejected calls must not enter retry execution");
                            verify(f.blue, never()).invoke(any());
                            verify(f.green, never()).invoke(any());
                            assertTrue(
                                    f.graph.getRetainedClusters().isEmpty(),
                                    "Cluster releases the rejected call's lease");

                            // Only an explicit fresh call can observe the router's next non-conflicting result.
                            RpcInvocation fresh = f.invocation();
                            try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                                if (transientConflict) {
                                    assertEquals(Collections.singletonList(f.green), directory.list(fresh));
                                } else {
                                    assertThrows(RoutingConflictException.class, () -> directory.list(fresh));
                                }
                            } finally {
                                f.selection(fresh).close();
                            }
                            assertEquals(2, routed.get());
                        } finally {
                            RpcContext.getServiceContext().setNeedPrintRouterSnapshot(false);
                            cluster.destroy();
                        }
                    }
                }
            }
        }
    }

    @Test
    void nonConflictRoutingFailureKeepsTheOrdinaryRpcExceptionType() throws Exception {
        try (Fixture f = new Fixture(false)) {
            when(f.blue.getUrl()).thenReturn(URL.valueOf("dubbo://localhost/Business"));
            assertThrowsExactly(RpcException.class, () -> new XdsRouter(f.reference)
                    .route(Collections.singletonList(f.blue), f.reference, f.invocation()));
        }
    }

    @Test
    void detailedChainEventsCorrelateConfigurationAndOneRouteAcrossRetryAndFaultResume() throws Exception {
        for (boolean snapshot : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(false)) {
                DiagnosticRecorder recorder = detailed(f);
                SingleRouterChain<Object> chain =
                        f.chain(f.reference, Collections.emptyList(), Collections.emptyList(), true);
                RpcInvocation invocation = f.invocation();
                RpcDiagnostics.Call call = RpcDiagnostics.start(f.reference, invocation, "consumer");
                assertNotNull(call);
                try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                    assertEquals(Collections.singletonList(f.green), f.execute(chain, invocation, snapshot));
                }
                XdsRouteSelection original = f.selection(invocation);
                Map<String, String> configuration = details(xdsEvents(recorder).get(0));
                Map<String, String> route = details(xdsEvents(recorder).get(1));
                assertEquals(Arrays.asList("xds.configuration", "xds.route"), stages(xdsEvents(recorder)));
                assertEquals(call.getId(), configuration.get("callId"));
                assertEquals(call.getId(), route.get("callId"));
                assertEquals(configuration.get("configIdentity"), route.get("configIdentity"));
                assertEquals("unknown", route.get("resourceVersion"));
                for (String key : Arrays.asList("ldsVersion", "rdsVersion", "cdsVersion", "edsVersion")) {
                    assertEquals("unknown", route.get(key), "Legacy callbacks provide no ADS version evidence");
                }
                assertEquals("tri://echo.test.svc.cluster.local:7070", route.get("target"));
                assertEquals("tri", route.get("metadataProtocol"));
                assertEquals("0", route.get("routeIndex"));
                assertEquals(GREEN, route.get("cluster"));
                f.routes(false);
                ThreadLocalRandom random = mock(ThreadLocalRandom.class);
                try (UnaryRetryState retry = new UnaryRetryState();
                        MockedStatic<ThreadLocalRandom> mocked = mockStatic(ThreadLocalRandom.class)) {
                    mocked.when(ThreadLocalRandom::current).thenReturn(random);
                    // The existing attempt span must preserve the same logical call identity.
                    Invocation attempt = RpcDiagnostics.copyForAttempt(invocation);
                    RpcDiagnostics.beginAttempt(f.reference, attempt);
                    attempt.put(UnaryRetryState.ATTRIBUTE, new UnaryRetryState.Attempt(retry));
                    assertEquals(Collections.singletonList(f.green), f.execute(chain, attempt, snapshot));
                    attempt.getAttributes().remove(UnaryRetryState.ATTRIBUTE);
                    attempt.put(XdsFaultExecutor.RESUME_ATTRIBUTE, Boolean.TRUE);
                    assertEquals(Collections.singletonList(f.green), f.execute(chain, attempt, snapshot));
                    verifyNoInteractions(random);
                    XdsDiagnostics.route(attempt, f.selection(attempt));
                    assertSame(original.getRoute(), f.selection(attempt).getRoute());
                }
                List<Map<String, Object>> events = xdsEvents(recorder);
                assertEquals(
                        Arrays.asList("xds.configuration", "xds.route", "xds.resume", "xds.resume"), stages(events));
                for (int index = 2; index < events.size(); index++) {
                    Map<String, String> resumed = details(events.get(index));
                    assertEquals(call.getId(), resumed.get("callId"));
                    assertNotNull(resumed.get("attemptId"));
                    assertEquals(GREEN, resumed.get("cluster"));
                    assertEquals(route.get("routeIdentity"), resumed.get("routeIdentity"));
                    assertNotEquals(route.get("configIdentity"), resumed.get("configIdentity"));
                    assertEquals("-1", resumed.get("routeIndex"));
                }
                assertEquals(1, f.graph.getRetainedClusters().get(GREEN));
                original.close();
            }
        }
    }

    @Test
    void capturePolicySuppressesSuccessfulStagesButAlwaysRecordsTerminalConflict() throws Exception {
        for (boolean snapshot : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(false)) {
                DiagnosticRecorder recorder = DiagnosticRecorder.get(f.module.getApplicationModel());
                SingleRouterChain<Object> chain = f.chain(
                        f.reference,
                        Collections.singletonList(
                                new ConditionStateRouter<>(f.reference, "=> port = 17070", true, true)),
                        Collections.emptyList(),
                        true);
                RpcInvocation invocation = f.invocation();
                RpcDiagnostics.start(f.reference, invocation, "consumer");
                try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                    assertThrowsExactly(RoutingConflictException.class, () -> f.execute(chain, invocation, snapshot));
                }
                List<Map<String, Object>> events = xdsEvents(recorder);
                assertEquals(Collections.singletonList("xds.route"), stages(events));
                assertEquals("failure", events.get(0).get("outcome"));
                assertEquals("ROUTER_CONFLICT", events.get(0).get("reason"));
                assertEquals(GREEN, details(events.get(0)).get("cluster"));
                f.selection(invocation).close();
                RpcInvocation fresh = f.invocation();
                RpcDiagnostics.start(f.reference, fresh, "consumer");
                try (MockedStatic<ThreadLocalRandom> ignored = draw(94)) {
                    assertEquals(Collections.singletonList(f.blue), f.execute(chain, fresh, snapshot));
                }
                assertEquals(1, xdsEvents(recorder).size());
                f.selection(fresh).close();
            }
        }
    }

    @Test
    void disabledDiagnosticsAndThrowingRecorderDoNotChangeChainResultsOrTerminalContract() throws Exception {
        for (int mode = 0; mode < 3; mode++) {
            try (Fixture f = new Fixture(false)) {
                DiagnosticRecorder recorder = DiagnosticRecorder.get(f.module.getApplicationModel());
                if (mode == 0) {
                    Configuration disabled = mock(Configuration.class);
                    when(disabled.getBoolean(anyString(), anyBoolean()))
                            .thenAnswer(call -> !"dubbo.diagnostics.enabled".equals(call.getArgument(0))
                                    && (Boolean) call.getArgument(1));
                    recorder.configure(disabled);
                } else {
                    recorder = spy(recorder);
                    recorder.enableDetailed(f.reference.getServiceKey(), "hello", 60);
                    Throwable failure = mode == 1
                            ? new IllegalStateException("recorder-secret")
                            : new NoClassDefFoundError("recorder-secret");
                    doThrow(failure)
                            .when(recorder)
                            .record(anyString(), anyString(), startsWith("xds."), anyString(), anyString(), any());
                }
                RpcInvocation success = f.invocation();
                RpcDiagnostics.start(recorder, f.reference.getServiceKey(), success, "consumer");
                SingleRouterChain<Object> chain =
                        f.chain(f.reference, Collections.emptyList(), Collections.emptyList(), true);
                try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                    assertEquals(Collections.singletonList(f.green), f.execute(chain, success, false));
                }
                f.selection(success).close();
                RpcInvocation rejected = f.invocation();
                RpcDiagnostics.start(recorder, f.reference.getServiceKey(), rejected, "consumer");
                SingleRouterChain<Object> conflict = f.chain(
                        f.reference,
                        Collections.singletonList(
                                new ConditionStateRouter<>(f.reference, "=> port = 17070", true, true)),
                        Collections.emptyList(),
                        true);
                try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                    RoutingConflictException error = assertThrowsExactly(
                            RoutingConflictException.class, () -> f.execute(conflict, rejected, false));
                    assertTrue(error.getMessage().contains(GREEN));
                }
                f.selection(rejected).close();
                assertTrue(xdsEvents(recorder).isEmpty());
                assertFalse(recorder.snapshot(null, null, 0, 256).toString().contains("recorder-secret"));
            }
        }
    }

    @Test
    void terminalNoRouteAndNoListenerAreFiniteAndDoNotRetainLeases() throws Exception {
        for (boolean noListener : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(false)) {
                DiagnosticRecorder recorder = detailed(f);
                if (noListener) {
                    Snapshot unavailable = mock(Snapshot.class);
                    when(unavailable.getTarget())
                            .thenReturn(f.graph.getSnapshot().getTarget());
                    XdsEndpoint endpoint = mock(XdsEndpoint.class);
                    when(endpoint.getTarget()).thenReturn(f.graph.getSnapshot().getTarget());
                    when(endpoint.getSnapshot()).thenReturn(unavailable);
                    URL endpointUrl = f.blue.getUrl().putAttribute(XdsEndpoint.ATTRIBUTE, endpoint);
                    when(f.blue.getUrl()).thenReturn(endpointUrl);
                    f.available = new BitList<>(Collections.singletonList(f.blue));
                } else {
                    Listener listener = f.graph.getSnapshot().getListener();
                    HttpConnectionManager hcm =
                            listener.getApiListener().getApiListener().unpack(HttpConnectionManager.class);
                    RouteConfiguration routes = hcm.getRouteConfig();
                    VirtualHost host = routes.getVirtualHosts(0);
                    Route route = host.getRoutes(0).toBuilder()
                            .setMatch(RouteMatch.newBuilder().setPrefix("/unmatched/"))
                            .build();
                    f.publish(
                            XdsResourceType.LDS,
                            "listener",
                            listener.toBuilder()
                                    .setApiListener(ApiListener.newBuilder()
                                            .setApiListener(Any.pack(hcm.toBuilder()
                                                    .setRouteConfig(routes.toBuilder()
                                                            .setVirtualHosts(
                                                                    0,
                                                                    host.toBuilder()
                                                                            .setRoutes(0, route)))
                                                    .build())))
                                    .build());
                }
                RpcInvocation invocation = f.invocation();
                RpcDiagnostics.start(f.reference, invocation, "consumer");
                SingleRouterChain<Object> chain =
                        f.chain(f.reference, Collections.emptyList(), Collections.emptyList(), true);
                assertThrowsExactly(RpcException.class, () -> f.execute(chain, invocation, false));
                List<Map<String, Object>> events = xdsEvents(recorder);
                assertEquals(Arrays.asList("xds.configuration", "xds.route"), stages(events));
                assertEquals(
                        noListener ? "NO_LISTENER" : "NO_ROUTE", events.get(1).get("reason"));
                assertEquals("failure", events.get(1).get("outcome"));
                assertNull(f.selection(invocation));
                assertTrue(f.graph.getRetainedClusters().isEmpty());
            }
        }
    }

    @Test
    void headersFaultHeadersArgumentsAndExceptionSecretsNeverEnterEvents() throws Exception {
        try (Fixture f = new Fixture(false)) {
            DiagnosticRecorder recorder = detailed(f);
            RpcInvocation invocation = f.invocation();
            invocation.getArguments()[0] = "argument-secret";
            invocation.setAttachment("authorization", "Bearer token-secret");
            invocation.setAttachment("x-private-header", "header-secret");
            invocation.setAttachment("x-envoy-fault-abort-request", "fault-secret");
            RpcDiagnostics.start(f.reference, invocation, "consumer");
            SingleRouterChain<Object> chain =
                    f.chain(f.reference, Collections.emptyList(), Collections.emptyList(), true);
            try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                assertEquals(Collections.singletonList(f.green), f.execute(chain, invocation, false));
            }
            XdsRouteSelection selected = f.selection(invocation);
            assertTrue(selected.getHeaders().containsValue("Bearer token-secret"));
            assertTrue(selected.getFaultHeaders().containsValue("fault-secret"));
            RoutingConflictException conflict =
                    assertThrowsExactly(RoutingConflictException.class, () -> new XdsRouter(f.reference)
                            .validateCandidates(
                                    Collections.singletonList(f.green),
                                    Collections.emptyList(),
                                    f.reference,
                                    invocation,
                                    "exception-secret"));
            assertTrue(conflict.getMessage().contains("exception-secret"));
            String captured = recorder.snapshot(null, null, 0, 256).toString();
            for (String secret : Arrays.asList(
                    "argument-secret", "token-secret", "header-secret", "fault-secret", "exception-secret")) {
                assertFalse(captured.contains(secret), secret);
            }
            for (Map<String, Object> event : xdsEvents(recorder)) {
                assertFalse(details(event).containsKey("headers"));
                assertFalse(details(event).containsKey("faultHeaders"));
            }
            selected.close();
        }
    }

    @Test
    void projectionBoundsLargeNamesAndCannotReadHeaderMapsOrProtobufText() throws Exception {
        try (Fixture f = new Fixture(false)) {
            DiagnosticRecorder recorder = detailed(f);
            RpcInvocation invocation = f.invocation();
            RpcDiagnostics.start(f.reference, invocation, "consumer");
            String large = String.join("", Collections.nCopies(10000, "name"));
            Route route = Route.newBuilder().setName(large).build();
            XdsRouteTable.Match match = mock(XdsRouteTable.Match.class);
            when(match.getRoute()).thenReturn(route);
            XdsRouteSelection selected = mock(XdsRouteSelection.class);
            when(selected.getSnapshot()).thenReturn(f.graph.getSnapshot());
            when(selected.getRoute()).thenReturn(match);
            when(selected.getCluster()).thenReturn(large);
            XdsDiagnostics.route(invocation, selected);
            Map<String, String> evidence = details(xdsEvents(recorder).get(0));
            assertEquals(
                    XdsDiagnostics.MAX_IDENTITY_LENGTH, evidence.get("cluster").length());
            assertEquals(
                    XdsDiagnostics.MAX_IDENTITY_LENGTH,
                    evidence.get("routeName").length());
            assertEquals("-1", evidence.get("routeIndex"));
            verify(selected, never()).getHeaders();
            verify(selected, never()).getFaultHeaders();
            assertFalse(recorder.snapshot(null, null, 0, 256).toString().contains(large));
        }
    }

    @Test
    void optionalEndpointProjectionIsScalarOnlyAndNotEmittedByRouting() throws Exception {
        try (Fixture f = new Fixture(false)) {
            DiagnosticRecorder recorder = spy(detailed(f));
            List<String> allowed = Arrays.asList(
                    "diagnosticId",
                    "service",
                    "method",
                    "side",
                    "parentCallId",
                    "parentAttemptId",
                    "traceId",
                    "spanId",
                    "callId",
                    "configIdentity",
                    "routeGeneration",
                    "resourceVersion",
                    "ldsVersion",
                    "rdsVersion",
                    "cdsVersion",
                    "edsVersion",
                    "target",
                    "metadataProtocol",
                    "cluster",
                    "routeName",
                    "routeIndex",
                    "routeIdentity",
                    "endpointHost",
                    "endpointPort",
                    "securityEpoch",
                    "securityEpochSource");
            doAnswer(call -> {
                        Map<String, ?> projected = call.getArgument(5);
                        assertTrue(projected.size() <= allowed.size());
                        for (Map.Entry<String, ?> field : projected.entrySet()) {
                            assertTrue(allowed.contains(field.getKey()), field.getKey());
                            assertTrue(field.getValue() instanceof String
                                    || field.getValue() instanceof Number
                                    || field.getValue() instanceof Boolean);
                            if (field.getValue() instanceof String)
                                assertTrue(((String) field.getValue()).length() <= XdsDiagnostics.MAX_IDENTITY_LENGTH);
                        }
                        return call.callRealMethod();
                    })
                    .when(recorder)
                    .record(anyString(), anyString(), startsWith("xds."), anyString(), anyString(), any());
            RpcInvocation invocation = f.invocation();
            RpcDiagnostics.start(recorder, f.reference.getServiceKey(), invocation, "consumer");
            SingleRouterChain<Object> chain =
                    f.chain(f.reference, Collections.emptyList(), Collections.emptyList(), true);
            try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                assertEquals(Collections.singletonList(f.green), f.execute(chain, invocation, false));
            }
            assertEquals(Arrays.asList("xds.configuration", "xds.route"), stages(xdsEvents(recorder)));
            assertEquals(
                    String.valueOf(f.selection(invocation).getSnapshot().getRouteGeneration()),
                    details(xdsEvents(recorder).get(1)).get("routeGeneration"));
            XdsEndpoint endpoint = spy((XdsEndpoint) f.green.getUrl().getAttribute(XdsEndpoint.ATTRIBUTE));
            XdsDiagnostics.endpoint(invocation, endpoint);
            Map<String, String> evidence = details(xdsEvents(recorder).get(2));
            assertEquals("127.0.0.1", evidence.get("endpointHost"));
            assertEquals("17071", evidence.get("endpointPort"));
            assertFalse(
                    evidence.containsKey("securityEpoch"),
                    "No epoch is invented for an endpoint without a security runtime");
            verify(endpoint, never()).getCertificate();
            verify(endpoint, never()).identity();
            doThrow(new LinkageError("projection-secret")).when(endpoint).getHost();
            assertDoesNotThrow(() -> XdsDiagnostics.endpoint(invocation, endpoint));
            assertDoesNotThrow(() -> XdsDiagnostics.endpoint(invocation, null));
            assertEquals(3, xdsEvents(recorder).size());
            assertFalse(recorder.snapshot(null, null, 0, 256).toString().contains("projection-secret"));
            f.selection(invocation).close();
        }
    }

    @Test
    void resumeAfterLeaseClosureReportsUnavailableConfigurationWithoutReselecting() throws Exception {
        try (Fixture f = new Fixture(false)) {
            DiagnosticRecorder recorder = detailed(f);
            RpcInvocation invocation = f.invocation();
            RpcDiagnostics.start(f.reference, invocation, "consumer");
            SingleRouterChain<Object> chain =
                    f.chain(f.reference, Collections.emptyList(), Collections.emptyList(), true);
            try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                assertEquals(Collections.singletonList(f.green), f.execute(chain, invocation, false));
            }
            XdsRouteSelection original = f.selection(invocation);
            original.close();
            invocation.put(XdsFaultExecutor.RESUME_ATTRIBUTE, Boolean.TRUE);
            ThreadLocalRandom random = mock(ThreadLocalRandom.class);
            try (MockedStatic<ThreadLocalRandom> mocked = mockStatic(ThreadLocalRandom.class)) {
                mocked.when(ThreadLocalRandom::current).thenReturn(random);
                assertTrue(f.execute(chain, invocation, false).isEmpty());
                verifyNoInteractions(random);
            }
            assertSame(original, f.selection(invocation));
            List<Map<String, Object>> events = xdsEvents(recorder);
            assertEquals(Arrays.asList("xds.configuration", "xds.route", "xds.route"), stages(events));
            assertEquals("NO_CONFIGURATION", events.get(2).get("reason"));
            assertEquals("failure", events.get(2).get("outcome"));
            assertEquals(GREEN, details(events.get(2)).get("cluster"));
            assertTrue(f.graph.getRetainedClusters().isEmpty());
        }
    }

    @Test
    void unrelatedRoutingExceptionPropagatesUnchangedWithoutCapturingItsMessage() throws Exception {
        try (Fixture f = new Fixture(false)) {
            DiagnosticRecorder recorder = detailed(f);
            RpcInvocation invocation = f.invocation();
            RpcDiagnostics.start(f.reference, invocation, "consumer");
            Snapshot broken = mock(Snapshot.class);
            when(broken.getListener()).thenReturn(f.graph.getSnapshot().getListener());
            when(broken.getRoutes()).thenReturn(f.graph.getSnapshot().getRoutes());
            RpcException original = new RpcException("sensitive-exception-message");
            when(broken.retainCluster(any())).thenThrow(original);
            XdsEndpoint endpoint = mock(XdsEndpoint.class);
            when(endpoint.getTarget()).thenReturn(f.graph.getSnapshot().getTarget());
            when(endpoint.getSnapshot()).thenReturn(broken);
            URL endpointUrl = f.blue.getUrl().putAttribute(XdsEndpoint.ATTRIBUTE, endpoint);
            when(f.blue.getUrl()).thenReturn(endpointUrl);
            f.available = new BitList<>(Collections.singletonList(f.blue));
            SingleRouterChain<Object> chain =
                    f.chain(f.reference, Collections.emptyList(), Collections.emptyList(), true);
            assertSame(original, assertThrows(RpcException.class, () -> f.execute(chain, invocation, false)));
            assertFalse(recorder.snapshot(null, null, 0, 256).toString().contains("sensitive-exception-message"));
        }
    }

    @Test
    void applicationRecordersKeepCallAndConfigurationEventsIsolated() throws Exception {
        try (Fixture first = new Fixture(false);
                Fixture second = new Fixture(false)) {
            DiagnosticRecorder firstRecorder = detailed(first);
            DiagnosticRecorder secondRecorder = detailed(second);
            assertNotSame(firstRecorder, secondRecorder);
            RpcInvocation firstCall = first.invocation();
            RpcInvocation secondCall = second.invocation();
            RpcDiagnostics.Call firstSpan = RpcDiagnostics.start(first.reference, firstCall, "consumer");
            RpcDiagnostics.Call secondSpan = RpcDiagnostics.start(second.reference, secondCall, "consumer");
            try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                first.execute(
                        first.chain(first.reference, Collections.emptyList(), Collections.emptyList(), true),
                        firstCall,
                        false);
                assertEquals(2, xdsEvents(firstRecorder).size());
                assertTrue(xdsEvents(secondRecorder).isEmpty());
                second.execute(
                        second.chain(second.reference, Collections.emptyList(), Collections.emptyList(), true),
                        secondCall,
                        false);
            }
            for (Map<String, Object> event : xdsEvents(firstRecorder))
                assertEquals(firstSpan.getId(), details(event).get("callId"));
            for (Map<String, Object> event : xdsEvents(secondRecorder))
                assertEquals(secondSpan.getId(), details(event).get("callId"));
            assertNotEquals(
                    details(xdsEvents(firstRecorder).get(0)).get("configIdentity"),
                    details(xdsEvents(secondRecorder).get(0)).get("configIdentity"));
            first.selection(firstCall).close();
            second.selection(secondCall).close();
        }
    }

    @Test
    void diagnosticsUseOnlySelectedCapturedVersionsAndPreserveRetainedCallEvidence() throws Exception {
        try (Fixture f = new Fixture(false)) {
            DiagnosticRecorder recorder = detailed(f);
            RouteConfiguration routes = f.graph.getSnapshot().getRoutes().get("routes");
            ResourceMetadata lds = versionMetadata("lds-v1");
            ResourceMetadata rds = versionMetadata("rds-v2");
            ResourceMetadata cds = versionMetadata("green-cds-v3");
            String longVersion = String.join("", Collections.nCopies(10000, "version"));
            ResourceMetadata eds = versionMetadata(longVersion);
            Listener listener = Listener.newBuilder()
                    .setName("listener")
                    .setStatPrefix("payload-secret")
                    .setApiListener(ApiListener.newBuilder()
                            .setApiListener(Any.pack(HttpConnectionManager.newBuilder()
                                    .setRds(Rds.newBuilder().setRouteConfigName("routes"))
                                    .build())))
                    .build();
            f.publish(XdsResourceType.LDS, "listener", listener, lds);
            f.publish(XdsResourceType.RDS, "routes", routes, rds);
            f.publish(XdsResourceType.CDS, BLUE, cluster(BLUE), versionMetadata("unselected-blue-version"));
            Cluster green = cluster(GREEN).toBuilder()
                    .setEdsClusterConfig(Cluster.EdsClusterConfig.newBuilder().setServiceName("green-eds-alias"))
                    .build();
            f.publish(XdsResourceType.CDS, GREEN, green, cds);
            f.publish(XdsResourceType.EDS, "green-eds-alias", assignment("green-eds-alias", 17071), eds);
            f.publish(XdsResourceType.EDS, BLUE, assignment(BLUE, 17070), versionMetadata("unselected-blue-eds"));
            Snapshot refreshed = f.graph.getSnapshot();
            LocalityLbEndpoints locality =
                    refreshed.getEndpoints().get("green-eds-alias").getEndpoints(0);
            XdsEndpoint endpoint =
                    new XdsEndpoint(refreshed, green, locality, locality.getLbEndpoints(0), null, f.graph::getSnapshot);
            URL refreshedGreen = f.green.getUrl().putAttribute(XdsEndpoint.ATTRIBUTE, endpoint);
            when(f.green.getUrl()).thenReturn(refreshedGreen);
            RpcInvocation invocation = f.invocation();
            RpcDiagnostics.start(f.reference, invocation, "consumer");
            SingleRouterChain<Object> chain =
                    f.chain(f.reference, Collections.emptyList(), Collections.emptyList(), true);
            try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                assertEquals(Collections.singletonList(f.green), f.execute(chain, invocation, false));
            }
            XdsRouteSelection selected = f.selection(invocation);
            Map<String, String> configuration = details(xdsEvents(recorder).get(0));
            Map<String, String> evidence = details(xdsEvents(recorder).get(1));
            assertEquals("lds-v1", configuration.get("resourceVersion"));
            assertEquals("unknown", configuration.get("cdsVersion"));
            assertEquals("lds-v1", evidence.get("ldsVersion"));
            assertEquals("rds-v2", evidence.get("rdsVersion"));
            assertEquals("green-cds-v3", evidence.get("cdsVersion"));
            assertEquals("green-cds-v3", evidence.get("resourceVersion"));
            assertEquals(longVersion.substring(0, XdsDiagnostics.MAX_IDENTITY_LENGTH), evidence.get("edsVersion"));
            assertTrue(evidence.get("configIdentity").startsWith("local-snapshot@"));
            Snapshot old = selected.getSnapshot();
            ResourceMetadata advanced = versionMetadata("green-cds-v4");
            f.watchers.get(XdsResourceType.CDS.getTypeUrl() + "#" + GREEN).onMetadataChanged(advanced);
            assertEquals("green-cds-v4", f.graph.getSnapshot().getResourceVersion(XdsResourceType.CDS, GREEN));
            RpcInvocation retained = f.invocation();
            RpcDiagnostics.start(f.reference, retained, "consumer");
            XdsDiagnostics.route(retained, selected);
            assertEquals("green-cds-v3", details(xdsEvents(recorder).get(2)).get("cdsVersion"));
            assertEquals("green-cds-v3", old.getResourceVersion(XdsResourceType.CDS, GREEN));
            for (ResourceMetadata metadata : Arrays.asList(lds, rds, cds, eds, advanced)) {
                verify(metadata, never()).getNonce();
                verify(metadata, never()).getRejection();
                verify(metadata, never()).getRejectedVersion();
            }
            String captured = recorder.snapshot(null, null, 0, 256).toString();
            for (String excluded : Arrays.asList(
                    "nonce-secret",
                    "rejection-secret",
                    "payload-secret",
                    "unselected-blue-version",
                    "unselected-blue-eds",
                    longVersion)) {
                assertFalse(captured.contains(excluded), excluded.substring(0, Math.min(40, excluded.length())));
            }
            selected.close();
        }
    }

    @Test
    void inlineRoutesDoNotInventRdsVersionFromLdsOrLocalConfigurationIdentity() throws Exception {
        try (Fixture f = new Fixture(false)) {
            DiagnosticRecorder recorder = detailed(f);
            Listener listener = f.graph.getSnapshot().getListener().toBuilder()
                    .setName("listener")
                    .build();
            f.publish(XdsResourceType.LDS, "listener", listener, versionMetadata("inline-lds"));
            RpcInvocation invocation = f.invocation();
            RpcDiagnostics.start(f.reference, invocation, "consumer");
            try (MockedStatic<ThreadLocalRandom> ignored = draw(95)) {
                f.execute(
                        f.chain(f.reference, Collections.emptyList(), Collections.emptyList(), true),
                        invocation,
                        false);
            }
            Map<String, String> evidence = details(xdsEvents(recorder).get(1));
            assertEquals("inline-lds", evidence.get("ldsVersion"));
            assertEquals("unknown", evidence.get("rdsVersion"));
            assertEquals("unknown", evidence.get("resourceVersion"));
            f.selection(invocation).close();
        }
    }

    private static ResourceMetadata versionMetadata(String version) {
        ResourceMetadata metadata = mock(ResourceMetadata.class);
        when(metadata.isPresent()).thenReturn(true);
        when(metadata.getVersion()).thenReturn(version);
        when(metadata.getNonce()).thenReturn("nonce-secret");
        when(metadata.getRejection()).thenReturn("rejection-secret");
        return metadata;
    }

    private static DiagnosticRecorder detailed(Fixture fixture) {
        DiagnosticRecorder recorder = DiagnosticRecorder.get(fixture.module.getApplicationModel());
        recorder.enableDetailed(fixture.reference.getServiceKey(), "hello", 60);
        return recorder;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> xdsEvents(DiagnosticRecorder recorder) {
        List<Map<String, Object>> result = new ArrayList<>();
        List<Map<String, Object>> events = (List<Map<String, Object>>)
                recorder.snapshot(null, null, 0, 256).get("events");
        for (Map<String, Object> event : events) {
            if (((String) event.get("stage")).startsWith("xds.")) result.add(event);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> details(Map<String, Object> event) {
        return (Map<String, String>) event.get("details");
    }

    private static List<String> stages(List<Map<String, Object>> events) {
        List<String> result = new ArrayList<>();
        for (Map<String, Object> event : events) result.add((String) event.get("stage"));
        return result;
    }

    private static MockedStatic<ThreadLocalRandom> draw(long value) {
        ThreadLocalRandom random = mock(ThreadLocalRandom.class);
        when(random.nextLong(100)).thenReturn(value);
        MockedStatic<ThreadLocalRandom> mocked = mockStatic(ThreadLocalRandom.class);
        mocked.when(ThreadLocalRandom::current).thenReturn(random);
        return mocked;
    }

    public interface Business {
        String hello(String value);
    }

    private static final class Fixture implements AutoCloseable {
        final FrameworkModel framework = new FrameworkModel();
        final ModuleModel module = framework.newApplication().getDefaultModule();
        final Map<String, ResourceWatcher<Message>> watchers = new LinkedHashMap<>();
        final Map<String, Consumer<Message>> validators = new LinkedHashMap<>();
        final XdsResourceGraph graph;
        final XdsLoadStats loadStats = new XdsLoadStats();
        final ConsumerModel consumer;
        final URL reference;
        final Invoker<Object> blue;
        final Invoker<Object> green;
        Invoker<Object> otherGreen;
        BitList<Invoker<Object>> available;

        Fixture(boolean emptyGreen) throws Exception {
            reference =
                    URL.valueOf("tri://localhost/" + Business.class.getName()).setScopeModel(module);
            ServiceDescriptor descriptor = module.getServiceRepository().registerService(Business.class);
            consumer = new ConsumerModel(
                    reference.getServiceKey(),
                    null,
                    descriptor,
                    module,
                    new ServiceMetadata(),
                    Collections.emptyMap(),
                    Business.class.getClassLoader());
            XdsClient client = mock(XdsClient.class);
            when(client.getLoadStats()).thenReturn(loadStats);
            when(client.watch(any(), anyString(), any(), any())).thenAnswer(call -> {
                XdsResourceType<?> type = call.getArgument(0);
                String key = type.getTypeUrl() + "#" + call.getArgument(1);
                watchers.put(key, call.getArgument(2));
                validators.put(key, call.getArgument(3));
                return (AutoCloseable) () -> {
                    watchers.remove(key);
                    validators.remove(key);
                };
            });
            BootstrapInfo bootstrap = mock(BootstrapInfo.class);
            when(bootstrap.clientListenerName(anyString())).thenReturn("listener");
            graph = new XdsResourceGraph(
                    client,
                    bootstrap,
                    new DiscoveryTarget("echo.test.svc.cluster.local", 7070, "tri"),
                    ignored -> {},
                    error -> fail(error));
            routes(true);
            publish(XdsResourceType.CDS, BLUE, cluster(BLUE));
            publish(XdsResourceType.CDS, GREEN, cluster(GREEN));
            publish(XdsResourceType.EDS, BLUE, assignment(BLUE, 17070));
            publish(XdsResourceType.EDS, GREEN, assignment(GREEN, emptyGreen ? new int[0] : new int[] {17071}));
            assertTrue(graph.getSnapshot().isReady());
            blue = invoker(BLUE, 0);
            green = emptyGreen ? null : invoker(GREEN, 0);
            available = new BitList<>(emptyGreen ? Collections.singletonList(blue) : Arrays.asList(blue, green));
        }

        void addGreenEndpoint() {
            publish(XdsResourceType.EDS, GREEN, assignment(GREEN, 17071, 17072));
            otherGreen = invoker(GREEN, 1);
            available = new BitList<>(Arrays.asList(blue, green, otherGreen));
        }

        void routes(boolean weighted) {
            RouteAction.Builder action = RouteAction.newBuilder();
            if (weighted) {
                action.setWeightedClusters(WeightedCluster.newBuilder()
                        .addClusters(WeightedCluster.ClusterWeight.newBuilder()
                                .setName(BLUE)
                                .setWeight(UInt32Value.of(95)))
                        .addClusters(WeightedCluster.ClusterWeight.newBuilder()
                                .setName(GREEN)
                                .setWeight(UInt32Value.of(5))));
            } else action.setCluster(BLUE);
            RouteConfiguration routes = RouteConfiguration.newBuilder()
                    .setName("routes")
                    .addVirtualHosts(VirtualHost.newBuilder()
                            .addDomains("*")
                            .addRoutes(Route.newBuilder()
                                    .setMatch(RouteMatch.newBuilder().setPrefix("/"))
                                    .setRoute(action)))
                    .build();
            publish(
                    XdsResourceType.LDS,
                    "listener",
                    Listener.newBuilder()
                            .setApiListener(ApiListener.newBuilder()
                                    .setApiListener(Any.pack(HttpConnectionManager.newBuilder()
                                            .setRouteConfig(routes)
                                            .build())))
                            .build());
        }

        void callPolicies(boolean fault) throws Exception {
            Listener listener = graph.getSnapshot().getListener();
            HttpConnectionManager hcm =
                    listener.getApiListener().getApiListener().unpack(HttpConnectionManager.class);
            VirtualHost host = hcm.getRouteConfig().getVirtualHosts(0);
            Route route = host.getRoutes(0);
            Route updated = route.toBuilder()
                    .setRoute(route.getRoute().toBuilder()
                            .setRetryPolicy(RetryPolicy.newBuilder()
                                    .setRetryOn("unavailable")
                                    .setNumRetries(UInt32Value.of(2))))
                    .build();
            HttpConnectionManager.Builder manager = hcm.toBuilder()
                    .setRouteConfig(hcm.getRouteConfig().toBuilder()
                            .setVirtualHosts(0, host.toBuilder().setRoutes(0, updated)));
            if (fault) {
                manager.addHttpFilters(HttpFilter.newBuilder()
                        .setName("fault")
                        .setTypedConfig(Any.pack(HTTPFault.newBuilder()
                                .setAbort(FaultAbort.newBuilder()
                                        .setGrpcStatus(14)
                                        .setPercentage(
                                                FractionalPercent.newBuilder().setNumerator(100)))
                                .build())));
            }
            manager.addHttpFilters(HttpFilter.newBuilder()
                    .setName("router")
                    .setTypedConfig(Any.pack(io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.http.router.v3
                            .Router.getDefaultInstance())));
            publish(
                    XdsResourceType.LDS,
                    "listener",
                    listener.toBuilder()
                            .setApiListener(ApiListener.newBuilder().setApiListener(Any.pack(manager.build())))
                            .build());
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        TestDynamicDirectory directory(Router conflicting) {
            SingleRouterChain<Object> main =
                    chain(reference, Collections.emptyList(), Collections.singletonList(conflicting), true);
            SingleRouterChain<Object> backup =
                    chain(reference, Collections.emptyList(), Collections.singletonList(conflicting), true);
            TestDynamicDirectory directory = new TestDynamicDirectory(reference);
            RouterChain<Object> routers = new RouterChain<>(new SingleRouterChain[] {main, backup});
            directory.setRouterChain(routers);
            routers.setInvokers(available, () -> directory.install(available));
            return directory;
        }

        <T extends Message> void publish(XdsResourceType<T> type, String name, T resource) {
            String key = type.getTypeUrl() + "#" + name;
            assertNotNull(watchers.get(key), "Resource must be subscribed: " + key);
            validators.get(key).accept(resource);
            watchers.get(key).onChanged(resource);
        }

        <T extends Message> void publish(XdsResourceType<T> type, String name, T resource, ResourceMetadata metadata) {
            String key = type.getTypeUrl() + "#" + name;
            assertNotNull(watchers.get(key), "Resource must be subscribed: " + key);
            validators.get(key).accept(resource);
            watchers.get(key).onChanged(resource, metadata);
        }

        SingleRouterChain<Object> chain(
                URL reference, List<StateRouter<Object>> states, List<Router> ordinary, boolean fast) {
            List<Router> routers = new ArrayList<>(ordinary);
            routers.add(new XdsRouter(reference));
            SingleRouterChain<Object> chain =
                    new SingleRouterChain<>(routers, states, fast, new RouterSnapshotSwitcher());
            chain.setInvokers(available);
            return chain;
        }

        List<Invoker<Object>> execute(SingleRouterChain<Object> chain, Invocation invocation, boolean snapshot) {
            return snapshot
                    ? chain.buildRouterSnapshot(reference, available, invocation)
                            .getChainOutputInvokers()
                    : chain.route(reference, available, invocation);
        }

        Router fallback() {
            return new AbstractRouter(reference) {
                @Override
                public <T> List<Invoker<T>> route(List<Invoker<T>> candidates, URL url, Invocation invocation) {
                    fail("An empty selected cluster/subset must not invoke fallback routers");
                    return candidates;
                }
            };
        }

        RpcInvocation invocation() {
            RpcInvocation invocation = new RpcInvocation(
                    "hello",
                    Business.class.getName(),
                    Business.class.getName(),
                    new Class<?>[] {String.class},
                    new Object[] {"value"});
            invocation.setServiceModel(consumer);
            return invocation;
        }

        XdsRouteSelection selection(Invocation invocation) {
            return (XdsRouteSelection) invocation.get(XdsRouteSelection.ATTRIBUTE);
        }

        @SuppressWarnings("unchecked")
        Invoker<Object> invoker(String cluster, int index) {
            Snapshot snapshot = graph.getSnapshot();
            LocalityLbEndpoints locality = snapshot.getEndpoints().get(cluster).getEndpoints(0);
            XdsEndpoint endpoint = new XdsEndpoint(
                    snapshot,
                    snapshot.getClusters().get(cluster),
                    locality,
                    locality.getLbEndpoints(index),
                    null,
                    graph::getSnapshot);
            URL address = reference
                    .setHost(endpoint.getHost())
                    .setPort(endpoint.getPort())
                    .putAttribute(XdsEndpoint.ATTRIBUTE, endpoint)
                    .putAttribute("rpc.authority", endpoint.getTarget().authority());
            Invoker<Object> invoker = mock(Invoker.class);
            when(invoker.getUrl()).thenReturn(address);
            return invoker;
        }

        public void close() {
            graph.close();
            loadStats.close();
            framework.destroy();
        }
    }

    private static final class TestDynamicDirectory extends DynamicDirectory<Object> {
        TestDynamicDirectory(URL reference) {
            super(Object.class, reference);
            consumerUrl = reference;
            directoryUrl = reference;
        }

        void install(BitList<Invoker<Object>> invokers) {
            setInvokers(invokers);
        }

        @Override
        protected void destroyAllInvokers() {}

        @Override
        protected void refreshOverrideAndInvoker(List<URL> urls) {}

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public void notify(List<URL> urls) {}
    }

    private static Cluster cluster(String name) {
        return Cluster.newBuilder()
                .setName(name)
                .setType(Cluster.DiscoveryType.EDS)
                .build();
    }

    private static ClusterLoadAssignment assignment(String name, int... ports) {
        LocalityLbEndpoints.Builder locality =
                LocalityLbEndpoints.newBuilder().setLoadBalancingWeight(UInt32Value.of(1));
        for (int port : ports) {
            locality.addLbEndpoints(LbEndpoint.newBuilder()
                    .setLoadBalancingWeight(UInt32Value.of(1))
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
}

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

import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;
import org.apache.dubbo.xds.client.XdsResourceGraph;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.client.XdsResourceType;
import org.apache.dubbo.xds.registry.DiscoveryTarget;
import org.apache.dubbo.xds.registry.XdsEndpoint;

import java.util.LinkedHashMap;
import java.util.Map;

import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.Route;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RouteConfiguration;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.VirtualHost;

/** Strict scalar projection onto the existing call span; owns neither a recorder nor an event queue. */
public final class XdsDiagnostics {
    static final int MAX_IDENTITY_LENGTH = 256;
    private static final String CONFIGURATION = XdsDiagnostics.class.getName() + ".configuration";
    private static final String ROUTE = XdsDiagnostics.class.getName() + ".route";

    /** Deliberately finite: never accept exception messages or request-controlled reason strings. */
    public enum Reason {
        ROUTER_CONFLICT,
        NO_ROUTE,
        NO_LISTENER,
        NO_CONFIGURATION,
        NO_ENDPOINT,
        INVALID_ENDPOINT,
        CLUSTER_REMOVED,
        DROP,
        CIRCUIT_REJECTED,
        CANCELLED,
        SUCCESS,
        FAILURE
    }

    private XdsDiagnostics() {}

    static void configuration(Invocation invocation, Snapshot snapshot) {
        observe(invocation, "xds.configuration", snapshot, null, null, null, CONFIGURATION);
    }

    static void route(Invocation invocation, XdsRouteSelection selected) {
        observe(invocation, "xds.route", null, selected, null, null, ROUTE);
    }

    static void resume(Invocation invocation, XdsRouteSelection selected) {
        observe(invocation, "xds.resume", null, selected, null, null, null);
    }

    /** Optional selected-route projection; admission separately supplies its accepted dispatch snapshot. */
    public static void endpoint(Invocation invocation, XdsEndpoint endpoint) {
        if (endpoint != null) {
            observe(invocation, "xds.endpoint", null, null, endpoint, null, null);
        }
    }

    public static void terminal(Invocation invocation, XdsRouteSelection selected, Reason reason) {
        terminal(invocation, null, selected, reason);
    }

    static void terminal(Invocation invocation, Snapshot snapshot, XdsRouteSelection selected, Reason reason) {
        if (reason != null) {
            observe(invocation, "xds.route", snapshot, selected, null, reason, null);
        }
    }

    /** Dispatch evidence uses the snapshot already accepted by admission, never a fresh endpoint read. */
    static void admission(
            Invocation invocation,
            Snapshot snapshot,
            XdsEndpoint endpoint,
            String stage,
            String phase,
            Reason reason,
            boolean dispatched) {
        observe(invocation, stage, snapshot, null, endpoint, reason, null, phase, dispatched);
    }

    private static void observe(
            Invocation invocation,
            String stage,
            Snapshot snapshot,
            XdsRouteSelection selected,
            XdsEndpoint endpoint,
            Reason reason,
            String once) {
        observe(invocation, stage, snapshot, selected, endpoint, reason, once, null, false);
    }

    private static void observe(
            Invocation invocation,
            String stage,
            Snapshot snapshot,
            XdsRouteSelection selected,
            XdsEndpoint endpoint,
            Reason reason,
            String once,
            String phase,
            boolean dispatched) {
        try {
            RpcDiagnostics.Call call = RpcDiagnostics.call(invocation);
            if (call == null) {
                return;
            }
            // Invocation-local identity also follows copyForAttempt; a new logical call gets a new id.
            if (once != null) {
                synchronized (invocation.getAttributes()) {
                    if (call.getId().equals(invocation.get(once))) {
                        return;
                    }
                    invocation.put(once, call.getId());
                }
            }
            if (selected == null && endpoint != null) {
                Object value = invocation.get(XdsRouteSelection.ATTRIBUTE);
                if (value instanceof XdsRouteSelection) {
                    selected = (XdsRouteSelection) value;
                }
            }
            if (phase == null && snapshot == null && selected != null) {
                snapshot = selected.getSnapshot();
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("callId", bounded(call.getId()));
            // Local object identity is deliberately separate from captured ADS resource versions.
            details.put(
                    "configIdentity",
                    snapshot == null
                            ? "unknown"
                            : "local-snapshot@" + Integer.toHexString(System.identityHashCode(snapshot)));
            resourceVersions(details, snapshot, phase == null ? selected : null, endpoint);
            if (snapshot != null) details.put("routeGeneration", snapshot.getRouteGeneration());
            if (phase != null) {
                details.put("phase", phase);
                details.put("dispatched", dispatched);
                // RpcDiagnostics supplies a trusted index when its span is a local Attempt.
                // Neither ATTEMPT_ID nor grpc-previous-rpc-attempts is a source of local counters.
                if (!(RpcDiagnostics.attempt(invocation) instanceof RpcDiagnostics.Attempt)) {
                    details.put("attempt", "unknown");
                }
                if (selected != null && selected.getRoute() != null) {
                    Snapshot retained = selected.getSnapshot();
                    String name =
                            routeConfiguration(retained, selected.getRoute().getRoute());
                    details.put(
                            "routeConfigIdentity",
                            "local-snapshot@" + Integer.toHexString(System.identityHashCode(retained)));
                    details.put(
                            "routeRdsVersion", name == null ? "unknown" : version(retained, XdsResourceType.RDS, name));
                    if (snapshot != null && name != null && snapshot.getRoutes().containsKey(name)) {
                        details.put("rdsVersion", version(snapshot, XdsResourceType.RDS, name));
                    }
                }
            }
            DiscoveryTarget target = snapshot == null ? null : snapshot.getTarget();
            if (endpoint != null) {
                target = endpoint.getTarget();
            }
            if (target != null) {
                details.put("target", bounded(target.getProtocol() + "://" + target.authority()));
                details.put("metadataProtocol", bounded(target.getProtocol()));
            }
            if (selected != null) {
                details.put("cluster", bounded(selected.getCluster()));
                XdsRouteTable.Match match = selected.getRoute();
                if (match != null) {
                    Route route = match.getRoute();
                    details.put("routeName", bounded(route.getName()));
                    details.put("routeIndex", routeIndex(phase == null ? snapshot : selected.getSnapshot(), route));
                    // Retained route identity is distinct from the effective snapshot on resume.
                    details.put("routeIdentity", "route-hash@" + Integer.toHexString(route.hashCode()));
                }
            }
            if (endpoint != null) {
                details.put("cluster", bounded(endpoint.getCluster().getName()));
                if (!endpoint.getHost().isEmpty()) {
                    details.put("endpointHost", bounded(endpoint.getHost()));
                    details.put("endpointPort", endpoint.getPort());
                }
                // No captured-epoch accessor exists. Never label the live runtime epoch as endpoint evidence.
                if (endpoint.getSecurity() != null) {
                    details.put("securityEpoch", "unknown");
                    details.put("securityEpochSource", "endpoint-captured-unavailable");
                }
            }
            RpcDiagnostics.stage(
                    invocation,
                    stage,
                    phase == null
                            ? reason == null ? "success" : "failure"
                            : reason == null ? "pending" : reason == Reason.SUCCESS ? "success" : "failure",
                    reason == null ? "" : reason.name(),
                    details);
        } catch (Throwable ignored) {
            // Projection, linkage, or recorder failure must not change routing or its original exception.
        }
    }

    /** Finite scalar schema: only the selected dependency chain, never metadata, nonce, or resource payloads. */
    private static void resourceVersions(
            Map<String, Object> details, Snapshot snapshot, XdsRouteSelection selected, XdsEndpoint endpoint) {
        String lds = "unknown";
        String rds = "unknown";
        String cds = "unknown";
        String eds = "unknown";
        String clusterName =
                endpoint != null ? endpoint.getCluster().getName() : selected == null ? null : selected.getCluster();
        if (snapshot != null) {
            if (snapshot.getListener() != null) {
                lds = version(
                        snapshot, XdsResourceType.LDS, snapshot.getListener().getName());
            }
            if (selected != null && selected.getRoute() != null) {
                Route route = selected.getRoute().getRoute();
                String routeName = routeConfiguration(snapshot, route);
                if (routeName != null) rds = version(snapshot, XdsResourceType.RDS, routeName);
            }
            Cluster cluster =
                    clusterName == null ? null : snapshot.getClusters().get(clusterName);
            if (cluster != null) {
                cds = version(snapshot, XdsResourceType.CDS, clusterName);
                String name = XdsResourceGraph.edsName(cluster);
                if (snapshot.getEndpoints().containsKey(name)) eds = version(snapshot, XdsResourceType.EDS, name);
            }
        }
        details.put("ldsVersion", lds);
        details.put("rdsVersion", rds);
        details.put("cdsVersion", cds);
        details.put("edsVersion", eds);
        // Backward-compatible primary version: selected CDS, or LDS before cluster selection. Not an ADS epoch.
        details.put("resourceVersion", clusterName == null ? lds : cds);
    }

    private static String version(Snapshot snapshot, XdsResourceType<?> type, String name) {
        String value = snapshot.getResourceVersion(type, name);
        return value == null || value.isEmpty() ? "unknown" : bounded(value);
    }

    /** Identity, not protobuf equality, proves which subscribed RDS supplied the selected route. */
    private static String routeConfiguration(Snapshot snapshot, Route selected) {
        String found = null;
        for (RouteConfiguration configuration : snapshot.getRoutes().values()) {
            for (VirtualHost host : configuration.getVirtualHostsList()) {
                for (Route route : host.getRoutesList()) {
                    if (route == selected) {
                        if (found != null) return null;
                        found = configuration.getName();
                    }
                }
            }
        }
        return found;
    }

    /** Zero-based flattened route ordinal in this snapshot, or -1 when absent or ambiguous. */
    private static int routeIndex(Snapshot snapshot, Route selected) {
        int index = 0;
        int found = -1;
        if (snapshot != null) {
            for (RouteConfiguration configuration : snapshot.getRoutes().values()) {
                for (VirtualHost host : configuration.getVirtualHostsList()) {
                    for (Route route : host.getRoutesList()) {
                        // Equal protobuf values in different hosts are not proof of the selected ordinal.
                        if (route == selected) {
                            if (found >= 0) {
                                return -1;
                            }
                            found = index;
                        }
                        index++;
                    }
                }
            }
        }
        return found;
    }

    private static String bounded(String value) {
        if (value == null) {
            return "unknown";
        }
        return value.length() <= MAX_IDENTITY_LENGTH ? value : value.substring(0, MAX_IDENTITY_LENGTH);
    }
}

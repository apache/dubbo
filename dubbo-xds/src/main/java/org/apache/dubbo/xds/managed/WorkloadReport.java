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
package org.apache.dubbo.xds.managed;

import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.xds.client.XdsClient;
import org.apache.dubbo.xds.client.XdsClient.ResourceMetadata;
import org.apache.dubbo.xds.client.XdsResourceGraph;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.client.XdsResourceType;
import org.apache.dubbo.xds.registry.DiscoveryTarget;
import org.apache.dubbo.xds.traffic.XdsCircuitBreaker;
import org.apache.dubbo.xds.traffic.XdsRouteTable;
import org.apache.dubbo.xds.workload.v2.Calls;
import org.apache.dubbo.xds.workload.v2.DestinationReport;
import org.apache.dubbo.xds.workload.v2.Report;
import org.apache.dubbo.xds.workload.v2.ResourceReport;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;

import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;

/** A bounded view of the accepted graph. No bootstrap, rejection payload or user headers leave the process. */
public final class WorkloadReport {
    private WorkloadReport() {}

    // An opaque diagnostic receipt for one completed unary call. It is never
    // used for routing, authorization or as a metric label.
    static final String RECEIPT = "dubbo-xds-receipt";
    private static final Pattern RECEIPT_PATTERN =
            Pattern.compile("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}:[1-9][0-9]{0,18}");

    /** Only the currently selected default route and live CDS names retain counters.
     * An in-flight request keeps the counters it acquired before a replacement. */
    public static final class Window {
        private volatile String name;
        private final Map<String, Counts> counters = new ConcurrentHashMap<>();

        public synchronized void update(Snapshot snapshot) {
            XdsRouteTable.Match selected = select(snapshot, snapshot.getTarget());
            String next = selected == null ? null : selected.getRoute().getName();
            if (next == null || !next.equals(name)) {
                name = null;
                counters.clear();
            } else {
                counters.keySet().retainAll(snapshot.getClusters().keySet());
            }
            if (next != null) {
                snapshot.getClusters()
                        .keySet()
                        .forEach(cluster -> counters.computeIfAbsent(cluster, key -> new Counts()));
            }
            name = next;
        }

        public Counts get(String route, String cluster) {
            Counts counts = counters.get(cluster);
            return counts != null && route.equals(name) && counters.get(cluster) == counts ? counts : null;
        }
    }

    private static XdsRouteTable.Match select(Snapshot graph, DiscoveryTarget target) {
        Map<String, String> headers = new HashMap<>();
        headers.put(":authority", target.authority());
        headers.put(":path", "/");
        try {
            return XdsRouteTable.select(graph, headers);
        } catch (IllegalArgumentException | IllegalStateException unavailable) {
            // A route requiring real request headers has no synthetic default.
            return null;
        }
    }

    public static final class Counts {
        public final CallCounters logical = new CallCounters();
        public final CallCounters attempts = new CallCounters();
        private volatile String lastHit = "";

        String lastHit() {
            return lastHit;
        }

        private void recordHit(Object receipt) {
            if (receipt instanceof String) {
                String value = (String) receipt;
                if (RECEIPT_PATTERN.matcher(value).matches()) {
                    lastHit = value;
                }
            }
        }

        public void finishAttempt(long start, Throwable error, Result response) {
            attempts.finish(start, error);
            lastHit = "";
            if (response == null) return;
            Map<String, Object> trailers = response.getObjectAttachments();
            if (trailers == null || !trailers.containsKey(RECEIPT)) return;
            if (error == null) recordHit(trailers.get(RECEIPT));
            Map<String, Object> visible = new HashMap<>(trailers);
            visible.remove(RECEIPT);
            response.setObjectAttachments(visible);
        }
    }

    public static final class CallCounters {
        private final LongAdder elapsedMicros = new LongAdder();
        private final LongAdder successes = new LongAdder();
        private final LongAdder errors = new LongAdder();

        public void finish(long start, Throwable error) {
            elapsedMicros.add(TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start));
            if (error == null) successes.increment();
            else errors.increment();
        }

        long completed() {
            return successes.sum();
        }

        public Calls report() {
            return Calls.newBuilder()
                    .setElapsedMicros(elapsedMicros.sum())
                    .setSuccessful(successes.sum())
                    .setErrors(errors.sum())
                    .build();
        }
    }

    public static Report capture(
            XdsClient client, DiscoveryTarget target, String listener, Snapshot graph, int instances, Window counters) {
        Report.Builder report = Report.newBuilder()
                .setTarget(target.toString())
                .setConnection(client.getConnectionState())
                .setAvailable(instances)
                .setReady(graph != null && graph.isReady());
        Map<String, ResourceMetadata> state = client.getResourceMetadata();
        add(report, state, XdsResourceType.LDS, listener, "LDS");
        if (graph != null) {
            for (String route : graph.getRoutes().keySet()) {
                if (state.containsKey(XdsResourceType.RDS.getTypeUrl() + ":" + route)) {
                    add(report, state, XdsResourceType.RDS, route, "RDS");
                }
            }
            XdsRouteTable.Match selected = select(graph, target);
            if (selected != null) {
                report.setRoute(selected.getRoute().getName())
                        .setTimeoutMillis(TimeUnit.NANOSECONDS.toMillis(
                                selected.getTimeoutNanos(graph.getDefaultTimeoutNanos())));
            }
            for (Cluster cluster : graph.getClusters().values()) {
                String name = cluster.getName();
                add(report, state, XdsResourceType.CDS, name, "CDS");
                add(report, state, XdsResourceType.EDS, XdsResourceGraph.edsName(cluster), "EDS");
                Counts count = selected == null
                        ? null
                        : counters.get(selected.getRoute().getName(), name);
                Calls attempts = count == null ? Calls.getDefaultInstance() : count.attempts.report();
                report.addDestinations(DestinationReport.newBuilder()
                        .setCluster(name)
                        .setWeight(
                                selected == null ? 0L : selected.getClusters().getOrDefault(name, 0L))
                        .setMaxRequests(XdsCircuitBreaker.limit(cluster))
                        .setLastHit(count == null ? "" : count.lastHit())
                        .setLogical(count == null ? Calls.getDefaultInstance() : count.logical.report())
                        .setSuccessful(attempts.getSuccessful())
                        .setErrors(attempts.getErrors())
                        .setElapsedMicros(attempts.getElapsedMicros()));
            }
        }
        return report.build();
    }

    private static void add(
            Report.Builder report,
            Map<String, ResourceMetadata> state,
            XdsResourceType<?> type,
            String name,
            String kind) {
        ResourceMetadata md = state.get(type.getTypeUrl() + ":" + name);
        report.addResources(ResourceReport.newBuilder()
                .setKind(kind)
                .setName(name)
                .setStatus(md == null ? "REQUESTED" : md.getStatus().name())
                .setVersion(md == null || md.getVersion() == null ? "" : md.getVersion())
                .setAcceptedAt(md == null ? 0 : md.getAcceptedAt()));
    }
}

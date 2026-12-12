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

import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.BootstrapInfo;
import org.apache.dubbo.xds.client.XdsClient.ResourceMetadata;
import org.apache.dubbo.xds.client.XdsClient.ResourceWatcher;
import org.apache.dubbo.xds.registry.DiscoveryTarget;
import org.apache.dubbo.xds.traffic.XdsDropPolicy;
import org.apache.dubbo.xds.traffic.XdsFaultFilters;
import org.apache.dubbo.xds.traffic.XdsLbPolicy;
import org.apache.dubbo.xds.traffic.XdsLoadStats;
import org.apache.dubbo.xds.traffic.XdsOutlierDetector.Address;
import org.apache.dubbo.xds.traffic.XdsOutlierDetector.Key;
import org.apache.dubbo.xds.traffic.XdsOutlierPolicy;
import org.apache.dubbo.xds.traffic.XdsOutlierRuntime;
import org.apache.dubbo.xds.traffic.XdsRingHash;
import org.apache.dubbo.xds.traffic.XdsRouteTable;
import org.apache.dubbo.xds.traffic.XdsTimeouts;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

import com.google.protobuf.Message;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.SocketAddress;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LocalityLbEndpoints;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.listener.v3.Listener;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RouteConfiguration;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager;

import static org.apache.dubbo.common.constants.LoggerCodeConstants.REGISTRY_FAILED_NOTIFY_EVENT;

/** Maintains the LDS -> RDS -> CDS -> EDS dependency graph without creating another ADS client. */
public final class XdsResourceGraph implements AutoCloseable {
    private static final ErrorTypeAwareLogger LOGGER = LoggerFactory.getErrorTypeAwareLogger(XdsResourceGraph.class);
    private final XdsClient client;
    private final XdsLoadStats loadStats;
    private final DiscoveryTarget target;
    private final boolean fixedMetadata;
    private final Consumer<Snapshot> listener;
    private final Consumer<Throwable> errorListener;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<String> diagnosticResources = ConcurrentHashMap.newKeySet();
    private final Set<Consumer<Snapshot>> topologyObservers = ConcurrentHashMap.newKeySet();
    private final Map<String, ResourceMetadata> resourceMetadata = new LinkedHashMap<>();
    private final Map<String, ResourceMetadata> publishedRoutes = new LinkedHashMap<>();
    private final Map<String, ResourceMetadata> publishedCds = new LinkedHashMap<>();
    private final Set<String> unresolved = new LinkedHashSet<>();
    private volatile long candidateGeneration;
    private volatile String waitingFor = "LDS";
    private final Map<String, AutoCloseable> routeWatches = new LinkedHashMap<>();
    private final Map<String, AutoCloseable> clusterWatches = new LinkedHashMap<>();
    private final Map<String, AutoCloseable> endpointWatches = new LinkedHashMap<>();
    private final Map<String, RouteConfiguration> routes = new LinkedHashMap<>();
    private final Map<String, Cluster> clusters = new LinkedHashMap<>();
    private final Map<String, ClusterLoadAssignment> endpoints = new LinkedHashMap<>();
    private final Set<String> requiredClusters = new LinkedHashSet<>();
    private final Map<String, Integer> retainedClusters = new LinkedHashMap<>();
    private AutoCloseable listenerWatch;
    private Listener outboundListener;
    private volatile Snapshot snapshot;
    private volatile Set<String> watchedClusterNames = Collections.emptySet();

    public XdsResourceGraph(
            XdsClient client,
            BootstrapInfo bootstrap,
            DiscoveryTarget target,
            Consumer<Snapshot> listener,
            Consumer<Throwable> errorListener) {
        this(client, bootstrap, target, listener, errorListener, false, client.getLoadStats());
    }

    /** Uses the discovery owner's accounting view while retaining the shared ADS client. */
    public XdsResourceGraph(
            XdsClient client,
            BootstrapInfo bootstrap,
            DiscoveryTarget target,
            Consumer<Snapshot> listener,
            Consumer<Throwable> errorListener,
            XdsLoadStats loadStats) {
        this(client, bootstrap, target, listener, errorListener, false, loadStats);
    }

    /** Retains outbound fault/deadline policy but discovers every fixed metadata endpoint from the Service cluster. */
    public static XdsResourceGraph forMetadata(
            XdsClient client,
            BootstrapInfo bootstrap,
            DiscoveryTarget target,
            Consumer<Snapshot> listener,
            Consumer<Throwable> errorListener) {
        return new XdsResourceGraph(client, bootstrap, target, listener, errorListener, true, client.getLoadStats());
    }

    public static XdsResourceGraph forMetadata(
            XdsClient client,
            BootstrapInfo bootstrap,
            DiscoveryTarget target,
            Consumer<Snapshot> listener,
            Consumer<Throwable> errorListener,
            XdsLoadStats loadStats) {
        return new XdsResourceGraph(client, bootstrap, target, listener, errorListener, true, loadStats);
    }

    private XdsResourceGraph(
            XdsClient client,
            BootstrapInfo bootstrap,
            DiscoveryTarget target,
            Consumer<Snapshot> listener,
            Consumer<Throwable> errorListener,
            boolean fixedMetadata,
            XdsLoadStats loadStats) {
        this.client = client;
        this.loadStats = java.util.Objects.requireNonNull(loadStats, "loadStats");
        this.target = target;
        this.fixedMetadata = fixedMetadata;
        this.listener = listener;
        this.errorListener = errorListener;
        snapshot = new Snapshot(this, target, null, routes, clusters, endpoints, requiredClusters, resourceMetadata);
        synchronized (this) {
            if ("dubbo".equals(target.getProtocol())) {
                // Binary discovery does not depend on Istio's HTTP route generation for a TCP service.
                reconcileClusters(Collections.singleton(target.defaultCluster()));
            } else {
                listenerWatch = watch(
                        XdsResourceType.LDS,
                        bootstrap.clientListenerName(target.authority()),
                        resource -> {
                            outboundListener = resource;
                            reconcileRoutes(resource);
                        },
                        () -> {
                            outboundListener = null;
                            closeAll(routeWatches);
                            routes.clear();
                            reconcileClusters(Collections.emptySet());
                        });
            }
        }
    }

    public Snapshot getSnapshot() {
        return snapshot;
    }

    /** Local routing revisions are scoped to one graph, independent of ADS response versions. */
    public long getCandidateGeneration() {
        return candidateGeneration;
    }

    public String getWaitingFor() {
        return waitingFor;
    }

    /** Pull-only subscription identities, including rejected/missing resources and retained calls. */
    public Set<String> inspectResourceNames() {
        return closed.get()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(new LinkedHashSet<>(diagnosticResources));
    }

    private void reconcileRoutes(Listener resource) {
        try {
            if (!resource.hasApiListener()
                    || !resource.getApiListener().getApiListener().is(HttpConnectionManager.class)) {
                throw new IllegalArgumentException(
                        "Expected an outbound API listener containing HttpConnectionManager");
            }
            HttpConnectionManager hcm =
                    resource.getApiListener().getApiListener().unpack(HttpConnectionManager.class);
            if (hcm.hasRouteConfig()) {
                closeAll(routeWatches);
                routes.clear();
                routes.put(hcm.getRouteConfig().getName(), hcm.getRouteConfig());
                updateClusters();
            } else if (hcm.hasRds()) {
                String name = hcm.getRds().getRouteConfigName();
                if (name.isEmpty()) {
                    throw new IllegalArgumentException("RDS route name is missing");
                }
                removeWatches(routeWatches, Collections.singleton(name), routes);
                if (!routeWatches.containsKey(name)) {
                    // An inline route has no watch and must not be mistaken for the requested RDS resource.
                    routes.clear();
                    routeWatches.put(
                            name,
                            watch(
                                    XdsResourceType.RDS,
                                    name,
                                    route -> {
                                        routes.put(name, route);
                                        updateClusters();
                                    },
                                    () -> {
                                        routes.remove(name);
                                        updateClusters();
                                    }));
                }
                updateClusters();
            } else {
                throw new IllegalArgumentException("No outbound route configuration");
            }
        } catch (Exception error) {
            errorListener.accept(error);
        }
    }

    private void updateClusters() {
        if (fixedMetadata) {
            reconcileClusters(Collections.singleton(target.defaultCluster()));
            return;
        }
        Set<String> names = new LinkedHashSet<>();
        for (RouteConfiguration config : routes.values()) {
            names.addAll(new XdsRouteTable(config).clustersForAuthority(target.authority()));
        }
        reconcileClusters(names);
    }

    private void reconcileClusters(Set<String> names) {
        requiredClusters.clear();
        requiredClusters.addAll(names);
        refreshClusters();
    }

    private void refreshClusters() {
        Set<String> names = new LinkedHashSet<>(requiredClusters);
        // Retain the published dependency watches while resolving the next listener/route. Superseded
        // candidates that were never published have no such ownership and are released immediately.
        names.addAll(snapshot.expectedClusters);
        names.addAll(retainedClusters.keySet());
        // Protocol validators must not acquire the graph lock or use callback-delayed cluster policies.
        watchedClusterNames = Collections.unmodifiableSet(new LinkedHashSet<>(names));
        removeWatches(clusterWatches, names, clusters);
        for (String name : names) {
            if (!clusterWatches.containsKey(name)) {
                clusterWatches.put(
                        name,
                        watch(
                                XdsResourceType.CDS,
                                name,
                                cluster -> {
                                    clusters.put(name, cluster);
                                    updateEndpoints();
                                },
                                () -> {
                                    clusters.remove(name);
                                    updateEndpoints();
                                }));
            }
        }
        updateEndpoints();
    }

    private void updateEndpoints() {
        Set<String> names = new LinkedHashSet<>();
        for (Cluster cluster : clusters.values()) {
            if (cluster.getType() != Cluster.DiscoveryType.EDS) {
                errorListener.accept(
                        new IllegalArgumentException("Non-EDS cluster needs an explicit discovery adapter"));
                continue;
            }
            names.add(edsName(cluster));
            Cluster previous = previousAssignment(cluster);
            if (previous != null) names.add(edsName(previous));
        }
        removeWatches(endpointWatches, names, endpoints);
        for (String name : names) {
            if (!endpointWatches.containsKey(name)) {
                endpointWatches.put(
                        name,
                        watch(
                                XdsResourceType.EDS,
                                name,
                                assignment -> {
                                    endpoints.put(name, assignment);
                                    publish();
                                },
                                () -> {
                                    endpoints.remove(name);
                                    publish();
                                }));
            }
        }
        publish();
    }

    // Only a change of EDS service name can borrow the previous assignment. In particular,
    // never continue to use old credentials or an old LB policy with a changed CDS resource.
    private Cluster previousAssignment(Cluster candidate) {
        Cluster previous = snapshot.clusters.get(candidate.getName());
        String service = edsName(candidate);
        if (previous == null
                || service.equals(edsName(previous))
                || !snapshot.endpoints.containsKey(edsName(previous))
                || (endpointWatches.containsKey(service)
                        && !unresolved.contains(XdsResourceType.EDS.getTypeUrl() + ":" + service))) return null;
        Cluster renamed = previous.toBuilder()
                .setEdsClusterConfig(previous.getEdsClusterConfig().toBuilder()
                        .setServiceName(candidate.getEdsClusterConfig().getServiceName()))
                .build();
        return renamed.equals(candidate) ? previous : null;
    }

    public static String edsName(Cluster cluster) {
        String name = cluster.getEdsClusterConfig().getServiceName();
        return name.isEmpty() ? cluster.getName() : name;
    }

    private <T extends Message> AutoCloseable watch(
            XdsResourceType<T> type, String name, Consumer<T> update, Runnable absent) {
        AtomicBoolean active = new AtomicBoolean(true);
        String diagnosticName = type.getTypeUrl() + ":" + name;
        unresolved.add(diagnosticName);
        AutoCloseable subscription = client.watch(
                type,
                name,
                new ResourceWatcher<T>() {
                    private boolean present;

                    @Override
                    public void onChanged(T resource) {
                        onChanged(resource, null);
                    }

                    @Override
                    public void onChanged(T resource, ResourceMetadata metadata) {
                        synchronized (XdsResourceGraph.this) {
                            if (active.get() && !closed.get()) {
                                present = true;
                                if (type == XdsResourceType.LDS || type == XdsResourceType.RDS) candidateGeneration++;
                                unresolved.remove(diagnosticName);
                                if (metadata == null) resourceMetadata.remove(diagnosticName);
                                else resourceMetadata.put(diagnosticName, metadata);
                                update.accept(resource);
                            }
                        }
                    }

                    @Override
                    public void onMetadataChanged(ResourceMetadata metadata) {
                        synchronized (XdsResourceGraph.this) {
                            if (active.get() && !closed.get() && present && metadata != null) {
                                resourceMetadata.put(diagnosticName, metadata);
                                // Resource values and compiled policies are unchanged; only copy the version evidence.
                                publish(true);
                            }
                        }
                    }

                    @Override
                    public void onAbsent() {
                        synchronized (XdsResourceGraph.this) {
                            if (active.get() && !closed.get()) {
                                present = false;
                                if (type == XdsResourceType.LDS || type == XdsResourceType.RDS) candidateGeneration++;
                                unresolved.remove(diagnosticName);
                                resourceMetadata.remove(diagnosticName);
                                absent.run();
                            }
                        }
                    }

                    @Override
                    public void onRejected(Throwable error) {
                        synchronized (XdsResourceGraph.this) {
                            if (!active.get() || closed.get()) return;
                            // A named failure is a result. A transport failure leaves the watch pending.
                            if (!present && unresolved.remove(diagnosticName)) publish();
                        }
                        onError(error);
                    }

                    @Override
                    public void onError(Throwable error) {
                        if (active.get() && !closed.get()) {
                            errorListener.accept(error);
                        }
                    }
                },
                resource -> {
                    if (!active.get() || closed.get() || !"tri".equals(target.getProtocol())) {
                        return;
                    }
                    if (type == XdsResourceType.CDS) {
                        Cluster cluster = (Cluster) resource;
                        XdsOutlierPolicy.parse(cluster);
                        XdsLbPolicy policy = XdsLbPolicy.from(cluster);
                        ClusterLoadAssignment assignment =
                                client.acceptedResources(XdsResourceType.EDS).get(edsName(cluster));
                        if (policy.isRingHash() && assignment != null) {
                            XdsRingHash.validateEndpoints(assignment, policy);
                        }
                    } else if (type == XdsResourceType.EDS) {
                        ClusterLoadAssignment assignment = (ClusterLoadAssignment) resource;
                        XdsDropPolicy.validate(assignment);
                        Map<String, Cluster> accepted = client.acceptedResources(XdsResourceType.CDS);
                        // Include retained call clusters, but never apply another graph's execution requirements.
                        for (String clusterName : watchedClusterNames) {
                            Cluster cluster = accepted.get(clusterName);
                            if (cluster != null && !name.equals(edsName(cluster))) {
                                // A service-name transition can keep the published EDS watch live.
                                cluster = snapshot.clusters.get(clusterName);
                            }
                            if (cluster != null && name.equals(edsName(cluster))) {
                                XdsLbPolicy policy = XdsLbPolicy.from(cluster);
                                if (policy.isRingHash()) XdsRingHash.validateEndpoints(assignment, policy);
                            }
                        }
                    }
                });
        diagnosticResources.add(diagnosticName);
        return () -> {
            synchronized (XdsResourceGraph.this) {
                active.set(false);
                unresolved.remove(diagnosticName);
                diagnosticResources.remove(diagnosticName);
                resourceMetadata.remove(diagnosticName);
                subscription.close();
            }
        };
    }

    private void publish() {
        publish(false);
    }

    private String pendingDependency() {
        for (String name : routeWatches.keySet()) {
            if (unresolved.contains(XdsResourceType.RDS.getTypeUrl() + ":" + name)) return "RDS";
        }
        for (String name : requiredClusters) {
            if (unresolved.contains(XdsResourceType.CDS.getTypeUrl() + ":" + name)) return "CDS";
            Cluster cluster = clusters.get(name);
            if (cluster != null && unresolved.contains(XdsResourceType.EDS.getTypeUrl() + ":" + edsName(cluster))) {
                return "EDS";
            }
        }
        return null;
    }

    private void publish(boolean metadataOnly) {
        waitingFor = pendingDependency();
        boolean waiting = waitingFor != null;
        Set<String> selected = waiting ? snapshot.expectedClusters : requiredClusters;
        Set<String> visible = new LinkedHashSet<>(selected);
        visible.addAll(retainedClusters.keySet());
        if (!waiting) {
            // Cut over under the graph lock before releasing old watches. An in-flight lease still owns
            // its cluster, but cannot turn it back into a route for new calls.
            watchedClusterNames = Collections.unmodifiableSet(visible);
            removeWatches(clusterWatches, visible, clusters);
            publishedRoutes.clear();
            resourceMetadata.forEach((name, metadata) -> {
                if (name.startsWith(XdsResourceType.LDS.getTypeUrl() + ":")
                        || name.startsWith(XdsResourceType.RDS.getTypeUrl() + ":")) {
                    publishedRoutes.put(name, metadata);
                }
            });
        }
        // Even while the candidate is incomplete, reconcile the old route against live CDS/EDS.
        // Freezing its entire snapshot would keep withdrawn addresses and stale security policy alive.
        Map<String, Cluster> activeClusters = new LinkedHashMap<>();
        Map<String, ClusterLoadAssignment> activeEndpoints = new LinkedHashMap<>();
        Map<String, ResourceMetadata> versions = new LinkedHashMap<>(publishedRoutes);
        Set<String> assignments = new LinkedHashSet<>();
        clusters.values().forEach(cluster -> assignments.add(edsName(cluster)));
        for (String name : visible) {
            Cluster cluster = clusters.get(name);
            if (cluster == null) continue;
            Cluster previous = previousAssignment(cluster);
            String key = XdsResourceType.CDS.getTypeUrl() + ":" + name;
            if (previous != null) {
                cluster = previous;
                assignments.add(edsName(previous));
                if (publishedCds.containsKey(key)) versions.put(key, publishedCds.get(key));
            } else {
                copyMetadata(versions, XdsResourceType.CDS, name);
            }
            activeClusters.put(name, cluster);
            String eds = edsName(cluster);
            if (endpoints.containsKey(eds)) {
                activeEndpoints.put(eds, endpoints.get(eds));
                copyMetadata(versions, XdsResourceType.EDS, eds);
            }
        }
        removeWatches(endpointWatches, assignments, endpoints);
        publishedCds.clear();
        activeClusters.keySet().forEach(name -> {
            String key = XdsResourceType.CDS.getTypeUrl() + ":" + name;
            if (versions.containsKey(key)) publishedCds.put(key, versions.get(key));
        });
        if (waiting
                && snapshot.clusters.equals(activeClusters)
                && snapshot.endpoints.equals(activeEndpoints)
                && snapshot.resourceVersions.equals(Snapshot.versions(versions))) return;
        snapshot = metadataOnly
                ? new Snapshot(snapshot, versions)
                : new Snapshot(
                        this,
                        target,
                        waiting ? snapshot.listener : outboundListener,
                        waiting ? snapshot.routes : routes,
                        activeClusters,
                        activeEndpoints,
                        selected,
                        versions);
        if (!metadataOnly) notifyTopologyObservers();
        listener.accept(snapshot);
    }

    private void notifyTopologyObservers() {
        for (Consumer<Snapshot> observer : topologyObservers) {
            try {
                observer.accept(snapshot);
            } catch (RuntimeException error) {
                LOGGER.warn(REGISTRY_FAILED_NOTIFY_EVENT, "", "", "xDS picker cleanup failed", error);
            }
        }
    }

    private void copyMetadata(Map<String, ResourceMetadata> result, XdsResourceType<?> type, String name) {
        String key = type.getTypeUrl() + ":" + name;
        ResourceMetadata metadata = resourceMetadata.get(key);
        if (metadata != null) result.put(key, metadata);
    }

    private synchronized ClusterLease retainCluster(Function<Snapshot, String> selector) {
        if (closed.get()) {
            throw new IllegalStateException("xDS resource graph is closed");
        }
        Snapshot selected = snapshot;
        String name = selector.apply(selected);
        if (!selected.expectedClusters.contains(name)) {
            throw new IllegalArgumentException("Selected cluster is not in the current route configuration");
        }
        retainedClusters.merge(name, 1, Integer::sum);
        return new ClusterLease(this, selected, name);
    }

    private synchronized void releaseCluster(String name) {
        if (closed.get()) {
            return;
        }
        Integer count = retainedClusters.get(name);
        if (count == null) {
            return;
        }
        if (count > 1) {
            retainedClusters.put(name, count - 1);
        } else {
            retainedClusters.remove(name);
            if (!requiredClusters.contains(name)) {
                refreshClusters();
            }
        }
    }

    public synchronized Map<String, Integer> getRetainedClusters() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(retainedClusters));
    }

    private static <T> void removeWatches(Map<String, AutoCloseable> watches, Set<String> keep, Map<String, T> values) {
        for (String name : new ArrayList<>(watches.keySet())) {
            if (!keep.contains(name)) {
                closeWatch(watches.remove(name));
                values.remove(name);
            }
        }
    }

    private static void closeAll(Map<String, AutoCloseable> watches) {
        watches.values().forEach(XdsResourceGraph::closeWatch);
        watches.clear();
    }

    private static void closeWatch(AutoCloseable watch) {
        if (watch != null) {
            try {
                watch.close();
            } catch (Exception error) {
                throw new IllegalStateException("Failed to cancel xDS resource watch", error);
            }
        }
    }

    @Override
    public synchronized void close() {
        if (closed.compareAndSet(false, true)) {
            watchedClusterNames = Collections.emptySet();
            diagnosticResources.clear();
            unresolved.clear();
            waitingFor = null;
            publishedRoutes.clear();
            publishedCds.clear();
            resourceMetadata.clear();
            closeWatch(listenerWatch);
            closeAll(routeWatches);
            closeAll(clusterWatches);
            closeAll(endpointWatches);
            retainedClusters.clear();
            notifyTopologyObservers();
            topologyObservers.clear();
        }
    }

    /** Holds CDS/EDS through a call while routing and endpoint/security updates remain independent. */
    public static final class ClusterLease implements AutoCloseable {
        private final XdsResourceGraph graph;
        private final Snapshot selected;
        private final String cluster;
        private final AtomicBoolean closed = new AtomicBoolean();

        private ClusterLease(XdsResourceGraph graph, Snapshot selected, String cluster) {
            this.graph = graph;
            this.selected = selected;
            this.cluster = cluster;
        }

        public Snapshot getSelectedSnapshot() {
            return selected;
        }

        public Snapshot getSnapshot() {
            return closed.get() || graph.closed.get() ? null : graph.getSnapshot();
        }

        public String getCluster() {
            return cluster;
        }

        public void close() {
            if (closed.compareAndSet(false, true)) {
                graph.releaseCluster(cluster);
            }
        }
    }

    /** Object identity is the generation, scoped to this graph even for duplicate targets. */
    private static final class OutlierEpoch implements BooleanSupplier {
        private final XdsResourceGraph graph;
        private final Key key;
        private final Address address;

        private OutlierEpoch(XdsResourceGraph graph, Key key, Address address) {
            this.graph = graph;
            this.key = key;
            this.address = address;
        }

        @Override
        public boolean getAsBoolean() {
            if (graph.closed.get()) return false;
            Map<Address, BooleanSupplier> current = graph.snapshot.outlierEpochs.get(key);
            return current != null && current.get(address) == this;
        }
    }

    public static final class Snapshot {
        private final XdsResourceGraph graph;
        private final DiscoveryTarget target;
        private final Listener listener;
        private final Map<String, RouteConfiguration> routes;
        private final Map<String, Cluster> clusters;
        private final Map<String, ClusterLoadAssignment> endpoints;
        private final Set<String> expectedClusters;
        private final long routeGeneration;
        private final long defaultTimeoutNanos;
        private final XdsFaultFilters faultFilters;
        private final Map<String, XdsRouteTable> routeTables;
        private final Map<String, String> resourceVersions;
        private final Map<Key, Map<Address, BooleanSupplier>> outlierEpochs;

        /** Version-only publication shares already immutable resources and compiled policy. */
        private Snapshot(Snapshot source, Map<String, ResourceMetadata> metadata) {
            this.graph = source.graph;
            this.target = source.target;
            this.listener = source.listener;
            this.routes = source.routes;
            this.clusters = source.clusters;
            this.endpoints = source.endpoints;
            this.expectedClusters = source.expectedClusters;
            this.routeGeneration = source.routeGeneration;
            this.defaultTimeoutNanos = source.defaultTimeoutNanos;
            this.faultFilters = source.faultFilters;
            this.routeTables = source.routeTables;
            this.resourceVersions = versions(metadata);
            this.outlierEpochs = source.outlierEpochs;
        }

        private Snapshot(
                XdsResourceGraph graph,
                DiscoveryTarget target,
                Listener listener,
                Map<String, RouteConfiguration> routes,
                Map<String, Cluster> clusters,
                Map<String, ClusterLoadAssignment> endpoints,
                Set<String> expectedClusters,
                Map<String, ResourceMetadata> metadata) {
            this.graph = graph;
            this.target = target;
            this.listener = listener;
            try {
                HttpConnectionManager hcm = listener != null && listener.hasApiListener()
                        ? listener.getApiListener().getApiListener().unpack(HttpConnectionManager.class)
                        : null;
                this.defaultTimeoutNanos = hcm == null ? 0 : XdsTimeouts.listener(hcm);
                this.faultFilters = hcm == null || hcm.getHttpFiltersCount() == 0
                        ? XdsFaultFilters.empty()
                        : new XdsFaultFilters(hcm);
            } catch (IOException error) {
                throw new IllegalArgumentException("Invalid outbound listener", error);
            }
            this.routes = immutable(routes);
            Map<String, XdsRouteTable> tables = new LinkedHashMap<>();
            routes.forEach((name, config) -> tables.put(name, new XdsRouteTable(config)));
            this.routeTables = immutable(tables);
            this.clusters = immutable(clusters);
            this.endpoints = immutable(endpoints);
            this.expectedClusters = Collections.unmodifiableSet(new LinkedHashSet<>(expectedClusters));
            this.routeGeneration = graph.snapshot != null && graph.waitingFor != null
                    ? graph.snapshot.routeGeneration
                    : graph.candidateGeneration;
            this.resourceVersions = versions(metadata);
            this.outlierEpochs = outlierEpochs(graph);
        }

        /** Current topology only: no tombstones, publication queue or history retained by the graph. */
        private Map<Key, Map<Address, BooleanSupplier>> outlierEpochs(XdsResourceGraph graph) {
            if (!"tri".equals(target.getProtocol())) return Collections.emptyMap();
            Map<Key, Map<Address, BooleanSupplier>> result = new LinkedHashMap<>();
            Snapshot previous = graph.snapshot;
            int addresses = 0;
            for (Cluster cluster : clusters.values()) {
                if (!XdsOutlierPolicy.parse(cluster).isEnabled()) continue;
                ClusterLoadAssignment assignment = endpoints.get(edsName(cluster));
                if (assignment == null) continue;
                for (LocalityLbEndpoints locality : assignment.getEndpointsList()) {
                    Key key = new Key(
                            target.toString(), cluster.getName(), Integer.toUnsignedLong(locality.getPriority()));
                    if (!result.containsKey(key) && result.size() == XdsOutlierRuntime.MAX_KEYS)
                        return Collections.emptyMap();
                    Map<Address, BooleanSupplier> sockets =
                            result.computeIfAbsent(key, ignored -> new LinkedHashMap<>());
                    Map<Address, BooleanSupplier> old = previous == null ? null : previous.outlierEpochs.get(key);
                    for (LbEndpoint endpoint : locality.getLbEndpointsList()) {
                        if (!endpoint.hasEndpoint()
                                || !endpoint.getEndpoint().getAddress().hasSocketAddress()
                                || endpoint.getEndpoint().getAdditionalAddressesCount() != 0) continue;
                        SocketAddress socket =
                                endpoint.getEndpoint().getAddress().getSocketAddress();
                        Address address = new Address(socket.getAddress(), socket.getPortValue());
                        if (sockets.containsKey(address)) continue;
                        if (++addresses > XdsOutlierRuntime.MAX_ADDRESSES) return Collections.emptyMap();
                        BooleanSupplier epoch = old == null ? null : old.get(address);
                        sockets.put(address, epoch == null ? new OutlierEpoch(graph, key, address) : epoch);
                    }
                }
            }
            result.replaceAll((key, sockets) -> immutable(sockets));
            return Collections.unmodifiableMap(result);
        }

        /** Immutable identity stamps with lock-free validity reads; never invoke graph listeners here. */
        public Map<Key, Map<Address, BooleanSupplier>> getOutlierEpochs() {
            return outlierEpochs;
        }

        private static Map<String, String> versions(Map<String, ResourceMetadata> metadata) {
            Map<String, String> versions = new LinkedHashMap<>();
            metadata.forEach((name, value) -> {
                if (value.isPresent()) versions.put(name, value.getVersion());
            });
            return immutable(versions);
        }

        /** Effective versions of resources this graph has actually consumed, never live client metadata. */
        public Map<String, String> getResourceVersions() {
            return resourceVersions;
        }

        public long getRouteGeneration() {
            return routeGeneration;
        }

        public String getResourceVersion(XdsResourceType<?> type, String name) {
            return resourceVersions.get(type.getTypeUrl() + ":" + name);
        }

        private static <K, V> Map<K, V> immutable(Map<K, V> values) {
            return Collections.unmodifiableMap(new LinkedHashMap<>(values));
        }

        public XdsLoadStats getLoadStats() {
            return graph.loadStats;
        }

        public DiscoveryTarget getTarget() {
            return target;
        }

        /** Internal ownership identity, independent of target text, resource versions and security epochs. */
        public boolean isSameGraph(Snapshot other) {
            return other != null && graph == other.graph;
        }

        /** Register picker cleanup without acquiring the graph lock from the picker lock. */
        public Runnable observeTopology(Consumer<Snapshot> observer) {
            if (!graph.closed.get()) {
                graph.topologyObservers.add(observer);
                if (graph.closed.get()) graph.topologyObservers.remove(observer);
            }
            Set<Consumer<Snapshot>> observers = graph.topologyObservers;
            return () -> observers.remove(observer);
        }

        /** A version-only refresh shares its topology and does not invalidate a pick. */
        public boolean hasNewerTopology() {
            Snapshot current = graph.snapshot;
            return clusters != current.clusters || endpoints != current.endpoints;
        }

        /** Lifecycle read only; an immutable accepted snapshot cannot reopen its graph. */
        public boolean isClosed() {
            return graph.closed.get();
        }

        /** The selector reads the latest snapshot and acquires its cluster under the same graph lock. */
        public ClusterLease retainCluster(Function<Snapshot, String> selector) {
            return graph.retainCluster(selector);
        }

        public Listener getListener() {
            return listener;
        }

        public long getDefaultTimeoutNanos() {
            return defaultTimeoutNanos;
        }

        public XdsFaultFilters getFaultFilters() {
            return faultFilters;
        }

        public Map<String, RouteConfiguration> getRoutes() {
            return routes;
        }

        public Map<String, XdsRouteTable> getRouteTables() {
            return routeTables;
        }

        public Map<String, Cluster> getClusters() {
            return clusters;
        }

        public Map<String, ClusterLoadAssignment> getEndpoints() {
            return endpoints;
        }

        public boolean isReady() {
            if (("tri".equals(target.getProtocol()) && (listener == null || routes.isEmpty()))
                    || expectedClusters.isEmpty()
                    || !clusters.keySet().containsAll(expectedClusters)) {
                return false;
            }
            for (String name : expectedClusters) {
                Cluster cluster = clusters.get(name);
                if (cluster.getType() != Cluster.DiscoveryType.EDS || !endpoints.containsKey(edsName(cluster))) {
                    return false;
                }
            }
            return true;
        }
    }
}

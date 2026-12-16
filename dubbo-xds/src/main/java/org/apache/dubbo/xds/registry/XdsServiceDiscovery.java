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
import org.apache.dubbo.metadata.MetadataInfo;
import org.apache.dubbo.metadata.RevisionResolver;
import org.apache.dubbo.registry.NotifyListener;
import org.apache.dubbo.registry.client.AbstractServiceDiscovery;
import org.apache.dubbo.registry.client.ServiceInstance;
import org.apache.dubbo.registry.client.event.ServiceInstancesChangedEvent;
import org.apache.dubbo.registry.client.event.listener.ServiceInstancesChangedListener;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.xds.bootstrap.Bootstrapper;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.BootstrapInfo;
import org.apache.dubbo.xds.client.XdsClient;
import org.apache.dubbo.xds.client.XdsResourceGraph;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.client.XdsRuntimePool;
import org.apache.dubbo.xds.managed.ManagedWorkload;
import org.apache.dubbo.xds.managed.MetadataRevisions;
import org.apache.dubbo.xds.managed.WorkloadReport;
import org.apache.dubbo.xds.security.CertificateFiles;
import org.apache.dubbo.xds.traffic.XdsLoadBalance;
import org.apache.dubbo.xds.traffic.XdsLoadStats;
import org.apache.dubbo.xds.workload.v2.Report;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import com.google.protobuf.Value;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.HealthStatus;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LocalityLbEndpoints;

import static org.apache.dubbo.common.constants.CommonConstants.REGISTRY_LOCAL_FILE_CACHE_ENABLED;
import static org.apache.dubbo.common.constants.RegistryConstants.PROVIDED_BY;
import static org.apache.dubbo.common.constants.RegistryConstants.PROVIDER_PORT;

/** Workload addresses come from xDS. Managed revision hints only optimize metadata retrieval. */
public final class XdsServiceDiscovery extends AbstractServiceDiscovery {
    private final BootstrapInfo bootstrap;
    private final XdsRuntimePool.Lease runtime;
    private final XdsLoadStats.ScopeLease loadStatsLease;
    private final AutoCloseable certificateWatch;
    private final ScheduledThreadPoolExecutor state;
    private final ThreadPoolExecutor workers;
    private final MetadataFetcher metadataFetcher;
    private final ManagedMetadataStore revisionReport;
    private final Map<String, Binding> bindings = new ConcurrentHashMap<>();
    private final long ttlMillis;
    private final long refreshMillis;
    private final int maxEndpoints;
    private final int concurrency;
    private final AtomicLong discardedMetadataResults = new AtomicLong();
    // Only the state thread changes admission, target/endpoint order and counters.
    private final ArrayDeque<Binding> schedulingTargets = new ArrayDeque<>();
    private final Semaphore inspectionSlots = new Semaphore(32);
    private final Map<CompletableFuture<?>, Runnable> inspectionClosers = new ConcurrentHashMap<>();
    private final Set<XdsResourceGraph> diagnosticGraphs = ConcurrentHashMap.newKeySet();
    private final Set<CompletableFuture<Void>> graphHandoffs = ConcurrentHashMap.newKeySet();
    private volatile int submittedTasks;
    private volatile long rejectedTasks;
    private volatile long cancelledTasks;
    private boolean dispatchScheduled;
    private ScheduledFuture<?> wakeup;

    public XdsServiceDiscovery(ApplicationModel applicationModel, URL registryURL) {
        this(applicationModel, registryURL, null);
    }

    XdsServiceDiscovery(ApplicationModel applicationModel, URL registryURL, MetadataFetcher metadataFetcher) {
        this(applicationModel, registryURL, metadataFetcher, loadBootstrap(registryURL));
    }

    private XdsServiceDiscovery(
            ApplicationModel applicationModel,
            URL registryURL,
            MetadataFetcher metadataFetcher,
            BootstrapInfo bootstrap) {
        super(applicationModel, checkedRegistryURL(registryURL));
        this.bootstrap = bootstrap;
        ManagedWorkload workload = ManagedWorkload.get(applicationModel);

        ttlMillis = registryURL.getParameter("xds.metadata.ttl", 60_000L);
        refreshMillis = registryURL.getParameter("xds.metadata.refresh", 30_000L);
        maxEndpoints = registryURL.getParameter("xds.metadata.max-endpoints", 2048);
        concurrency = registryURL.getParameter("xds.metadata.concurrency", 4);
        XdsRuntimePool.Lease acquiredRuntime = null;
        XdsLoadStats.ScopeLease acquiredStats = null;
        try {
            acquiredRuntime = XdsRuntimePool.acquire(bootstrap);
            acquiredStats = acquiredRuntime.getClient().getLoadStats().acquireScope(applicationModel);
            loadStatsLease = acquiredStats;
            runtime = acquiredRuntime;
            revisionReport = workload != null && workload.attachMetadataReport(metadataReport)
                    ? new ManagedMetadataStore(metadataReport)
                    : null;
        } catch (RuntimeException error) {
            if (acquiredStats != null) acquiredStats.close();
            if (acquiredRuntime != null) acquiredRuntime.close();
            refreshCacheFuture.cancel(true);
            metaCacheManager.destroy();
            throw error;
        }
        state = new ScheduledThreadPoolExecutor(1, task -> daemon(task, "dubbo-xds-discovery"));
        state.setRemoveOnCancelPolicy(true);
        workers = new ThreadPoolExecutor(
                concurrency,
                concurrency,
                0,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(concurrency),
                task -> daemon(task, "dubbo-xds-metadata"));
        this.metadataFetcher =
                metadataFetcher == null ? new PointToPointMetadataFetcher(applicationModel) : metadataFetcher;
        if (workload != null) workload.diagnostics(this::reports);
        certificateWatch = runtime.getSecurity()
                .watchCertificates(() -> execute(() -> {
                    for (Binding binding : bindings.values()) {
                        if (binding.snapshot != null) {
                            update(binding, binding.snapshot);
                        }
                    }
                }));
    }

    private List<Report> reports() {
        List<Report> result = new ArrayList<>();
        for (Binding binding : bindings.values()) {
            Snapshot graph = binding.snapshot;
            Report report = WorkloadReport.capture(
                    runtime.getClient(),
                    binding.target,
                    bootstrap.clientListenerName(binding.target.authority()),
                    graph,
                    binding.instances.size(),
                    binding.counts);
            RevisionCache cache = binding.revisions;
            if (cache != null)
                report = report.toBuilder().setMetadataReads(cache.statistics()).build();
            result.add(report);
        }
        return result;
    }

    private static URL checkedRegistryURL(URL url) {
        long ttl = url.getParameter("xds.metadata.ttl", 60_000L);
        long refresh = url.getParameter("xds.metadata.refresh", 30_000L);
        int max = url.getParameter("xds.metadata.max-endpoints", 2048);
        int concurrency = url.getParameter("xds.metadata.concurrency", 4);
        if (ttl < 1 || refresh < 1 || refresh > ttl || max < 1 || concurrency < 1 || concurrency > 64) {
            throw new IllegalArgumentException("Invalid xDS metadata cache or concurrency configuration");
        }
        return url.addParameter(REGISTRY_LOCAL_FILE_CACHE_ENABLED, "false");
    }

    private static BootstrapInfo loadBootstrap(URL registryURL) {
        checkedRegistryURL(registryURL);
        try {
            String file = registryURL.getParameter("xds.bootstrap.file");
            String config = registryURL.getParameter("xds.bootstrap.config");
            long wait = registryURL.getParameter("xds.bootstrap.wait", 30_000L);
            if ((file == null || file.trim().isEmpty())
                    && (config == null || config.trim().isEmpty())) {
                return Bootstrapper.loadDefault(wait);
            }
            return Bootstrapper.load(System.getenv(), file, config, wait);
        } catch (IOException error) {
            throw new IllegalStateException("Unable to load xDS bootstrap", error);
        }
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    URL referenceTargets(URL reference) {
        String services = reference.getParameter(PROVIDED_BY);
        if (services == null || services.trim().isEmpty()) {
            throw new IllegalArgumentException("xDS references require explicit provided-by Kubernetes Services");
        }
        String namespace = MetadataEntryOptions.parameter(
                reference,
                registryURL,
                "provider-namespace",
                bootstrap
                        .getNode()
                        .getMetadata()
                        .getFieldsOrDefault("NAMESPACE", Value.getDefaultInstance())
                        .getStringValue());
        String domain = MetadataEntryOptions.parameter(reference, registryURL, "xds.cluster-domain", "cluster.local");
        String protocol = reference.getParameter("protocol", "tri");
        int port = reference.getParameter(PROVIDER_PORT, registryURL.getParameter(PROVIDER_PORT, 0));
        Set<String> targets = new LinkedHashSet<>();
        for (String service : services.split(",")) {
            DiscoveryTarget target = service.contains("://")
                    ? DiscoveryTarget.parse(service.trim())
                    : DiscoveryTarget.kubernetes(service.trim(), namespace, domain, port, protocol);
            if (!protocol.equals(target.getProtocol())) {
                throw new IllegalArgumentException("Explicit xDS target protocol must match the reference protocol");
            }
            targets.add(target.toString());
        }
        return reference.addParameter(PROVIDED_BY, String.join(",", targets)).addParameter("protocol", protocol);
    }

    URL bindReference(URL reference) {
        return bindReference(reference, null);
    }

    synchronized URL bindReference(URL reference, NotifyListener owner) {
        URL transformed = referenceTargets(reference);
        MetadataEntryConfig config = new MetadataEntryConfig(reference, registryURL);
        Map<String, DiscoveryTarget> targets = new LinkedHashMap<>();
        for (String key : transformed.getParameter(PROVIDED_BY).split(",")) {
            DiscoveryTarget target = DiscoveryTarget.parse(key);
            MetadataEntryOptions options = new MetadataEntryOptions(config, target);
            if (config.gateway != null) config.gateway.validate(target, options.target);
            Binding existing = bindings.get(key);
            if (existing != null && !existing.config.equals(config)) {
                throw new IllegalArgumentException(
                        "References sharing an xDS target must use the same metadata configuration");
            }
            targets.put(key, target);
        }
        targets.forEach((key, target) -> {
            Binding binding = bindings.computeIfAbsent(key, ignored -> new Binding(target, config));
            if (owner != null) binding.owners.add(owner);
            execute(() -> start(binding));
        });
        return transformed;
    }

    void releaseReference(URL targets, NotifyListener owner) {
        for (String key : targets.getParameter(PROVIDED_BY).split(",")) {
            Binding binding = bindings.get(key);
            if (binding != null) {
                binding.owners.remove(owner);
            }
        }
        execute(this::removeUnusedBindings);
    }

    private void removeUnusedBindings() {
        for (Map.Entry<String, Binding> item : bindings.entrySet()) {
            String key = item.getKey();
            boolean used = instanceListeners.stream()
                    .anyMatch(other -> other.getServiceNames().contains(key));
            Binding binding = item.getValue();
            synchronized (this) {
                if (used || !binding.owners.isEmpty() || !bindings.remove(key, binding)) continue;
            }
            close(binding);
        }
        requestDispatch();
    }

    private void start(Binding binding) {
        if (binding.graph != null || bindings.get(binding.target.toString()) != binding || isDestroy()) {
            return;
        }
        binding.graph = new XdsResourceGraph(
                runtime.getClient(),
                bootstrap,
                binding.target,
                snapshot -> dispatchGraph(() -> update(binding, snapshot)),
                error -> binding.lastError = error.getClass().getSimpleName(),
                loadStatsLease.getStats());
        diagnosticGraphs.add(binding.graph);
        schedulingTargets.addLast(binding);
    }

    private MetadataContext metadataContext(Binding binding, DiscoveryTarget target) {
        MetadataContext existing = binding.metadataContexts.get(target);
        if (existing != null) return existing;
        MetadataContext context = new MetadataContext();
        binding.metadataContexts.put(target, context);
        context.graph = XdsResourceGraph.forMetadata(
                runtime.getClient(),
                bootstrap,
                target,
                snapshot -> dispatchGraph(() -> {
                    if (bindings.get(binding.target.toString()) != binding
                            || binding.metadataContexts.get(target) != context
                            || isDestroy()) return;
                    context.snapshot = snapshot;
                    if (binding.snapshot != null) update(binding, binding.snapshot);
                }),
                error -> binding.lastError = "MetadataGraph" + error.getClass().getSimpleName(),
                loadStatsLease.getStats());
        diagnosticGraphs.add(context.graph);
        return context;
    }

    private static DiscoveryTarget destination(DiscoveryTarget source, String cluster) {
        if (!cluster.startsWith("outbound|")) return source;
        String[] parts = cluster.split("\\|", -1);
        if (parts.length != 4) throw new IllegalArgumentException("Invalid Istio outbound cluster identity");
        return new DiscoveryTarget(parts[3], Integer.parseInt(parts[1]), source.getProtocol());
    }

    private void update(Binding binding, Snapshot snapshot) {
        if (bindings.get(binding.target.toString()) != binding || isDestroy()) {
            return;
        }
        binding.snapshot = snapshot;
        ManagedWorkload workload = ManagedWorkload.get(applicationModel);
        if (workload != null) binding.counts.update(snapshot);
        MetadataRevisions hints = workload == null ? null : workload.revisions(binding.target);
        MetadataRevisions previous = binding.hints;
        boolean changed = !Objects.equals(previous, hints);
        if (changed) {
            binding.hints = hints;
            binding.revisions = hints == null
                    ? null
                    : binding.revisions == null
                            ? new RevisionCache(hints, refreshMillis, revisionReport)
                            : binding.revisions.advance(hints);
        }
        Map<String, XdsEndpoint> desired = addresses(snapshot, () -> binding.snapshot, binding);
        Map<String, XdsEndpoint> metadata = new LinkedHashMap<>();
        Map<String, MetadataEntryOptions> options = new LinkedHashMap<>();
        Set<DiscoveryTarget> requiredMetadata = new LinkedHashSet<>();
        Map<DiscoveryTarget, Map<String, List<XdsEndpoint>>> metadataByHost = new LinkedHashMap<>();
        for (Cluster cluster : snapshot.getClusters().values()) {
            DiscoveryTarget destination = destination(binding.target, cluster.getName());
            MetadataEntryOptions entry = new MetadataEntryOptions(binding.config, destination);
            if (!destination.equals(binding.target) || !entry.target.equals(binding.target)) {
                requiredMetadata.add(entry.target);
                MetadataContext context = metadataContext(binding, entry.target);
                Map<String, List<XdsEndpoint>> byHost = new LinkedHashMap<>();
                if (context.snapshot != null && context.snapshot.isReady()) {
                    addresses(context.snapshot, () -> context.snapshot, binding)
                            .values()
                            .forEach(
                                    endpoint -> byHost.computeIfAbsent(endpoint.getHost(), ignored -> new ArrayList<>())
                                            .add(endpoint));
                }
                metadataByHost.put(entry.target, byHost);
            }
        }
        for (DiscoveryTarget target : new ArrayList<>(binding.metadataContexts.keySet())) {
            if (!requiredMetadata.contains(target)) {
                closeGraph(binding.metadataContexts.remove(target).graph);
            }
        }
        desired.forEach((identity, endpoint) -> {
            DiscoveryTarget destination =
                    destination(binding.target, endpoint.getCluster().getName());
            MetadataEntryOptions entry = new MetadataEntryOptions(binding.config, destination);
            options.put(identity, entry);
            if (destination.equals(binding.target) && entry.target.equals(binding.target)) {
                metadata.put(identity, endpoint);
            } else {
                List<XdsEndpoint> candidates =
                        metadataByHost.get(entry.target).getOrDefault(endpoint.getHost(), Collections.emptyList());
                if (candidates.size() == 1) metadata.put(identity, candidates.get(0));
                else
                    binding.lastError =
                            candidates.isEmpty() ? "MetadataEndpointUnavailable" : "MetadataEndpointAmbiguous";
            }
        });
        for (String identity : new ArrayList<>(binding.entries.keySet())) {
            Entry old = binding.entries.get(identity);
            if (!desired.containsKey(identity)
                    || !old.endpoint.hasSameMetadataContext(desired.get(identity))
                    || (old.metadataEndpoint == null
                            ? metadata.get(identity) != null
                            : !old.metadataEndpoint.hasSameMetadataContext(metadata.get(identity)))) {
                cancel(old);
                binding.entries.remove(identity);
            } else if (changed && old.endpoint == old.metadataEndpoint && old.endpoint.gateway() == null) {
                // IP reuse and a process restart both change the stamp, even if the old
                // revision is still advertised by another replica. Never carry that entry over.
                if (hints != null
                        && hints.sameAuthority(previous)
                        && hints.sameMember(
                                previous, XdsEndpoint.endpointKey(old.endpoint.getHost(), old.endpoint.getPort()))
                        && (old.metadata == null || hints.matches(old.metadata.getApp(), old.metadata.getRevision())))
                    continue;
                cancel(old);
                binding.entries.put(
                        identity, new Entry(desired.get(identity), metadata.get(identity), options.get(identity)));
            }
        }
        for (Map.Entry<String, XdsEndpoint> item : desired.entrySet()) {
            Entry entry = binding.entries.get(item.getKey());
            if (entry == null && binding.entries.size() < maxEndpoints) {
                entry = new Entry(item.getValue(), metadata.get(item.getKey()), options.get(item.getKey()));
                binding.entries.put(item.getKey(), entry);
            } else if (entry != null) {
                entry.endpoint = item.getValue();
                entry.metadataEndpoint = metadata.get(item.getKey());
            } else {
                binding.lastError = "MetadataEndpointLimit";
            }
        }
        publish(binding);
        requestDispatch();
    }

    private Map<String, XdsEndpoint> addresses(Snapshot snapshot, Supplier<Snapshot> current, Binding binding) {
        GatewayRoute gateway = binding.config.gateway;
        Map<String, XdsEndpoint> desired = new LinkedHashMap<>();
        for (Cluster cluster : snapshot.getClusters().values()) {
            String eds = cluster.getEdsClusterConfig().getServiceName();
            ClusterLoadAssignment assignment = snapshot.getEndpoints().get(eds.isEmpty() ? cluster.getName() : eds);
            if (assignment == null) {
                continue;
            }
            for (LocalityLbEndpoints locality : assignment.getEndpointsList()) {
                if (locality.hasLoadBalancingWeight()
                        && locality.getLoadBalancingWeight().getValue() == 0) {
                    continue;
                }
                for (LbEndpoint endpoint : locality.getLbEndpointsList()) {
                    if ((endpoint.getHealthStatus() != HealthStatus.UNKNOWN
                                    && endpoint.getHealthStatus() != HealthStatus.HEALTHY)
                            || (!("tri".equals(snapshot.getTarget().getProtocol())
                                            && XdsLoadBalance.ignoresEndpointWeights(cluster))
                                    && endpoint.hasLoadBalancingWeight()
                                    && endpoint.getLoadBalancingWeight().getValue() == 0)) {
                        continue;
                    }
                    XdsEndpoint address = new XdsEndpoint(
                            snapshot, cluster, locality, endpoint, runtime.getSecurity(), current, gateway);
                    if (gateway != null) {
                        try {
                            gateway.validate(snapshot.getTarget(), snapshot.getTarget());
                            GatewayRoute.workloadPort(address);
                        } catch (IllegalStateException | IllegalArgumentException invalidGateway) {
                            // A non-gateway EDS address must never retain the previous endpoint or its metadata.
                            continue;
                        }
                    }
                    if (ManagedWorkload.get(applicationModel) != null) {
                        address.counts(binding.counts);
                    }
                    desired.put(address.identity(), address);
                }
            }
        }
        return desired;
    }

    private void requestDispatch() {
        if (dispatchScheduled || isDestroy()) return;
        dispatchScheduled = true;
        execute(() -> {
            dispatchScheduled = false;
            refresh();
        });
    }

    private void fetch(Binding binding, Entry entry) {
        MetadataTask task = new MetadataTask(binding, entry);
        entry.task = task;
        submittedTasks++;
        try {
            workers.execute(task);
        } catch (RejectedExecutionException rejected) {
            entry.task = null;
            release(task);
            rejectedTasks++;
            entry.nextAttempt = System.currentTimeMillis()
                    + retryDelay(1, ThreadLocalRandom.current().nextDouble());
            binding.lastError = "MetadataQueueFull";
        }
    }

    private void release(MetadataTask task) {
        if (!task.released) {
            task.released = true;
            submittedTasks--;
        }
    }

    private void cancel(Entry entry) {
        MetadataTask task = entry.task;
        if (task == null) return;
        entry.task = null;
        if (task.cancel(true)) cancelledTasks++;
        // FutureTask.cancel alone leaves a tombstone in ThreadPoolExecutor's queue.
        // A running, interruption-ignoring task retains admission until its run() actually exits.
        if (workers.remove(task)) release(task);
    }

    private void finished(MetadataTask task) {
        release(task);
        if (task.result.invoked) {
            if (task.isCancelled() || task.entry.task != task) discardedMetadataResults.incrementAndGet();
            else complete(task.binding, task.entry, task.result.metadata, task.result.failure);
        }
        requestDispatch();
    }

    private void complete(Binding binding, Entry entry, MetadataInfo metadata, Throwable failure) {
        if (isDestroy()
                || bindings.get(binding.target.toString()) != binding
                || binding.entries.get(entry.endpoint.identity()) != entry) {
            discardedMetadataResults.incrementAndGet();
            return;
        }
        entry.task = null;
        long now = System.currentTimeMillis();
        if (failure == null && metadata != null) {
            binding.metadataSuccesses++;
            entry.lastFailure = null;
            entry.failureCauses = Collections.emptyList();
            entry.metadata = metadata;
            entry.expires = now + ttlMillis;
            entry.nextAttempt = now
                    + refreshDelay(
                            ttlMillis,
                            refreshMillis,
                            ThreadLocalRandom.current().nextDouble());
            entry.failures = 0;
            if (binding.entries.values().stream().allMatch(item -> item.metadataEndpoint != null)) {
                binding.lastError = null;
            }
        } else {
            binding.metadataFailures++;
            if (failure != null && binding.hints != null) {
                TriRpcStatus.Code code = TriRpcStatus.getStatus(failure).code;
                if (code == TriRpcStatus.Code.PERMISSION_DENIED
                        || code == TriRpcStatus.Code.UNAUTHENTICATED
                        || failure instanceof SecurityException
                        || failure instanceof RevisionCache.InvalidMetadata) {
                    entry.metadata = null;
                }
            }
            entry.lastFailure = failure == null
                    ? "EMPTY_METADATA"
                    : TriRpcStatus.getStatus(failure).code.name();
            entry.failureCauses = failureCauses(failure);
            entry.failures = Math.min(entry.failures + 1, 5);
            entry.nextAttempt =
                    now + retryDelay(entry.failures, ThreadLocalRandom.current().nextDouble());
            binding.lastError =
                    failure == null ? "EmptyMetadata" : failure.getClass().getSimpleName();
        }
        // A burst of successful probes should not rebuild all N instances N times.
        // Failures, withdrawals and the first available address remain visible immediately.
        if (failure != null || binding.instances.isEmpty()) publish(binding);
        else if (!binding.publishPending) {
            binding.publishPending = true;
            state.schedule(
                    () -> {
                        binding.publishPending = false;
                        if (!isDestroy() && bindings.get(binding.target.toString()) == binding) publish(binding);
                    },
                    10,
                    TimeUnit.MILLISECONDS);
        }
    }

    private void refresh() {
        if (isDestroy()) return;
        if (wakeup != null) wakeup.cancel(false);
        long now = System.currentTimeMillis();
        ManagedWorkload workload = ManagedWorkload.get(applicationModel);
        for (Binding binding : schedulingTargets) {
            if (binding.snapshot != null
                    && !Objects.equals(binding.hints, workload == null ? null : workload.revisions(binding.target))) {
                // A new workload declaration can arrive without a corresponding ADS update.
                update(binding, binding.snapshot);
                continue;
            }
            boolean expired = false;
            for (Entry entry : binding.entries.values()) {
                if (entry.metadata != null && now >= entry.expires) {
                    entry.metadata = null;
                    expired = true;
                }
            }
            if (expired) publish(binding);
        }
        // No speculative backlog: at most concurrency tasks are admitted, including
        // cancelled calls that have not stopped. Each target gets one turn per round.
        int idleTargets = 0;
        int attempts = 0;
        while (submittedTasks < concurrency && attempts < concurrency && idleTargets < schedulingTargets.size()) {
            Binding binding = schedulingTargets.removeFirst();
            schedulingTargets.addLast(binding);
            Entry ready = null;
            for (Entry entry : binding.entries.values()) {
                if (entry.task == null && entry.metadataEndpoint != null && now >= entry.nextAttempt) {
                    ready = entry;
                    break;
                }
            }
            if (ready == null) {
                idleTargets++;
            } else {
                idleTargets = 0;
                // Rotate endpoints too, so retries cannot indefinitely overtake unseen endpoints.
                String identity = ready.endpoint.identity();
                binding.entries.remove(identity);
                binding.entries.put(identity, ready);
                attempts++;
                fetch(binding, ready);
            }
        }
        // The agent can update revision hints independently of ADS and the metadata TTL.
        long next = workload != null && !schedulingTargets.isEmpty() ? now + 500 : Long.MAX_VALUE;
        for (Binding binding : schedulingTargets) {
            for (Entry entry : binding.entries.values()) {
                if (entry.metadata != null) next = Math.min(next, entry.expires);
                if (entry.task == null && entry.metadataEndpoint != null && entry.nextAttempt > now)
                    next = Math.min(next, entry.nextAttempt);
            }
        }
        // Due work at full capacity waits for a completion, not a zero-delay polling loop.
        wakeup = next == Long.MAX_VALUE
                ? null
                : state.schedule(this::refresh, Math.max(0, next - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
    }

    /** Early-only 20% jitter, with a TTL safety margin even when refresh equals TTL. */
    static long refreshDelay(long ttl, long refresh, double sample) {
        long latest = Math.min(refresh, ttl - Math.max(1, ttl / 10));
        return Math.min(latest, (long) (latest * (0.8 + 0.2 * sample)));
    }

    /** Exponential retry delay with +/-20% jitter and a hard 30-second upper bound. */
    static long retryDelay(int failures, double sample) {
        long base = Math.min(30_000, 1000L << (Math.min(Math.max(failures, 1), 5) - 1));
        return Math.min(30_000, (long) (base * (0.8 + 0.4 * sample)));
    }

    private void publish(Binding binding) {
        List<ServiceInstance> instances = new ArrayList<>();
        for (Entry entry : binding.entries.values()) {
            if (entry.metadata != null && entry.expires > System.currentTimeMillis()) {
                instances.add(new XdsServiceInstance(entry.endpoint, entry.metadata, applicationModel));
            }
        }
        binding.instances = Collections.unmodifiableList(instances);
        ServiceInstancesChangedEvent event = new ServiceInstancesChangedEvent(binding.target.toString(), instances);
        for (ServiceInstancesChangedListener listener : instanceListeners) {
            if (listener.getServiceNames().contains(binding.target.toString())) {
                try {
                    listener.onEvent(event);
                } catch (RuntimeException error) {
                    binding.lastError = "InstanceListenerFailure";
                }
            }
        }
    }

    private void dispatchGraph(Runnable update) {
        CompletableFuture<Void> accepted = new CompletableFuture<>();
        graphHandoffs.add(accepted);
        try {
            if (isDestroy()) return;
            runtime.getClient().trackDiscoveryHandoff(accepted);
            state.execute(() -> {
                // Acknowledge dequeue before doing work that could depend on later ADS responses.
                graphHandoffs.remove(accepted);
                accepted.complete(null);
                if (!isDestroy()) update.run();
            });
        } catch (RejectedExecutionException shutdown) {
            if (!isDestroy()) throw shutdown;
        } finally {
            if (isDestroy() || state.isShutdown()) {
                graphHandoffs.remove(accepted);
                accepted.complete(null);
            }
        }
    }

    private void execute(Runnable task) {
        if (!isDestroy()) {
            try {
                state.execute(task);
            } catch (RejectedExecutionException shutdown) {
                if (!isDestroy()) {
                    throw shutdown;
                }
            }
        }
    }

    @Override
    public Set<String> getServices() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(bindings.keySet()));
    }

    /** Connection state of the existing runtime; inspection never acquires another ADS lease. */
    public String inspectConnectionState() {
        return isDestroy() ? "CLOSED" : runtime.getClient().getConnectionState();
    }

    /** Shared session counters contain no target names. Handoff count is local to this discovery. */
    public Map<String, Long> inspectAdsFlowControl() {
        if (isDestroy()) return Collections.emptyMap();
        Map<String, Long> status = new LinkedHashMap<>(runtime.getClient().inspectAdsFlowControl());
        status.put("pendingDiscoveryUpdates", (long) graphHandoffs.size());
        return Collections.unmodifiableMap(status);
    }

    /** Only this discovery's subscriptions; sharing ADS must not expose another application's topology. */
    public Map<String, XdsClient.ResourceMetadata> inspectResources() {
        if (isDestroy()) return Collections.emptyMap();
        Map<String, XdsClient.ResourceMetadata> all = runtime.getClient().getResourceMetadata();
        Map<String, XdsClient.ResourceMetadata> scoped = new LinkedHashMap<>();
        for (XdsResourceGraph graph : diagnosticGraphs) {
            for (String name : graph.inspectResourceNames()) {
                XdsClient.ResourceMetadata metadata = all.get(name);
                if (metadata != null) scoped.put(name, metadata);
            }
        }
        return Collections.unmodifiableMap(scoped);
    }

    /** LRS states use bootstrap server indexes and never expose channel credentials or addresses. */
    public Map<String, String> inspectLoadReporting() {
        return isDestroy() ? Collections.emptyMap() : runtime.getClient().getLoadReportingStates();
    }

    /** LRS backlog is shared by this runtime, just like the reporting streams. */
    public Map<String, Long> inspectLoadReportBacklog() {
        return isDestroy()
                ? Collections.emptyMap()
                : runtime.getClient().getLoadStats().getReports().inspectBacklog();
    }

    /** Shared certificate state excludes bootstrap configuration and never initiates file loading. */
    public Map<String, CertificateFiles.Status> inspectCertificateProviders() {
        return isDestroy() ? Collections.emptyMap() : runtime.getSecurity().inspectCertificateProviders();
    }

    /** Opaque identity used to avoid double-counting a shared accounting view in one application. */
    public Object getLoadStatsIdentity() {
        return loadStatsLease.getStats();
    }

    /** Application totals include business and metadata attempts across its references and registries. */
    public List<XdsLoadStats.Snapshot> inspectLoadStats() {
        return isDestroy() ? Collections.emptyList() : loadStatsLease.getStats().snapshot();
    }

    /** A serialized diagnostic snapshot; it excludes bootstrap contents, credentials and metadata payloads. */
    public CompletableFuture<Map<String, TargetStatus>> inspectTargets() {
        return inspection(
                () -> {
                    Map<String, TargetStatus> statuses = new LinkedHashMap<>();
                    bindings.forEach((name, binding) -> statuses.put(
                            name,
                            new TargetStatus(
                                    binding.entries.size(),
                                    binding.instances.size(),
                                    binding.graph == null ? 0 : binding.graph.getCandidateGeneration(),
                                    binding.snapshot == null ? 0 : binding.snapshot.getRouteGeneration(),
                                    binding.graph == null ? null : binding.graph.getWaitingFor(),
                                    binding.snapshot != null
                                            && binding.snapshot.isReady()
                                            && binding.metadataContexts.values().stream()
                                                    .allMatch(context ->
                                                            context.snapshot != null && context.snapshot.isReady()),
                                    binding.lastError,
                                    binding.metadataSuccesses,
                                    binding.metadataFailures,
                                    metadataFailures(binding),
                                    metadataFailureCauses(binding))));
                    return Collections.unmodifiableMap(statuses);
                },
                Collections::emptyMap);
    }

    /**
     * Pull-only executor gauges for metrics. Pending endpoint counts require the serialized
     * inspectMetadataScheduler query and are intentionally not computed by this view.
     */
    public MetadataSchedulerStatus inspectMetadataExecutor() {
        return new MetadataSchedulerStatus(
                concurrency,
                workers.getQueue().size(),
                workers.getActiveCount(),
                isDestroy() ? 0 : submittedTasks,
                0,
                rejectedTasks,
                cancelledTasks,
                Collections.emptyMap());
    }

    /**
     * State-serialized admission diagnostics. Pending endpoints are due, fetchable entries without
     * a submitted task; backoff and unavailable addresses are excluded. Executor gauges are live,
     * not an atomic pair. Closed snapshots retain totals and executor gauges, not pending state.
     */
    public CompletableFuture<MetadataSchedulerStatus> inspectMetadataScheduler() {
        return inspection(
                () -> {
                    Map<String, Integer> pending = new LinkedHashMap<>();
                    long now = System.currentTimeMillis();
                    int total = 0;
                    for (Binding binding : schedulingTargets) {
                        int count = 0;
                        for (Entry entry : binding.entries.values()) {
                            if (entry.task == null && entry.metadataEndpoint != null && now >= entry.nextAttempt)
                                count++;
                        }
                        pending.put(binding.target.toString(), count);
                        total += count;
                    }
                    return new MetadataSchedulerStatus(
                            concurrency,
                            workers.getQueue().size(),
                            workers.getActiveCount(),
                            submittedTasks,
                            total,
                            rejectedTasks,
                            cancelledTasks,
                            pending);
                },
                this::closedSchedulerStatus);
    }

    /** Bound diagnostic work as well as its response; cancelled queries are removed from the state queue. */
    private <T> CompletableFuture<T> inspection(Supplier<T> snapshot, Supplier<T> closedSnapshot) {
        if (isDestroy()) return CompletableFuture.completedFuture(closedSnapshot.get());
        CompletableFuture<T> result = new CompletableFuture<>();
        if (!inspectionSlots.tryAcquire()) {
            result.completeExceptionally(new RejectedExecutionException("xDS diagnostic queue is saturated"));
            return result;
        }
        AtomicReference<ScheduledFuture<?>> task = new AtomicReference<>();
        inspectionClosers.put(result, () -> result.complete(closedSnapshot.get()));
        result.whenComplete((value, error) -> {
            inspectionClosers.remove(result);
            ScheduledFuture<?> queued = task.get();
            if (queued != null) queued.cancel(false);
            inspectionSlots.release();
        });
        try {
            task.set(state.schedule(
                    () -> {
                        if (result.isDone()) return;
                        try {
                            result.complete(isDestroy() ? closedSnapshot.get() : snapshot.get());
                        } catch (Throwable error) {
                            result.completeExceptionally(error);
                        }
                    },
                    0,
                    TimeUnit.NANOSECONDS));
            // Completion can race scheduling or shutdown before the handle is installed.
            if (result.isDone()) task.get().cancel(false);
            else if (isDestroy()) result.complete(closedSnapshot.get());
        } catch (RejectedExecutionException closed) {
            result.complete(closedSnapshot.get());
        }
        return result;
    }

    private MetadataSchedulerStatus closedSchedulerStatus() {
        return new MetadataSchedulerStatus(
                concurrency,
                workers.getQueue().size(),
                workers.getActiveCount(),
                0,
                0,
                rejectedTasks,
                cancelledTasks,
                Collections.emptyMap());
    }

    public long getDiscardedMetadataResults() {
        return discardedMetadataResults.get();
    }

    @Override
    public List<ServiceInstance> getInstances(String serviceName) {
        Binding binding = bindings.get(serviceName);
        return binding == null ? Collections.emptyList() : binding.instances;
    }

    @Override
    public ServiceInstancesChangedListener createListener(Set<String> serviceNames) {
        return new XdsServiceInstancesChangedListener(serviceNames, this);
    }

    @Override
    public void addServiceInstancesChangedListener(ServiceInstancesChangedListener listener) {
        instanceListeners.add(listener);
    }

    @Override
    public void removeServiceInstancesChangedListener(ServiceInstancesChangedListener listener) {
        instanceListeners.remove(listener);
        execute(this::removeUnusedBindings);
    }

    @Override
    public long getDelay() {
        return 0;
    }

    @Override
    protected void reportMetadata(MetadataInfo info) {
        if (revisionReport == null) {
            super.reportMetadata(info);
            return;
        }
        if (info == null) return;
        cacheLocalMetadata(info);
        revisionReport.publish(info);
    }

    @Override
    protected void doRegister(ServiceInstance instance) {
        ManagedWorkload managed = ManagedWorkload.get(applicationModel);
        if (managed != null) managed.publish(instance.getServiceMetadata());
    }

    @Override
    protected void doUpdate(ServiceInstance previous, ServiceInstance next) {
        if (ManagedWorkload.get(applicationModel) == null) {
            super.doUpdate(previous, next);
            return;
        }
        // Publish the replacement in one Sync. A metadata change is not a provider shutdown.
        MetadataInfo info = next.getServiceMetadata();
        if (RevisionResolver.EMPTY_REVISION.equals(info.getRevision())) {
            doUnregister(previous);
        } else {
            reportMetadata(info);
            doRegister(next);
        }
    }

    @Override
    protected void doUnregister(ServiceInstance instance) {
        if (revisionReport != null) revisionReport.withdraw();
        ManagedWorkload managed = ManagedWorkload.get(applicationModel);
        if (managed != null) managed.withdraw();
    }

    private void closeGraph(XdsResourceGraph graph) {
        diagnosticGraphs.remove(graph);
        graph.close();
    }

    private void close(Binding binding) {
        if (binding == null) {
            return;
        }
        schedulingTargets.remove(binding);
        binding.snapshot = null;
        if (binding.graph != null) {
            closeGraph(binding.graph);
        }
        binding.metadataContexts.values().forEach(context -> closeGraph(context.graph));
        binding.metadataContexts.clear();
        binding.entries.values().forEach(this::cancel);
        binding.entries.clear();
    }

    @Override
    protected void doDestroy() throws Exception {
        Throwable failure = null;
        try {
            certificateWatch.close();
        } catch (Throwable t) {
            failure = t;
        }
        try {
            state.shutdownNow();
        } catch (Throwable t) {
            failure = appendFailure(failure, t);
        }
        for (CompletableFuture<Void> accepted : graphHandoffs) {
            try {
                accepted.complete(null);
            } catch (Throwable t) {
                failure = appendFailure(failure, t);
            }
        }
        graphHandoffs.clear();
        try {
            state.awaitTermination(5, TimeUnit.SECONDS);
        } catch (Throwable t) {
            failure = appendFailure(failure, t);
        }
        for (Binding binding : bindings.values()) {
            try {
                close(binding);
            } catch (Throwable t) {
                failure = appendFailure(failure, t);
            }
        }
        bindings.clear();
        instanceListeners.clear();
        try {
            workers.shutdownNow();
        } catch (Throwable t) {
            failure = appendFailure(failure, t);
        }
        try {
            if (revisionReport != null) {
                revisionReport.close();
            }
        } catch (Throwable t) {
            failure = appendFailure(failure, t);
        }
        for (Runnable closer : inspectionClosers.values()) {
            try {
                closer.run();
            } catch (Throwable t) {
                failure = appendFailure(failure, t);
            }
        }
        try {
            loadStatsLease.close();
        } catch (Throwable t) {
            failure = appendFailure(failure, t);
        }
        try {
            runtime.close();
        } catch (Throwable t) {
            failure = appendFailure(failure, t);
        }
        if (failure != null) {
            if (failure instanceof Exception) {
                throw (Exception) failure;
            }
            throw (Error) failure;
        }
    }

    private static Throwable appendFailure(Throwable failure, Throwable t) {
        if (failure == null) {
            return t;
        }
        if (failure != t) {
            failure.addSuppressed(t);
        }
        return failure;
    }

    @Override
    public String toString() {
        return "Istio xDS ServiceDiscovery[targets=" + bindings.size() + "]";
    }

    private static Map<String, String> metadataFailures(Binding binding) {
        Map<String, String> failures = new LinkedHashMap<>();
        binding.entries.forEach((identity, entry) -> {
            if (entry.lastFailure != null) failures.put(identity, entry.lastFailure);
        });
        return Collections.unmodifiableMap(failures);
    }

    private static Map<String, List<String>> metadataFailureCauses(Binding binding) {
        Map<String, List<String>> causes = new LinkedHashMap<>();
        binding.entries.forEach((identity, entry) -> {
            if (!entry.failureCauses.isEmpty()) causes.put(identity, entry.failureCauses);
        });
        return Collections.unmodifiableMap(causes);
    }

    /** Type names only: messages and stack traces may contain credentials or metadata payloads. */
    static List<String> failureCauses(Throwable failure) {
        List<String> causes = new ArrayList<>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        while (failure != null && causes.size() < 8 && seen.add(failure)) {
            causes.add(failure.getClass().getName());
            failure = failure.getCause();
        }
        return Collections.unmodifiableList(causes);
    }

    private final class MetadataTask extends FutureTask<Void> {
        final Binding binding;
        final Entry entry;
        final FetchResult result;
        boolean released;

        MetadataTask(Binding binding, Entry entry) {
            this(
                    binding,
                    entry,
                    entry.endpoint,
                    entry.metadataEndpoint,
                    entry.endpoint == entry.metadataEndpoint && entry.endpoint.gateway() == null
                            ? binding.revisions
                            : null,
                    new FetchResult());
        }

        private MetadataTask(
                Binding binding,
                Entry entry,
                XdsEndpoint endpoint,
                XdsEndpoint metadataEndpoint,
                RevisionCache revisions,
                FetchResult result) {
            super(() -> {
                result.invoked = true;
                try {
                    result.metadata = metadataFetcher.fetch(endpoint, metadataEndpoint, entry.options, revisions);
                } catch (Exception error) {
                    result.failure = error;
                }
                return null;
            });
            this.binding = binding;
            this.entry = entry;
            this.result = result;
        }

        @Override
        public void run() {
            try {
                super.run();
            } finally {
                // FutureTask.done runs on cancel, before an uncooperative transport has stopped.
                // Release capacity only here (or after successfully removing a queued task).
                if (isDestroy()) {
                    if (result.invoked) discardedMetadataResults.incrementAndGet();
                } else execute(() -> finished(this));
            }
        }
    }

    private static final class FetchResult {
        boolean invoked;
        MetadataInfo metadata;
        Throwable failure;
    }

    private static final class Binding {
        final DiscoveryTarget target;
        final MetadataEntryConfig config;
        final WorkloadReport.Window counts = new WorkloadReport.Window();
        final Map<DiscoveryTarget, MetadataContext> metadataContexts = new LinkedHashMap<>();
        final Map<String, Entry> entries = new LinkedHashMap<>();
        MetadataRevisions hints;
        volatile RevisionCache revisions;
        final Set<NotifyListener> owners = ConcurrentHashMap.newKeySet();
        XdsResourceGraph graph;
        volatile Snapshot snapshot;
        volatile String lastError;
        boolean publishPending;
        long metadataSuccesses;
        long metadataFailures;
        volatile List<ServiceInstance> instances = Collections.emptyList();

        Binding(DiscoveryTarget target, MetadataEntryConfig config) {
            this.target = target;
            this.config = config;
        }
    }

    private static final class MetadataContext {
        XdsResourceGraph graph;
        volatile Snapshot snapshot;
    }

    private static final class Entry {
        final MetadataEntryOptions options;
        XdsEndpoint endpoint;
        XdsEndpoint metadataEndpoint;
        MetadataInfo metadata;
        MetadataTask task;
        long expires;
        long nextAttempt;
        int failures;
        String lastFailure;
        List<String> failureCauses = Collections.emptyList();

        Entry(XdsEndpoint endpoint, XdsEndpoint metadataEndpoint, MetadataEntryOptions options) {
            this.endpoint = endpoint;
            this.metadataEndpoint = metadataEndpoint;
            this.options = options;
        }
    }

    public static final class MetadataSchedulerStatus {
        private final int concurrencyLimit;
        private final int queuedTasks;
        private final int activeTasks;
        private final int submittedTasks;
        private final int pendingEndpoints;
        private final long rejectedTasks;
        private final long cancelledTasks;
        private final Map<String, Integer> pendingEndpointsByTarget;

        private MetadataSchedulerStatus(
                int concurrencyLimit,
                int queuedTasks,
                int activeTasks,
                int submittedTasks,
                int pendingEndpoints,
                long rejectedTasks,
                long cancelledTasks,
                Map<String, Integer> pending) {
            this.concurrencyLimit = concurrencyLimit;
            this.queuedTasks = queuedTasks;
            this.activeTasks = activeTasks;
            this.submittedTasks = submittedTasks;
            this.pendingEndpoints = pendingEndpoints;
            this.rejectedTasks = rejectedTasks;
            this.cancelledTasks = cancelledTasks;
            this.pendingEndpointsByTarget = Collections.unmodifiableMap(new LinkedHashMap<>(pending));
        }

        public int getConcurrencyLimit() {
            return concurrencyLimit;
        }

        public int getQueuedTasks() {
            return queuedTasks;
        }

        /** Includes cancelled calls until the worker actually stops. */
        public int getActiveTasks() {
            return activeTasks;
        }

        /** Admitted tasks awaiting actual worker exit and state completion; never above the limit. */
        public int getSubmittedTasks() {
            return submittedTasks;
        }

        public int getPendingEndpoints() {
            return pendingEndpoints;
        }

        public Map<String, Integer> getPendingEndpointsByTarget() {
            return pendingEndpointsByTarget;
        }

        /** Cumulative executor submission rejections, not endpoints deferred by admission control. */
        public long getRejectedTasks() {
            return rejectedTasks;
        }

        /** Cumulative successful FutureTask cancellations, including removed queued tasks. */
        public long getCancelledTasks() {
            return cancelledTasks;
        }
    }

    public static final class TargetStatus {
        private final int discoveredEndpoints;
        private final int availableInstances;
        private final long candidateGeneration;
        private final long routeGeneration;
        private final String waitingFor;
        private final boolean graphReady;
        private final String lastError;
        private final long metadataSuccesses;
        private final long metadataFailures;
        private final Map<String, String> metadataFailureStatuses;
        private final Map<String, List<String>> metadataFailureCauses;

        TargetStatus(
                int discoveredEndpoints,
                int availableInstances,
                long candidateGeneration,
                long routeGeneration,
                String waitingFor,
                boolean graphReady,
                String lastError,
                long metadataSuccesses,
                long metadataFailures,
                Map<String, String> metadataFailureStatuses,
                Map<String, List<String>> metadataFailureCauses) {
            this.discoveredEndpoints = discoveredEndpoints;
            this.availableInstances = availableInstances;
            this.candidateGeneration = candidateGeneration;
            this.routeGeneration = routeGeneration;
            this.waitingFor = waitingFor;
            this.graphReady = graphReady;
            this.lastError = lastError;
            this.metadataSuccesses = metadataSuccesses;
            this.metadataFailures = metadataFailures;
            this.metadataFailureStatuses = metadataFailureStatuses;
            this.metadataFailureCauses = metadataFailureCauses;
        }

        public long getCandidateGeneration() {
            return candidateGeneration;
        }

        public long getRouteGeneration() {
            return routeGeneration;
        }

        public String getWaitingFor() {
            return waitingFor;
        }

        public long getMetadataSuccesses() {
            return metadataSuccesses;
        }

        public long getMetadataFailures() {
            return metadataFailures;
        }

        public Map<String, String> getMetadataFailureStatuses() {
            return metadataFailureStatuses;
        }

        public Map<String, List<String>> getMetadataFailureCauses() {
            return metadataFailureCauses;
        }

        public int getDiscoveredEndpoints() {
            return discoveredEndpoints;
        }

        public int getAvailableInstances() {
            return availableInstances;
        }

        public boolean isGraphReady() {
            return graphReady;
        }

        public String getLastError() {
            return lastError;
        }
    }
}

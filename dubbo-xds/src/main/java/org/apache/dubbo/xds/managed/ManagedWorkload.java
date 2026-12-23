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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.Version;
import org.apache.dubbo.metadata.MetadataInfo;
import org.apache.dubbo.metadata.report.MetadataReport;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.xds.registry.DiscoveryTarget;
import org.apache.dubbo.xds.transport.XdsTransport;
import org.apache.dubbo.xds.workload.v2.Binding;
import org.apache.dubbo.xds.workload.v2.Contract;
import org.apache.dubbo.xds.workload.v2.Report;
import org.apache.dubbo.xds.workload.v2.SyncRequest;
import org.apache.dubbo.xds.workload.v2.SyncResponse;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import io.grpc.Status;

/**
 * One full-state exchange per application, independently of the ADS stream. The agent authenticates
 * to the control plane. The application never receives its projected service account token.
 */
public final class ManagedWorkload implements AutoCloseable {
    private static final String KEY = ManagedWorkload.class.getName();

    interface Agent extends AutoCloseable {
        SyncResponse sync(SyncRequest request);

        @Override
        default void close() {}
    }

    private static final class LocalAgent implements Agent {
        final XdsTransport transport;
        final WorkloadExchange exchange;

        LocalAgent(String socket) {
            transport = XdsTransport.localAgent(socket);
            exchange = new WorkloadExchange(transport.getChannel());
        }

        public SyncResponse sync(SyncRequest request) {
            return exchange.sync(request);
        }

        public void close() {
            transport.close();
        }
    }

    // Rotate on each application restart, including a restart inside the same Pod.
    final String incarnation = UUID.randomUUID().toString();
    final WorkloadReport.CallCounters served = new WorkloadReport.CallCounters();
    private final Agent agent;
    private final boolean useMetadataCenter;
    private MappingCandidates candidates;
    private final int port;
    private final String application;
    private final ScheduledExecutorService executor;
    private final AtomicBoolean queued = new AtomicBoolean();
    private final Set<Contract> providers = new LinkedHashSet<>();
    private final Map<Consumer<Binding>, Contract> references = new IdentityHashMap<>();
    private final Object exchange = new Object();
    private volatile String failure;
    private volatile Supplier<Iterable<Report>> diagnostics;

    public void diagnostics(Supplier<Iterable<Report>> source) {
        diagnostics = source;
    }

    private long expires;
    private boolean started;
    private boolean registered;
    private boolean revisionSupport;
    private String metadataRevision;
    private volatile Map<DiscoveryTarget, MetadataRevisions> revisions = Collections.emptyMap();
    private boolean declared;
    private boolean closed;
    private int inFlight;

    synchronized boolean tryEnter() {
        if (closed) return false;
        inFlight++;
        return true;
    }

    synchronized void leave() {
        if (--inFlight == 0 && closed) notifyAll();
    }

    private synchronized void awaitCalls(long deadline) {
        while (inFlight > 0) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return;
            try {
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private long generation;

    public static ManagedWorkload get(ApplicationModel model) {
        return model.getAttribute(KEY, ManagedWorkload.class);
    }

    static void enable(ApplicationModel model, String socket, int port, boolean useMetadataCenter) {
        Agent agent = model.getAttribute(Agent.class.getName(), Agent.class);
        ManagedWorkload workload = new ManagedWorkload(
                model.getApplicationName(), port, agent == null ? new LocalAgent(socket) : agent, useMetadataCenter);
        model.setAttribute(KEY, workload);
        model.addDestroyListener(ignored -> workload.close());
    }

    ManagedWorkload(String application, int port, Agent agent) {
        this(application, port, agent, false);
    }

    ManagedWorkload(String application, int port, Agent agent, boolean useMetadataCenter) {
        this.useMetadataCenter = useMetadataCenter;
        this.application = application;
        this.agent = agent;
        this.port = port;
        executor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "dubbo-workload-sync");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::refresh, 5, 5, TimeUnit.SECONDS);
    }

    public MetadataRevisions revisions(DiscoveryTarget target) {
        return revisions.get(target);
    }

    public synchronized boolean attachMetadataReport(MetadataReport report) {
        if (!useMetadataCenter || closed) return false;
        if (report == null) return false; // Optional backend failed to initialize. Keep direct metadata discovery.
        if (candidates == null)
            candidates = new MappingCandidates(report, () -> {
                synchronized (this) {
                    if (!closed) changed();
                }
            });
        return true;
    }

    public String getLastFailure() {
        return failure;
    }

    private static Contract contract(String name, String group, String version) {
        return Contract.newBuilder()
                .setInterfaceName(name)
                .setGroup(group == null ? "" : group)
                .setVersion(version == null ? "" : version)
                .setProtocol("tri")
                .build();
    }

    /** Called before the provider waits for inbound LDS. A Service must be selectable even when unready. */
    public void declare(URL provider, int workloadPort) {
        synchronized (this) {
            if (closed || port != workloadPort)
                throw new IllegalStateException("Invalid managed workload port or lifecycle");
            if (registered) return;
            Contract service = contract(provider.getServiceInterface(), provider.getGroup(), provider.getVersion());
            if (providers.add(service)) generation++;
            if (declared) return;
        }
        synchronized (exchange) {
            synchronized (this) {
                if (declared) return;
                if (closed) throw new IllegalStateException("Workload has stopped");
            }
            // The app, Pod status and the projected workload identity become visible independently.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            for (int delay = 100; ; delay = Math.min(2000, delay * 2)) {
                try {
                    sync();
                    break;
                } catch (RuntimeException e) {
                    Status.Code code = Status.fromThrowable(e).getCode();
                    if ((code != Status.Code.UNAVAILABLE && code != Status.Code.DEADLINE_EXCEEDED)
                            || System.nanoTime() - deadline >= 0) throw e;
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted during workload declaration", interrupted);
                    }
                    synchronized (this) {
                        if (closed) throw new IllegalStateException("Workload has stopped");
                    }
                }
            }
            synchronized (this) {
                declared = true;
            }
        }
    }

    public synchronized void publish(MetadataInfo metadata) {
        if (closed) return;
        Set<Contract> services = new LinkedHashSet<>();
        for (MetadataInfo.ServiceInfo service : metadata.getServices().values()) {
            if (service.getPort() == port && "tri".equals(service.getProtocol())) {
                services.add(contract(service.getName(), service.getGroup(), service.getVersion()));
            }
        }
        providers.clear();
        providers.addAll(services);
        registered = !providers.isEmpty();
        // Use the application snapshot calculated during registration, before port filtering.
        metadataRevision = metadata.getRevision();
        changed();
    }

    public synchronized void withdraw() {
        if (closed) return;
        registered = false;
        metadataRevision = null;
        providers.clear();
        changed();
    }

    synchronized void started() {
        if (closed) return;
        started = true;
        changed();
    }

    public synchronized void watch(URL reference, Consumer<Binding> listener) {
        if (closed) throw new IllegalStateException("Workload has stopped");
        if (!"tri".equals(reference.getParameter("protocol", "tri"))) {
            throw new IllegalArgumentException("Managed discovery requires Triple");
        }
        references.put(
                listener, contract(reference.getServiceInterface(), reference.getGroup(), reference.getVersion()));
        if (candidates != null) candidates.watch(listener, reference);
        changed();
    }

    public synchronized void unwatch(Consumer<Binding> listener) {
        if (candidates != null) candidates.unwatch(listener);
        if (references.remove(listener) != null && !closed) changed();
    }

    private void changed() {
        generation++;
        if (queued.compareAndSet(false, true)) {
            executor.execute(() -> {
                queued.set(false);
                refresh();
            });
        }
    }

    private synchronized SyncRequest snapshot() {
        SyncRequest.Builder request = SyncRequest.newBuilder()
                .setApplication(application)
                .setSdkVersion(Version.getVersion())
                .setCapabilities("triple-v1")
                .setIncarnation(incarnation)
                .setServed(served.report())
                .setPort(port)
                .setStarted(started && !closed)
                .setReady(started && registered && !closed)
                .setStopping(closed)
                .addAllProviders(providers)
                .addAllReferences(new LinkedHashSet<>(references.values()));
        if (revisionSupport && candidates != null && !closed) {
            request.putAllMappingCandidates(candidates.snapshot());
            if (request.build().getSerializedSize() >= 128 * 1024) request.clearMappingCandidates();
        }
        if (revisionSupport && started && registered && !closed && MetadataRevisions.valid(metadataRevision)) {
            request.setMetadataRevision(metadataRevision);
        }
        return request.build();
    }

    private void refresh() {
        synchronized (exchange) {
            synchronized (this) {
                if (closed) return;
            }
            try {
                sync();
            } catch (RuntimeException error) {
                synchronized (this) {
                    // Re-negotiate after a rollback to a strict, older agent or controller.
                    revisionSupport = false;
                }
                failure = error.getClass().getSimpleName();
                Status.Code code = Status.fromThrowable(error).getCode();
                if (code == Status.Code.PERMISSION_DENIED
                        || code == Status.Code.UNAUTHENTICATED
                        || (expires != 0 && System.nanoTime() - expires >= 0)) {
                    revisions = Collections.emptyMap();
                    deliver(currentReferences(), Collections.emptyMap());
                }
            }
        }
    }

    private synchronized Map<Consumer<Binding>, Contract> currentReferences() {
        return new IdentityHashMap<>(references);
    }

    private void sync() {
        long revision;
        SyncRequest request;
        synchronized (this) {
            revision = generation;
            request = snapshot();
        }
        Supplier<Iterable<Report>> source = diagnostics;
        if (source != null && request.getStarted()) {
            try {
                SyncRequest.Builder enriched = request.toBuilder();
                for (Report report : source.get()) {
                    if (!revisionSupport && report.hasMetadataReads()) {
                        report = report.toBuilder().clearMetadataReads().build();
                    }
                    enriched.addReports(report);
                }
                SyncRequest withReports = enriched.build();
                if (withReports.getSerializedSize() < 192 * 1024) request = withReports;
            } catch (RuntimeException ignored) {
                // A diagnostic failure must not prevent discovery or renew stale evidence.
            }
        }
        SyncResponse response = agent.sync(request);
        if (!response.getComplete()) throw new IllegalArgumentException("Incomplete workload snapshot");
        boolean supported = WorkloadExchange.REVISION_PROTOCOL.equals(response.getMetadataProtocol());
        Map<DiscoveryTarget, MetadataRevisions> next = new HashMap<>();
        Map<Contract, Binding> resolved = new HashMap<>();
        for (Binding binding : response.getBindingsList()) {
            Contract service = binding.getContract();
            // Only the four identity fields participate in matching, even after a schema upgrade.
            Contract key = contract(service.getInterfaceName(), service.getGroup(), service.getVersion());
            DiscoveryTarget target = DiscoveryTarget.parse(binding.getTarget());
            boolean imported = target.getHostname().endsWith(".dubbo.mesh");
            if (imported != binding.hasGatewayAddress()
                    || imported != binding.hasGatewayIdentity()
                    || (imported
                            && (binding.getGatewayAddress().isEmpty()
                                    || binding.getGatewayIdentity().isEmpty()))
                    || !"tri".equals(target.getProtocol())
                    || !"tri".equals(service.getProtocol())
                    || service.getInterfaceName().isEmpty()
                    || binding.getApplication().isEmpty()
                    || resolved.put(key, binding) != null) {
                throw new IllegalArgumentException("Invalid or ambiguous workload binding");
            }
            if (supported && !imported && response.containsMetadataRevisions(target.toString())) {
                MetadataRevisions hint = MetadataRevisions.parse(
                        response.getMetadataRevisionsOrThrow(target.toString()), binding.getApplication());
                if (hint != null) next.put(target, hint);
            }
        }
        Map<Consumer<Binding>, Contract> current;
        synchronized (this) {
            if (closed || generation != revision) return;
            boolean negotiated = !revisionSupport && supported;
            revisionSupport = supported;
            revisions = next;
            if (negotiated && (candidates != null || (started && registered))) changed();
            current = currentReferences();
        }
        expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        failure = null;
        deliver(current, resolved);
    }

    private void deliver(Map<Consumer<Binding>, Contract> current, Map<Contract, Binding> resolved) {
        current.forEach((listener, key) -> {
            try {
                listener.accept(resolved.get(key));
            } catch (RuntimeException error) {
                failure = error.getClass().getSimpleName();
            }
        });
    }

    @Override
    public void close() {
        drain(0);
    }

    void drain(int timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, timeoutMillis));
        synchronized (this) {
            if (closed) return;
            closed = true;
            revisions = Collections.emptyMap();
            if (candidates != null) candidates.close();
            references.clear();
        }
        executor.shutdownNow();
        synchronized (exchange) {
            try {
                agent.sync(snapshot());
            } catch (RuntimeException ignored) {
                // The controller also expires the declaration if the agent has already stopped.
            } finally {
                agent.close();
            }
        }
        awaitCalls(deadline);
    }
}

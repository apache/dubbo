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

import org.apache.dubbo.common.utils.NamedThreadFactory;
import org.apache.dubbo.xds.client.XdsResourceGraph;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.registry.XdsEndpoint;
import org.apache.dubbo.xds.traffic.XdsOutlierDetector.Address;
import org.apache.dubbo.xds.traffic.XdsOutlierDetector.AttemptPermit;
import org.apache.dubbo.xds.traffic.XdsOutlierDetector.Key;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LocalityLbEndpoints;

/** Reference-owned A50 execution, independent of call permits and transport connection state. */
public final class XdsOutlierRuntime implements AutoCloseable {
    static final String ATTRIBUTE = "dubbo.xds.outlier-selection";
    static final int MAX_REFERENCES = 256;
    static final int MAX_TARGETS = 16;
    public static final int MAX_KEYS = 128;
    public static final int MAX_ADDRESSES = 4096;
    // One process task, not one task per reference/key. Interval zero still observes algorithm ticks,
    // but never spins. Only graph snapshot getters and detector bookkeeping run on this thread.
    static final long MAINTENANCE_MILLIS = 10;
    private static final Object SCHEDULER_LOCK = new Object();
    private static final Set<XdsOutlierRuntime> LEASES = new LinkedHashSet<>();
    private static ScheduledThreadPoolExecutor scheduler;

    private final Map<String, Target> targets = new LinkedHashMap<>();
    private final Map<Key, XdsOutlierDetector> detectors = new LinkedHashMap<>();
    private boolean leased;
    private boolean closed;
    private boolean limited;

    /** Only internal snapshot getters may be supplied; never a business callback or RPC. */
    synchronized void retain(Snapshot snapshot, Supplier<Snapshot> current) {
        if (closed) throw new IllegalStateException("Native xDS outlier runtime closed");
        String target = snapshot.getTarget().toString();
        Target previous = targets.get(target);
        if (current == null
                && previous != null
                && (snapshot == previous.snapshot || snapshot.isSameGraph(previous.snapshot)))
            current = previous.current;
        Snapshot latest = current == null ? snapshot : current.get();
        if (latest == null || latest.isClosed()) {
            retire(target);
            return;
        }
        if (!target.equals(latest.getTarget().toString())) throw new IllegalArgumentException("xDS target changed");
        // A plain pick must not consume, or fail because of, an OD maintenance budget.
        if (previous == null && !hasEnabledPolicy(latest)) {
            limited = false;
            return;
        }
        if (previous == null && targets.size() == MAX_TARGETS) throw exhausted();
        if (previous == null || previous.snapshot != latest) install(latest);
        targets.put(target, new Target(latest, current));
        limited = false;
    }

    private static boolean hasEnabledPolicy(Snapshot snapshot) {
        for (Cluster cluster : snapshot.getClusters().values()) {
            if (XdsOutlierPolicy.parse(cluster).isEnabled()) return true;
        }
        return false;
    }

    private void install(Snapshot snapshot) {
        String target = snapshot.getTarget().toString();
        // Retire old permits before inspecting any plain topology, however large it is.
        if (!hasEnabledPolicy(snapshot)) {
            closeDetectors(target);
            return;
        }
        Map<Key, Set<Address>> desired = new LinkedHashMap<>();
        Map<String, XdsOutlierPolicy> policies = new LinkedHashMap<>();
        int addresses = 0;
        for (Cluster cluster : snapshot.getClusters().values()) {
            XdsOutlierPolicy policy = XdsOutlierPolicy.parse(cluster);
            if (!policy.isEnabled()) continue;
            ClusterLoadAssignment assignment = snapshot.getEndpoints().get(XdsResourceGraph.edsName(cluster));
            if (assignment == null) continue;
            for (LocalityLbEndpoints locality : assignment.getEndpointsList()) {
                Key key = new Key(target, cluster.getName(), Integer.toUnsignedLong(locality.getPriority()));
                if (!desired.containsKey(key) && desired.size() == MAX_KEYS) throw exhausted();
                policies.put(cluster.getName(), policy);
                Set<Address> sockets = desired.computeIfAbsent(key, ignored -> new LinkedHashSet<>());
                for (LbEndpoint endpoint : locality.getLbEndpointsList()) {
                    // Full accepted topology, not READY/health/weight/security-filtered candidates.
                    // A50 only supports a single socket per endpoint, not multi-address transports.
                    if (!endpoint.hasEndpoint()
                            || !endpoint.getEndpoint().getAddress().hasSocketAddress()
                            || endpoint.getEndpoint().getAdditionalAddressesCount() != 0) continue;
                    io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.SocketAddress socket =
                            endpoint.getEndpoint().getAddress().getSocketAddress();
                    if (sockets.add(new Address(socket.getAddress(), socket.getPortValue()))) addresses++;
                    if (desired.size() > MAX_KEYS || addresses > MAX_ADDRESSES) throw exhausted();
                }
            }
        }
        int otherKeys = 0;
        int otherAddresses = 0;
        for (Map.Entry<Key, XdsOutlierDetector> entry : detectors.entrySet()) {
            if (!target.equals(entry.getKey().getTarget())) {
                otherKeys++;
                otherAddresses += entry.getValue().snapshot().size();
            }
        }
        if (otherKeys + desired.size() > MAX_KEYS || otherAddresses + addresses > MAX_ADDRESSES) throw exhausted();
        // Once configured, keep polling through disable/remove so idle re-enable is observed.
        lease();
        for (Key key : new ArrayList<>(detectors.keySet())) {
            if (target.equals(key.getTarget()) && !desired.containsKey(key))
                detectors.remove(key).close();
        }
        desired.forEach((key, sockets) -> detectors
                .computeIfAbsent(key, XdsOutlierDetector::new)
                .update(
                        policies.get(key.getCluster()),
                        sockets,
                        snapshot.getOutlierEpochs().get(key)));
    }

    synchronized boolean isEjected(XdsEndpoint endpoint) {
        XdsOutlierDetector detector = detectors.get(key(endpoint));
        return detector != null && detector.isEjected(address(endpoint));
    }

    synchronized Selection selection(XdsEndpoint endpoint) {
        return new Selection(this, key(endpoint), address(endpoint), detectors.get(key(endpoint)));
    }

    private static Key key(XdsEndpoint endpoint) {
        return new Key(
                endpoint.getTarget().toString(),
                endpoint.getCluster().getName(),
                Integer.toUnsignedLong(endpoint.getLocality().getPriority()));
    }

    private static Address address(XdsEndpoint endpoint) {
        return new Address(endpoint.getHost(), endpoint.getPort());
    }

    /** Internal invocation attribute: no attachments, wire headers, invoker or credential identities. */
    static final class Selection {
        private final XdsOutlierRuntime runtime;
        private final Key key;
        private final Address address;
        private final XdsOutlierDetector detector;

        private Selection(XdsOutlierRuntime runtime, Key key, Address address, XdsOutlierDetector detector) {
            this.runtime = runtime;
            this.key = key;
            this.address = address;
            this.detector = detector;
        }

        AttemptPermit newAttempt(XdsEndpoint endpoint) {
            synchronized (runtime) {
                if (runtime.closed
                        || detector == null
                        || runtime.detectors.get(key) != detector
                        || !key.equals(key(endpoint))
                        || !address.equals(address(endpoint))
                        || endpoint.getEndpoint().getEndpoint().getAdditionalAddressesCount() != 0) return null;
                return detector.newAttempt(address);
            }
        }
    }

    private synchronized void maintain() {
        if (closed) return;
        for (String name : new ArrayList<>(targets.keySet())) {
            Target target = targets.get(name);
            if (target.current == null) continue;
            try {
                Snapshot next = target.current.get();
                if (next == null || next.isClosed()) {
                    retire(name);
                } else if (next != target.snapshot) {
                    if (!name.equals(next.getTarget().toString()))
                        throw new IllegalArgumentException("xDS target changed");
                    install(next);
                    target.snapshot = next;
                    limited = false;
                }
            } catch (RuntimeException error) {
                // Never keep stale accounting after an unrepresentable update, and never let
                // one reference cancel the process periodic task. Diagnostics retain no error text.
                retire(name);
                limited = true;
            }
        }
        for (XdsOutlierDetector detector : detectors.values()) detector.tick();
    }

    private void closeDetectors(String target) {
        for (Key key : new ArrayList<>(detectors.keySet())) {
            if (target.equals(key.getTarget())) detectors.remove(key).close();
        }
    }

    private void retire(String target) {
        targets.remove(target);
        closeDetectors(target);
        if (targets.isEmpty()) release();
    }

    /** Read-only and immutable; status contains only bounded current keys/socket counters, no payload. */
    public synchronized List<XdsOutlierDetector.Snapshot> snapshot() {
        List<XdsOutlierDetector.Snapshot> result = new ArrayList<>();
        for (XdsOutlierDetector detector : detectors.values()) result.addAll(detector.snapshot());
        return Collections.unmodifiableList(result);
    }

    public synchronized boolean isLimited() {
        return limited;
    }

    private static IllegalStateException exhausted() {
        return new IllegalStateException("Native xDS outlier maintenance budget exhausted");
    }

    private void lease() {
        if (leased) return;
        synchronized (SCHEDULER_LOCK) {
            if (LEASES.size() == MAX_REFERENCES) throw exhausted();
            LEASES.add(this);
            leased = true;
            if (scheduler == null) startScheduler();
            // If the last timer is still terminating, its terminated hook starts the successor.
            // Never overlap process timers, join a timer under a reference lock, or create ref threads.
        }
    }

    private static void startScheduler() {
        scheduler = new ScheduledThreadPoolExecutor(1, new NamedThreadFactory("dubbo-xds-outlier", true)) {
            @Override
            protected void terminated() {
                synchronized (SCHEDULER_LOCK) {
                    scheduler = null;
                    if (!LEASES.isEmpty()) startScheduler();
                }
            }
        };
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        scheduler.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        scheduler.scheduleWithFixedDelay(
                XdsOutlierRuntime::sweep, MAINTENANCE_MILLIS, MAINTENANCE_MILLIS, TimeUnit.MILLISECONDS);
    }

    private static void sweep() {
        List<XdsOutlierRuntime> owners;
        synchronized (SCHEDULER_LOCK) {
            owners = new ArrayList<>(LEASES);
        }
        // Do not hold the process lock while taking reference/detector locks.
        for (XdsOutlierRuntime owner : owners) owner.maintain();
    }

    private void release() {
        if (!leased) return;
        ScheduledThreadPoolExecutor stopping;
        synchronized (SCHEDULER_LOCK) {
            LEASES.remove(this);
            leased = false;
            stopping = LEASES.isEmpty() ? scheduler : null;
        }
        // shutdown takes the executor's main lock; terminated takes SCHEDULER_LOCK.
        // Never invert those locks. A racing new lease is restarted by terminated.
        if (stopping != null) stopping.shutdown();
    }

    static int schedulerOwners() {
        synchronized (SCHEDULER_LOCK) {
            return LEASES.size();
        }
    }

    static int schedulerQueueSize() {
        synchronized (SCHEDULER_LOCK) {
            return scheduler == null ? 0 : scheduler.getQueue().size();
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        detectors.values().forEach(XdsOutlierDetector::close);
        detectors.clear();
        targets.clear();
        release();
    }

    private static final class Target {
        private Snapshot snapshot;
        private final Supplier<Snapshot> current;

        private Target(Snapshot snapshot, Supplier<Snapshot> current) {
            this.snapshot = snapshot;
            this.current = current;
        }
    }
}

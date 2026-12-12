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

import org.apache.dubbo.xds.bootstrap.Bootstrapper.ServerInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.Locality;

/** Cumulative runtime diagnostics and leased application views, independent of admission counters. */
public final class XdsLoadStats implements AutoCloseable {
    private static final int RETIRED_HISTORY = 128;
    // All state, including scope counters and leases, is guarded by the root monitor.
    private final XdsLoadStats root;
    private final Map<Key, Counter> counters = new LinkedHashMap<>();
    private final Map<String, Key> current;
    private final Map<Object, XdsLoadStats> scopes;
    private final XdsLoadReports reports;
    private Object owner;
    private int references;
    private boolean closed;

    public XdsLoadStats() {
        root = this;
        current = new LinkedHashMap<>();
        scopes = new IdentityHashMap<>();
        reports = new XdsLoadReports();
    }

    private XdsLoadStats(XdsLoadStats root, Object owner) {
        this.root = root;
        this.owner = owner;
        current = null;
        scopes = null;
        reports = root.reports;
    }

    /**
     * Lease one application view from the runtime root. Registries with the same owner object share
     * a view; equal but distinct owners do not. The last lease releases the owner and its history.
     */
    public ScopeLease acquireScope(Object owner) {
        requireRoot();
        Objects.requireNonNull(owner, "owner");
        synchronized (root) {
            if (closed) throw new IllegalStateException("Load stats runtime is closed");
            XdsLoadStats view = scopes.computeIfAbsent(owner, unused -> new XdsLoadStats(this, owner));
            view.references++;
            return new ScopeLease(view);
        }
    }

    /** Runtime-global LRS accounting; views never create or close a reporting session. */
    public XdsLoadReports getReports() {
        return reports;
    }

    public void accepted(Cluster cluster, ServerInfo origin) {
        requireRoot();
        synchronized (root) {
            if (closed) return;
            XdsLoadReports.validate(cluster);
            accepted(cluster);
            reports.accepted(cluster, origin);
        }
    }

    /** Called only on the root for accepted subscribed CDS resources; NACK changes no identity. */
    public void accepted(Cluster cluster) {
        requireRoot();
        synchronized (root) {
            if (closed) return;
            Key key = new Key(cluster);
            Key old = current.put(cluster.getName(), key);
            if (old != null && !old.equals(key)) counters.get(old).subscribed = false;
            counter(key).subscribed = true;
            for (XdsLoadStats view : scopes.values()) view.subscriptionChanged(cluster.getName(), key);
            prune();
        }
    }

    public void retired(String cluster) {
        requireRoot();
        synchronized (root) {
            if (closed) return;
            reports.retired(cluster);
            Key key = current.remove(cluster);
            Counter value = key == null ? null : counters.get(key);
            if (value != null) value.subscribed = false;
            for (XdsLoadStats view : scopes.values()) view.subscriptionChanged(cluster, null);
            prune();
        }
    }

    private void subscriptionChanged(String cluster, Key subscribed) {
        // CDS metadata updates existing application counters, never expose unused clusters.
        counters.forEach((key, value) -> {
            if (key.cluster.equals(cluster)) value.subscribed = key.equals(subscribed);
        });
        prune();
    }

    public Attempt started(Cluster cluster) {
        return started(cluster, Locality.getDefaultInstance());
    }

    public Attempt started(Cluster cluster, Locality locality) {
        synchronized (root) {
            if (closed || root.closed) return new Attempt(null, null, null);
            Attempt aggregate = root == this ? null : root.started(cluster, locality);
            Counter value = counter(new Key(cluster));
            value.issued++;
            value.inProgress++;
            return new Attempt(value, root == this ? reports.started(cluster, locality) : null, aggregate);
        }
    }

    public void circuitDropped(Cluster cluster) {
        synchronized (root) {
            if (closed || root.closed) return;
            counter(new Key(cluster)).circuitDrops++;
            if (root == this) reports.dropped(cluster, "");
            else root.circuitDropped(cluster);
            prune();
        }
    }

    public void edsDropped(Cluster cluster) {
        edsDropped(cluster, "");
    }

    public void edsDropped(Cluster cluster, String category) {
        synchronized (root) {
            if (closed || root.closed) return;
            counter(new Key(cluster)).edsDrops++;
            if (root == this) reports.dropped(cluster, category);
            else root.edsDropped(cluster, category);
            prune();
        }
    }

    /** Immutable snapshots contain counts and resource names only, never RPC payloads or credentials. */
    public List<Snapshot> snapshot() {
        synchronized (root) {
            List<Snapshot> result = new ArrayList<>();
            counters.forEach((key, value) -> result.add(new Snapshot(key, value)));
            return Collections.unmodifiableList(result);
        }
    }

    private Counter counter(Key key) {
        return counters.computeIfAbsent(key, unused -> {
            Counter value = new Counter();
            value.subscribed = key.equals(root.current.get(key.cluster));
            return value;
        });
    }

    private void requireRoot() {
        if (root != this) throw new IllegalStateException("CDS and scope lifecycle belong to the runtime root");
    }

    public static final class ScopeLease implements AutoCloseable {
        private final XdsLoadStats stats;
        private final AtomicBoolean closed = new AtomicBoolean();

        private ScopeLease(XdsLoadStats stats) {
            this.stats = stats;
        }

        public XdsLoadStats getStats() {
            return stats;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            synchronized (stats.root) {
                if (stats.closed) return;
                if (--stats.references == 0) {
                    stats.root.scopes.remove(stats.owner);
                    stats.releaseScope();
                }
            }
        }
    }

    private void releaseScope() {
        closed = true;
        owner = null;
        references = 0;
        counters.clear();
    }

    private void prune() {
        int idle = 0;
        for (Counter value : counters.values()) if (!value.subscribed && value.inProgress == 0) idle++;
        Iterator<Counter> iterator = counters.values().iterator();
        while (idle > RETIRED_HISTORY && iterator.hasNext()) {
            Counter value = iterator.next();
            if (!value.subscribed && value.inProgress == 0) {
                iterator.remove();
                idle--;
            }
        }
    }

    /** Close the runtime root; application views must instead release their individual leases. */
    @Override
    public void close() {
        requireRoot();
        synchronized (root) {
            if (closed) return;
            closed = true;
            for (XdsLoadStats view : scopes.values()) view.releaseScope();
            scopes.clear();
            reports.close();
            counters.clear();
            current.clear();
        }
    }

    /** An actual transport attempt, including each retry, terminates exactly once. */
    public final class Attempt {
        private final Counter counter;
        private final XdsLoadReports.Attempt reporting;
        private final Attempt aggregate;
        private final AtomicBoolean finished = new AtomicBoolean();

        private Attempt(Counter counter, XdsLoadReports.Attempt reporting, Attempt aggregate) {
            this.counter = counter;
            this.reporting = reporting;
            this.aggregate = aggregate;
        }

        public void finished(Throwable error) {
            if (counter != null && finished.compareAndSet(false, true)) {
                synchronized (root) {
                    // Captured attempts survive scope release, without looking up a replacement view.
                    if (aggregate != null) aggregate.finished(error);
                    if (reporting != null) reporting.finished(error);
                    counter.inProgress--;
                    if (error == null) counter.successful++;
                    else counter.errors++;
                    prune();
                }
            }
        }
    }

    private static final class Counter {
        boolean subscribed;
        long issued;
        long inProgress;
        long successful;
        long errors;
        long circuitDrops;
        long edsDrops;
    }

    private static final class Key {
        final String cluster;
        final String service;

        Key(Cluster cluster) {
            this.cluster = cluster.getName();
            service = cluster.getEdsClusterConfig().getServiceName();
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Key)) return false;
            Key value = (Key) other;
            return cluster.equals(value.cluster) && service.equals(value.service);
        }

        @Override
        public int hashCode() {
            return Objects.hash(cluster, service);
        }
    }

    public static final class Snapshot {
        private final String cluster;
        private final String service;
        private final boolean subscribed;
        private final long issued;
        private final long inProgress;
        private final long successful;
        private final long errors;
        private final long circuitDrops;
        private final long edsDrops;

        private Snapshot(Key key, Counter value) {
            cluster = key.cluster;
            service = key.service;
            subscribed = value.subscribed;
            issued = value.issued;
            inProgress = value.inProgress;
            successful = value.successful;
            errors = value.errors;
            circuitDrops = value.circuitDrops;
            edsDrops = value.edsDrops;
        }

        public String getCluster() {
            return cluster;
        }

        public String getService() {
            return service;
        }

        public boolean isSubscribed() {
            return subscribed;
        }

        public long getIssued() {
            return issued;
        }

        public long getInProgress() {
            return inProgress;
        }

        public long getSuccessful() {
            return successful;
        }

        public long getErrors() {
            return errors;
        }

        public long getCircuitDrops() {
            return circuitDrops;
        }

        public long getEdsDrops() {
            return edsDrops;
        }
    }
}

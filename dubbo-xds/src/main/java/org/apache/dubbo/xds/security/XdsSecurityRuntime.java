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
package org.apache.dubbo.xds.security;

import org.apache.dubbo.xds.bootstrap.Bootstrapper;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.BootstrapInfo;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.CertificateProviderInfo;
import org.apache.dubbo.xds.client.XdsClient;
import org.apache.dubbo.xds.client.XdsResourceType;
import org.apache.dubbo.xds.traffic.XdsFaultFilters;
import org.apache.dubbo.xds.traffic.XdsLoadStats;
import org.apache.dubbo.xds.traffic.XdsRouteTable;
import org.apache.dubbo.xds.traffic.XdsTimeouts;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager;

/** Agent-owned certificate providers and policy validators are shared with the ADS runtime. */
public final class XdsSecurityRuntime implements AutoCloseable {
    private final XdsLoadStats loadStats;
    private final BootstrapInfo bootstrap;
    private final Map<String, CertificateSlot> providers = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final AtomicLong epoch = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    // Protects only registration, retirement and epoch publication, never IO or listener callbacks.
    private final Object lifecycle = new Object();
    private final ScheduledExecutorService monitor;
    private volatile Thread monitorThread;

    public XdsSecurityRuntime(BootstrapInfo bootstrap, XdsClient client) {
        this(bootstrap, client, Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "dubbo-xds-certificates");
            thread.setDaemon(true);
            return thread;
        }));
    }

    XdsSecurityRuntime(BootstrapInfo bootstrap, XdsClient client, ScheduledExecutorService monitor) {
        this.bootstrap = bootstrap;
        this.monitor = monitor;
        loadStats = client.getLoadStats();
        client.addValidator(XdsResourceType.CDS, cluster -> {
            TlsPolicy.client(cluster, bootstrap);
        });
        client.addValidator(XdsResourceType.RDS, XdsRouteTable::new);
        client.addValidator(XdsResourceType.LDS, listener -> {
            if (!listener.hasApiListener()) {
                InboundPolicy.parse(listener, bootstrap);
            } else {
                try {
                    HttpConnectionManager hcm =
                            listener.getApiListener().getApiListener().unpack(HttpConnectionManager.class);
                    XdsTimeouts.listener(hcm);
                    new XdsFaultFilters(hcm);
                    if (hcm.hasRouteConfig()) {
                        new XdsRouteTable(hcm.getRouteConfig());
                    }
                } catch (IOException error) {
                    throw new IllegalArgumentException("Invalid outbound route listener", error);
                }
            }
        });
        // File access is lazy: subscribing to xDS alone does not read private keys.
        monitor.scheduleWithFixedDelay(this::poll, 100, 100, TimeUnit.MILLISECONDS);
    }

    public XdsLoadStats getLoadStats() {
        return loadStats;
    }

    public BootstrapInfo getBootstrap() {
        return bootstrap;
    }

    public long getEpoch() {
        return epoch.get();
    }

    /** Configured provider states without initializing providers or reading agent-owned files. */
    public Map<String, CertificateFiles.Status> inspectCertificateProviders() {
        if (closed.get()) return Collections.emptyMap();
        Map<String, CertificateFiles.Status> statuses = new LinkedHashMap<>();
        bootstrap.getCertificateProviders().forEach((name, ignored) -> {
            CertificateSlot slot = providers.get(name);
            statuses.put(name, slot == null ? CertificateFiles.Status.notLoaded() : slot.files.inspect());
        });
        return Collections.unmodifiableMap(statuses);
    }

    /** Uses only loaded, accepted snapshots from this runtime; never initializes a provider. */
    boolean credentialsReady(TlsPolicy policy) {
        if (closed.get()) {
            return false;
        }
        if (!policy.isTls()) {
            return true;
        }
        try {
            // READY on each file provider alone does not prove that this policy's combination
            // of identity and roots can be used. Use the same in-memory construction as TLS,
            // without provider initialization, file IO or waiting for the monitor.
            acceptedCertificate(policy);
            return !closed.get();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    public AutoCloseable watchCertificates(Runnable listener) {
        synchronized (lifecycle) {
            requireOpen();
            listeners.add(listener);
        }
        return () -> listeners.remove(listener);
    }

    /** Outbound compatibility: the first use waits for one load attempt, outside all runtime locks. */
    public NativeCertificate certificate(TlsPolicy policy) {
        requireOpen();
        if (!policy.isTls()) return NativeCertificate.plaintext();
        CertificateSlot identity = provider(policy.getIdentityProvider());
        CertificateSlot roots = provider(policy.getRootProvider());
        // A rotation listener runs on the monitor itself and must never wait for its own next poll.
        if (Thread.currentThread() != monitorThread) {
            try {
                identity.initialRead.await();
                roots.initialRead.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for certificate files", interrupted);
            }
        }
        return acceptedCertificate(policy);
    }

    /** Inbound deadline path: register lazily, then fail fast until the shared monitor accepts files. */
    public NativeCertificate currentCertificate(TlsPolicy policy) {
        requireOpen();
        if (!policy.isTls()) return NativeCertificate.plaintext();
        provider(policy.getIdentityProvider());
        provider(policy.getRootProvider());
        return acceptedCertificate(policy);
    }

    private NativeCertificate acceptedCertificate(TlsPolicy policy) {
        requireOpen();
        CertificateSlot identity = providers.get(policy.getIdentityProvider());
        CertificateSlot roots = providers.get(policy.getRootProvider());
        if (identity == null || roots == null) {
            throw new IllegalStateException("Certificate providers are not loaded");
        }
        CertificateFiles.Material identityMaterial = identity.files.current();
        NativeCertificate certificate = new NativeCertificate(
                policy, identityMaterial, roots == identity ? identityMaterial : roots.files.current());
        requireOpen();
        return certificate;
    }

    private void requireOpen() {
        if (closed.get()) throw new IllegalStateException("Security runtime is closed");
    }

    private CertificateSlot provider(String name) {
        synchronized (lifecycle) {
            requireOpen();
            CertificateSlot slot = providers.get(name);
            if (slot != null) return slot;
            CertificateProviderInfo info = bootstrap.getCertificateProviders().get(name);
            if (info == null) throw new IllegalArgumentException("Unknown certificate provider");
            long interval = info.getConfig().containsFields("refresh_interval")
                    ? Bootstrapper.parseDuration(info.getConfig()
                                    .getFieldsOrThrow("refresh_interval")
                                    .getStringValue())
                            .toMillis()
                    : 600_000L;
            // Construct/register only; no file access under a map bucket or lifecycle lock.
            slot = new CertificateSlot(new CertificateFiles(info), Math.max(100L, interval));
            providers.put(name, slot);
            return slot;
        }
    }

    private void poll() {
        if (closed.get()) return;
        monitorThread = Thread.currentThread();
        boolean changed = false;
        List<CertificateSlot> attempted = new ArrayList<>();
        for (CertificateSlot slot : providers.values()) {
            if (closed.get()) return;
            if (System.nanoTime() >= slot.nextPoll) {
                changed |= slot.files.refresh();
                slot.nextPoll = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(slot.nextInterval());
                attempted.add(slot);
            }
        }
        List<Runnable> notifications;
        synchronized (lifecycle) {
            if (closed.get()) return;
            if (changed) epoch.incrementAndGet();
            // A watch registered by an unblocked first user must not receive the preceding
            // initial-load event as though it were a subsequent certificate rotation.
            notifications = changed ? new ArrayList<>(listeners) : Collections.emptyList();
            // Publish the epoch before unblocking first outbound users, including a failed first read.
            attempted.forEach(slot -> slot.initialRead.countDown());
        }
        if (changed) {
            for (Runnable listener : notifications) {
                if (closed.get()) return;
                try {
                    listener.run();
                } catch (RuntimeException ignored) {
                    /* One owner cannot stop rotation for other owners. */
                }
            }
        }
    }

    @Override
    public void close() {
        synchronized (lifecycle) {
            if (!closed.compareAndSet(false, true)) return;
            listeners.clear();
            providers.values().forEach(slot -> {
                slot.files.close();
                slot.initialRead.countDown();
            });
            providers.clear();
        }
        // No awaitTermination, refresh monitor or file IO: retirement is bounded even if a
        // file-system read ignores interruption. Its eventual result cannot publish material.
        monitor.shutdownNow();
    }

    private static final class CertificateSlot {
        final CertificateFiles files;
        final long intervalMillis;
        final CountDownLatch initialRead = new CountDownLatch(1);
        volatile long nextPoll;

        CertificateSlot(CertificateFiles files, long intervalMillis) {
            this.files = files;
            this.intervalMillis = intervalMillis;
            nextPoll = System.nanoTime();
        }

        long nextInterval() {
            // An agent may not have written its first files yet, or may be between two file updates.
            return files.getLastError() == null ? intervalMillis : Math.min(intervalMillis, 1000L);
        }
    }
}

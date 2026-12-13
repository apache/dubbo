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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.remoting.RemotingServer;
import org.apache.dubbo.rpc.ProtocolServer;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.BootstrapInfo;
import org.apache.dubbo.xds.client.XdsClient.ResourceWatcher;
import org.apache.dubbo.xds.client.XdsResourceType;
import org.apache.dubbo.xds.client.XdsRuntimePool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.grpc.xds.shaded.io.envoyproxy.envoy.config.listener.v3.Listener;

/** A reserved native port is fail-closed until LDS arrives, and stays closed after its last owner leaves. */
public final class XdsServerBindings {
    private static final Map<Integer, Binding> PORTS = new ConcurrentHashMap<>();
    // Ownership outlives a port's policy. Only transport-close confirmation may remove a generation.
    private static final Set<Binding> GENERATIONS = Collections.newSetFromMap(new IdentityHashMap<>());

    private XdsServerBindings() {}

    public static ServerLease acquire(BootstrapInfo bootstrap, String address, int port) {
        return acquire(bootstrap, address, port, ApplicationModel.defaultModel());
    }

    public static ServerLease acquire(BootstrapInfo bootstrap, String address, int port, ApplicationModel application) {
        Objects.requireNonNull(application, "application");
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Native xDS requires an explicit provider port");
        }
        String name = bootstrap.serverListenerName(address);
        synchronized (XdsServerBindings.class) {
            Binding binding = PORTS.get(port);
            if (binding != null) {
                return reserve(binding, bootstrap, name, application);
            }
        }
        // Pool acquisition can wait for another binding's slow shutdown. Do not transfer that wait to
        // the bindings monitor and thereby block every framework's readiness probe.
        Binding candidate = new Binding(bootstrap, name, port);
        boolean installed = false;
        try {
            synchronized (XdsServerBindings.class) {
                Binding binding = PORTS.get(port);
                if (binding == null) {
                    binding = candidate;
                    PORTS.put(port, binding);
                    GENERATIONS.add(binding);
                    installed = true;
                }
                return reserve(binding, bootstrap, name, application);
            }
        } finally {
            if (!installed) {
                synchronized (XdsServerBindings.class) {
                    candidate.retire();
                }
                candidate.cleanup();
            }
        }
    }

    private static ServerLease reserve(
            Binding binding, BootstrapInfo bootstrap, String name, ApplicationModel application) {
        if (binding.closed.get()) {
            // The transport decorator looks up by port, not transport generation. Replacing here would
            // attach a new policy to an old, possibly still live socket whose shutdown failed.
            throw new IllegalStateException("Retired xDS inbound transport still owns port " + binding.port);
        }
        if (!binding.listenerName.equals(name) || !binding.fingerprint.equals(bootstrap.getFingerprint())) {
            throw new IllegalStateException("Conflicting xDS inbound ownership for port " + binding.port);
        }
        binding.references++;
        Ownership owner = binding.owners.computeIfAbsent(application, ignored -> new Ownership());
        owner.references++;
        owner.guards++;
        ServerLease lease = new ServerLease(binding, application);
        owner.leases.add(lease);
        return lease;
    }

    static Binding binding(int port) {
        return PORTS.get(port);
    }

    public static boolean isManaged(int port) {
        return PORTS.containsKey(port);
    }

    // Identity matters: destroying an older protocol must not remove a replacement port reservation.
    static boolean discardRetired(ServerLease lease) {
        // isClosed is a local transport-state read, but even that delegate call stays outside the monitor.
        TransportEvidence evidence = lease.transport;
        if (lease.transportAttempted && evidence.state() != TransportState.CLOSED) {
            return false;
        }
        synchronized (XdsServerBindings.class) {
            if (!lease.closed.get() || lease.transport != evidence) {
                return false;
            }
            if (lease.discarded) {
                return true;
            }
            lease.discarded = true;
            Ownership owner = lease.binding.owners.get(lease.application);
            if (owner != null) {
                owner.leases.remove(lease);
                if (--owner.guards == 0 && owner.references == 0) {
                    lease.binding.owners.remove(lease.application);
                }
            }
            if (lease.binding.closed.get() && lease.binding.owners.isEmpty()) {
                GENERATIONS.remove(lease.binding);
                PORTS.remove(lease.binding.port, lease.binding);
            }
            return true;
        }
    }

    /** Application-owned inbound ports, including retired guards until their protocol is destroyed. */
    public static Map<Integer, ServingStatus> inspect(ApplicationModel application) {
        Objects.requireNonNull(application, "application");
        Map<TransportEvidence, TransportState> liveness = liveness(application, null);
        synchronized (XdsServerBindings.class) {
            Map<Integer, ServingStatus> statuses = new TreeMap<>();
            for (Binding binding : GENERATIONS) {
                Ownership owner = binding.owners.get(application);
                if (owner != null) {
                    ServingStatus status = binding.inspect(owner, liveness);
                    ServingStatus previous = statuses.get(binding.port);
                    if (previous == null || status.getState() == ServingStatus.State.RETIRED) {
                        statuses.put(binding.port, status);
                    }
                }
            }
            return Collections.unmodifiableMap(statuses);
        }
    }

    /** Framework-scoped aggregation. Ordinary, non-xDS providers do not affect this probe. */
    public static boolean isReady(FrameworkModel framework) {
        Objects.requireNonNull(framework, "framework");
        Map<TransportEvidence, TransportState> liveness = liveness(null, framework);
        synchronized (XdsServerBindings.class) {
            for (Binding binding : GENERATIONS) {
                for (Map.Entry<ApplicationModel, Ownership> entry : binding.owners.entrySet()) {
                    if (entry.getKey().getFrameworkModel() == framework
                            && !binding.inspect(entry.getValue(), liveness).isServing()) {
                        return false;
                    }
                }
            }
            return true;
        }
    }

    private static Map<TransportEvidence, TransportState> liveness(
            ApplicationModel application, FrameworkModel framework) {
        Map<TransportEvidence, TransportState> result = new IdentityHashMap<>();
        synchronized (XdsServerBindings.class) {
            for (Binding binding : GENERATIONS) {
                for (Map.Entry<ApplicationModel, Ownership> entry : binding.owners.entrySet()) {
                    if (entry.getKey() == application || entry.getKey().getFrameworkModel() == framework) {
                        for (ServerLease lease : entry.getValue().leases) {
                            if (lease.exported && !lease.closed.get()) {
                                result.put(lease.transport, TransportState.UNPROVEN);
                            }
                        }
                    }
                }
            }
        }
        result.replaceAll((evidence, ignored) -> evidence.state());
        return result;
    }

    /** Immutable, read-only serving snapshot; no socket probes or certificate file access. */
    public static final class ServingStatus {
        public enum State {
            RESERVED,
            LISTENER_UNAVAILABLE,
            CREDENTIALS_UNAVAILABLE,
            EXPORT_PENDING,
            TRANSPORT_UNPROVEN,
            TRANSPORT_CLOSED,
            SERVING,
            RETIRED
        }

        private final int port;
        private final String listenerName;
        private final State state;
        private final int references;
        private final int exportedReferences;
        private final boolean tls;
        private final long securityEpoch;
        private final String lastError;

        private ServingStatus(
                int port,
                String listenerName,
                State state,
                int references,
                int exportedReferences,
                boolean tls,
                long securityEpoch,
                String lastError) {
            this.port = port;
            this.listenerName = listenerName;
            this.state = state;
            this.references = references;
            this.exportedReferences = exportedReferences;
            this.tls = tls;
            this.securityEpoch = securityEpoch;
            this.lastError = lastError;
        }

        public int getPort() {
            return port;
        }

        public String getListenerName() {
            return listenerName;
        }

        public State getState() {
            return state;
        }

        public boolean isServing() {
            return state == State.SERVING;
        }

        public int getReferences() {
            return references;
        }

        public int getExportedReferences() {
            return exportedReferences;
        }

        public boolean isTls() {
            return tls;
        }

        /** Epoch of this binding's actual security runtime, or -1 when no live policy was observed. */
        public long getSecurityEpoch() {
            return securityEpoch;
        }

        /** Diagnostic only: a rejected update or ADS outage does not invalidate last-good policy. */
        public String getLastError() {
            return lastError;
        }
    }

    private enum TransportState {
        UNPROVEN,
        LIVE,
        CLOSED
    }

    private static final class TransportEvidence {
        final List<RemotingServer> servers;

        TransportEvidence(List<RemotingServer> servers) {
            this.servers = Collections.unmodifiableList(new ArrayList<>(servers));
        }

        TransportState state() {
            if (servers.isEmpty()) {
                return TransportState.UNPROVEN;
            }
            boolean live = false;
            boolean allClosed = true;
            try {
                for (RemotingServer server : servers) {
                    if (!server.isClosed()) {
                        allClosed = false;
                        // Some transports unbind without updating their closed flag. isBound is also
                        // a local, non-I/O state read: such a socket must not remain ready. It is not,
                        // however, sufficient close confirmation to discard a retired generation.
                        live |= server.isBound();
                    }
                }
                return allClosed ? TransportState.CLOSED : live ? TransportState.LIVE : TransportState.UNPROVEN;
            } catch (RuntimeException unavailable) {
                return TransportState.UNPROVEN;
            }
        }
    }

    private static final class Ownership {
        final Set<ServerLease> leases = Collections.newSetFromMap(new IdentityHashMap<>());
        int references;
        int exported;
        int guards;
    }

    static final class Binding {
        final String fingerprint;
        final String listenerName;
        final int port;
        final XdsRuntimePool.Lease runtime;
        final CompletableFuture<Void> initial = new CompletableFuture<>();
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicBoolean cleanupStarted = new AtomicBoolean();
        final Map<ApplicationModel, Ownership> owners = new IdentityHashMap<>();
        final AutoCloseable watch;
        volatile InboundPolicy policy;
        volatile String lastError;
        int references;

        Binding(BootstrapInfo bootstrap, String listenerName, int port) {
            fingerprint = bootstrap.getFingerprint();
            this.listenerName = listenerName;
            this.port = port;
            runtime = XdsRuntimePool.acquire(bootstrap);
            watch = runtime.getClient().watch(XdsResourceType.LDS, listenerName, new ResourceWatcher<Listener>() {
                @Override
                public void onChanged(Listener listener) {
                    synchronized (XdsServerBindings.class) {
                        if (closed.get()) {
                            return;
                        }
                        try {
                            InboundPolicy next = InboundPolicy.parse(listener, bootstrap);
                            if (next.getPort() != port) {
                                throw new IllegalArgumentException("Inbound LDS does not match the reserved port");
                            }
                            policy = next;
                            lastError = null;
                            initial.complete(null);
                        } catch (RuntimeException error) {
                            lastError = error.getClass().getSimpleName();
                            // Resource validation ordinarily catches this before ACK; never apply a partial policy.
                        }
                    }
                }

                @Override
                public void onAbsent() {
                    synchronized (XdsServerBindings.class) {
                        if (closed.get()) {
                            return;
                        }
                        policy = null;
                        lastError = "InboundListenerAbsent";
                        initial.completeExceptionally(new IllegalStateException("Inbound LDS listener is absent"));
                    }
                }

                @Override
                public void onError(Throwable error) {
                    synchronized (XdsServerBindings.class) {
                        if (!closed.get()) {
                            lastError = error.getClass().getSimpleName();
                        }
                    }
                }
            });
        }

        ServingStatus inspect(Ownership owner, Map<TransportEvidence, TransportState> liveness) {
            int references = owner.references;
            int exported = owner.exported;
            InboundPolicy current = policy;
            ServingStatus.State state;
            long securityEpoch = -1;
            if (closed.get() || references == 0) {
                state = ServingStatus.State.RETIRED;
            } else if (current == null) {
                state = initial.isDone() ? ServingStatus.State.LISTENER_UNAVAILABLE : ServingStatus.State.RESERVED;
            } else {
                XdsSecurityRuntime security = runtime.getSecurity();
                securityEpoch = security.getEpoch();
                boolean credentialsReady = security.credentialsReady(current.getTls());
                // A rotation concurrent with the snapshot must be re-observed, not reported as ready.
                if (!credentialsReady || securityEpoch != security.getEpoch()) {
                    state = ServingStatus.State.CREDENTIALS_UNAVAILABLE;
                } else {
                    state = ServingStatus.State.EXPORT_PENDING;
                    for (ServerLease lease : owner.leases) {
                        if (lease.exported && !lease.closed.get()) {
                            // Evidence installed after the liveness snapshot is deliberately unproven until
                            // the next probe. Retirement/policy changes above are rechecked under the monitor.
                            TransportState transport = liveness.getOrDefault(lease.transport, TransportState.UNPROVEN);
                            if (transport == TransportState.LIVE) {
                                state = ServingStatus.State.SERVING;
                                break;
                            }
                            if (transport == TransportState.UNPROVEN) {
                                state = ServingStatus.State.TRANSPORT_UNPROVEN;
                            } else if (state == ServingStatus.State.EXPORT_PENDING) {
                                state = ServingStatus.State.TRANSPORT_CLOSED;
                            }
                        }
                    }
                }
            }
            return new ServingStatus(
                    port,
                    listenerName,
                    state,
                    references,
                    exported,
                    current != null && current.getTls().isTls(),
                    securityEpoch,
                    lastError);
        }

        NativeCertificate credentials() {
            InboundPolicy current = policy;
            if (closed.get() || current == null) {
                throw new IllegalStateException("Native inbound LDS is not ready: " + lastError);
            }
            return current.credentials(runtime.getSecurity());
        }

        // Caller holds the bindings monitor: retirement and replacement exclusion are one state transition.
        void retire() {
            if (closed.compareAndSet(false, true)) {
                policy = null;
                initial.completeExceptionally(new IllegalStateException("Native inbound binding is closed"));
            }
        }

        // Never called under the bindings or protocol monitor. ADS/runtime shutdown may block.
        void cleanup() {
            if (closed.get() && cleanupStarted.compareAndSet(false, true)) {
                try {
                    watch.close();
                } catch (Exception ignored) {
                    /* The pool also closes all watches with its last lease. */
                }
                runtime.close();
            }
        }
    }

    public static final class ServerLease implements AutoCloseable {
        private final Binding binding;
        private final ApplicationModel application;
        private final AtomicBoolean closed = new AtomicBoolean();
        private boolean exported;
        private boolean discarded;
        private volatile boolean transportAttempted;
        private volatile TransportEvidence transport = new TransportEvidence(Collections.emptyList());

        private ServerLease(Binding binding, ApplicationModel application) {
            this.binding = binding;
            this.application = application;
        }

        void beginExport() {
            transportAttempted = true;
        }

        // Called outside both monitors after delegate.export, including failed/late exports. Capturing
        // actual object identity keeps a removed or replaced server visible until it really closes.
        void bindTransport(URL provider, List<ProtocolServer> servers) {
            List<RemotingServer> matching = new ArrayList<>();
            try {
                if (servers != null) {
                    for (ProtocolServer server : servers) {
                        RemotingServer remoting = server.getRemotingServer();
                        if (remoting == null) {
                            continue;
                        }
                        URL actual = remoting.getUrl();
                        if (actual == null) {
                            actual = server.getUrl();
                        }
                        if (actual != null
                                && actual.getParameter("bind.port", actual.getPort()) == binding.port
                                && provider.getParameter("bind.port", provider.getPort()) == binding.port
                                && actual.getScopeModel() != null
                                && (actual.getScopeModel() instanceof FrameworkModel
                                        ? actual.getScopeModel() == application.getFrameworkModel()
                                        : actual.getApplicationModel() == application)) {
                            matching.add(remoting);
                        }
                    }
                }
            } catch (RuntimeException unavailable) {
                matching.clear();
            }
            transport = new TransportEvidence(matching);
        }

        /** Successful export accounting alone is not proof of a live socket. Idempotent per lease. */
        public void markExported() {
            synchronized (XdsServerBindings.class) {
                if (closed.get() || binding.closed.get()) {
                    throw new IllegalStateException("Native inbound lease is closed");
                }
                if (!exported) {
                    transportAttempted = true;
                    exported = true;
                    binding.owners.get(application).exported++;
                }
            }
        }

        public int getPort() {
            return binding.port;
        }

        public void awaitInitial(long waitMillis) {
            if (waitMillis < 1 || waitMillis > 60000) {
                throw new IllegalArgumentException("Inbound LDS wait must be 1..60000 milliseconds");
            }
            if (closed.get()) {
                throw new IllegalStateException("Native inbound lease is closed");
            }
            try {
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
                if (binding.policy == null) {
                    binding.initial.get(waitMillis, TimeUnit.MILLISECONDS);
                }
                // Wait on the exporting thread, never a transport event loop; agent files may lag the first LDS.
                while (true) {
                    try {
                        binding.credentials();
                        return;
                    } catch (IllegalStateException notReady) {
                        long remaining = deadline - System.nanoTime();
                        if (binding.closed.get() || binding.policy == null || remaining <= 0) {
                            throw notReady;
                        }
                        TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)));
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for inbound LDS", interrupted);
            } catch (Exception error) {
                throw new IllegalStateException("Unable to activate inbound LDS for port " + binding.port, error);
            }
        }

        void retire() {
            synchronized (XdsServerBindings.class) {
                if (closed.compareAndSet(false, true)) {
                    Ownership owner = binding.owners.get(application);
                    owner.references--;
                    if (exported) {
                        owner.exported--;
                    }
                    if (--binding.references == 0) {
                        binding.retire();
                    }
                }
            }
        }

        // Without transport-generation isolation, an uncertain live socket must close the whole port's policy.
        void failClosed() {
            synchronized (XdsServerBindings.class) {
                binding.retire();
            }
        }

        void cleanup() {
            binding.cleanup();
        }

        @Override
        public void close() {
            retire();
            cleanup();
        }
    }
}

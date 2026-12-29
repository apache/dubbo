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
import org.apache.dubbo.common.extension.Wrapper;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.rpc.Exporter;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.ProtocolServer;
import org.apache.dubbo.xds.bootstrap.Bootstrapper;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.BootstrapInfo;
import org.apache.dubbo.xds.managed.ManagedWorkload;
import org.apache.dubbo.xds.registry.XdsEndpoint;
import org.apache.dubbo.xds.security.XdsServerBindings.ServerLease;
import org.apache.dubbo.xds.traffic.XdsAdmissionInvoker;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.apache.dubbo.common.constants.CommonConstants.ANYHOST_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.ANYHOST_VALUE;
import static org.apache.dubbo.rpc.cluster.Constants.EXPORT_KEY;

/** Initializes native inbound policy before any metadata/business socket can be exported. */
@Wrapper(
        matches = {"tri", "dubbo", "registry", "service-discovery-registry"},
        order = 1000)
public final class NativeSecurityProtocol implements Protocol {
    private final Protocol delegate;
    private final Set<OwnedExporter<?>> exporters = new HashSet<>();
    private final Set<ServerLease> leases = new HashSet<>();
    private final Set<ServerLease> pendingExports = new HashSet<>();
    private boolean destroyed;
    private boolean destroying;
    private boolean delegateDestroyed;

    public NativeSecurityProtocol(Protocol delegate) {
        this.delegate = delegate;
    }

    @Override
    public int getDefaultPort() {
        return delegate.getDefaultPort();
    }

    @Override
    public List<ProtocolServer> getServers() {
        return delegate.getServers();
    }

    @Override
    public <T> Exporter<T> export(Invoker<T> invoker) {
        synchronized (this) {
            checkActive();
        }
        URL origin = invoker.getUrl();
        URL provider = origin;
        List<URL> sources = new ArrayList<>();
        if ("registry".equals(origin.getProtocol()) || "service-discovery-registry".equals(origin.getProtocol())) {
            if (!"xds".equals(origin.getParameter("registry"))) {
                return delegate.export(invoker);
            }
            Object value = origin.getAttribute(EXPORT_KEY);
            if (!(value instanceof URL)) {
                throw new IllegalArgumentException("Missing native registry provider URL");
            }
            provider = (URL) value;
            sources.add(origin);
        } else if ("tri".equals(provider.getProtocol())) {
            if (provider.getParameter("xds.enabled", false)) {
                sources.add(provider);
            }
            for (RegistryConfig registry : provider.getOrDefaultApplicationModel()
                    .getApplicationConfigManager()
                    .getRegistries()) {
                if ("xds".equals(registry.getProtocol())
                        || (registry.getAddress() != null
                                && registry.getAddress().startsWith("xds://"))) {
                    URL registryUrl = registry.getAddress() == null
                            ? URL.valueOf("xds://localhost")
                            : URL.valueOf(registry.getAddress());
                    if (registry.getParameters() != null) {
                        registryUrl = registryUrl.addParameters(registry.getParameters());
                    }
                    sources.add(registryUrl);
                }
            }
        }
        if (!"tri".equals(provider.getProtocol()) || sources.isEmpty()) {
            return delegate.export(invoker);
        }
        BootstrapInfo bootstrap = null;
        long wait = 30000;
        try {
            for (URL source : sources) {
                long sourceWait = source.getParameter("xds.bootstrap.wait", 30000L);
                BootstrapInfo candidate = Bootstrapper.load(
                        System.getenv(),
                        source.getParameter("xds.bootstrap.file"),
                        source.getParameter("xds.bootstrap.config"),
                        sourceWait);
                if (bootstrap != null && !bootstrap.getFingerprint().equals(candidate.getFingerprint())) {
                    throw new IllegalStateException("Conflicting native bootstrap sources for one provider");
                }
                bootstrap = candidate;
                wait = Math.min(wait, sourceWait);
            }
        } catch (IOException error) {
            throw new IllegalStateException("Unable to initialize provider xDS bootstrap", error);
        }
        int port = provider.getParameter("bind.port", provider.getPort());
        String host = provider.getParameter("bind.ip", "0.0.0.0");
        // Normal ServiceConfig publishes a concrete bind.ip while ANYHOST makes transport listen on wildcard.
        if (provider.getParameter(ANYHOST_KEY, false) || NetUtils.isInvalidLocalHost(host)) {
            host = ANYHOST_VALUE;
        }
        String address = (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
        ManagedWorkload managed = ManagedWorkload.get(provider.getOrDefaultApplicationModel());
        if (managed != null) managed.declare(provider, port);
        ServerLease lease =
                XdsServerBindings.acquire(bootstrap, address, port, provider.getOrDefaultApplicationModel());
        OwnedExporter<T> exported = null;
        boolean delegated = false;
        try {
            synchronized (this) {
                leases.add(lease);
                pendingExports.add(lease);
                checkActive();
            }
            lease.awaitInitial(wait);
            synchronized (this) {
                checkActive();
                delegated = true;
                lease.beginExport();
            }
            exported = new OwnedExporter<>(delegate.export(invoker), lease);
            bindTransport(lease, provider);
            synchronized (this) {
                // Keep the cleanup handle even if destroy won while delegate.export was outside our monitor.
                exporters.add(exported);
                checkActive();
                lease.markExported();
                pendingExports.remove(lease);
            }
            return exported;
        } catch (RuntimeException | Error error) {
            if (delegated && exported == null) {
                // A throwing export may already have opened a socket; keep any real transport evidence.
                bindTransport(lease, provider);
            }
            if (exported != null) {
                try {
                    exported.unexport();
                } catch (RuntimeException | Error cleanup) {
                    error.addSuppressed(cleanup);
                }
            }
            lease.close();
            throw error;
        } finally {
            boolean discard;
            synchronized (this) {
                pendingExports.remove(lease);
                // No delegate call means no possible socket was created by this attempt. A concurrent
                // successful destroy can safely acknowledge just this canceled reservation.
                discard = destroyed && delegateDestroyed && !delegated;
                if (discard) {
                    leases.remove(lease);
                }
            }
            if (discard) {
                XdsServerBindings.discardRetired(lease);
            }
        }
    }

    private void bindTransport(ServerLease lease, URL provider) {
        try {
            lease.bindTransport(provider, delegate.getServers());
        } catch (RuntimeException unavailable) {
            // Successful export without supported transport introspection is explicitly unproven.
            lease.bindTransport(provider, null);
        }
    }

    private void checkActive() {
        if (destroyed) {
            throw new IllegalStateException("Native security protocol is destroyed");
        }
    }

    @Override
    public <T> Invoker<T> refer(Class<T> type, URL url) {
        Invoker<T> invoker = delegate.refer(type, NativeTlsAdapter.decorate(url));
        XdsEndpoint endpoint = NativeTlsAdapter.endpoint(url);
        return endpoint != null && "tri".equals(url.getProtocol())
                ? new XdsAdmissionInvoker<>(invoker, endpoint)
                : invoker;
    }

    @Override
    public void destroy() {
        List<ServerLease> retiring;
        Set<ServerLease> covered;
        List<OwnedExporter<?>> closing;
        synchronized (this) {
            if (destroying || (delegateDestroyed && leases.isEmpty() && exporters.isEmpty())) {
                return;
            }
            destroyed = true;
            destroying = true;
            retiring = new ArrayList<>(leases);
            covered = new HashSet<>(leases);
            // An export outside our monitor can create a socket *after* delegate.destroy closes servers.
            // Its guard/handle cannot be acknowledged by this destroy attempt.
            covered.removeAll(pendingExports);
            closing = new ArrayList<>();
            for (OwnedExporter<?> exporter : exporters) {
                if (covered.contains(exporter.lease)) {
                    closing.add(exporter);
                }
            }
        }
        try {
            retiring.forEach(ServerLease::retire);
            try {
                delegate.destroy();
            } catch (RuntimeException | Error error) {
                // No generation-isolated transport lookup exists: uncertainty revokes even a shared port.
                retiring.forEach(ServerLease::failClosed);
                throw error;
            }
            // A normal destroy return is not close confirmation (registry/shared transports may
            // remain live). Retain both the generation guard and cleanup handles for another attempt.
            covered.removeIf(lease -> {
                if (XdsServerBindings.discardRetired(lease)) {
                    return false;
                }
                lease.failClosed();
                return true;
            });
            closing.removeIf(exporter -> !covered.contains(exporter.lease));
            synchronized (this) {
                delegateDestroyed = true;
                closing.forEach(OwnedExporter::release);
                exporters.removeAll(closing);
                leases.removeAll(covered);
            }
        } finally {
            // State is already retired, so another framework's readiness never waits for this cleanup.
            try {
                retiring.forEach(ServerLease::cleanup);
            } finally {
                synchronized (this) {
                    destroying = false;
                }
            }
        }
    }

    private final class OwnedExporter<T> implements Exporter<T> {
        final Exporter<T> delegate;
        final ServerLease lease;
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicBoolean unexporting = new AtomicBoolean();

        OwnedExporter(Exporter<T> delegate, ServerLease lease) {
            this.delegate = delegate;
            this.lease = lease;
        }

        @Override
        public Invoker<T> getInvoker() {
            return delegate.getInvoker();
        }

        @Override
        public void register() {
            delegate.register();
        }

        @Override
        public void unregister() {
            delegate.unregister();
        }

        @Override
        public void unexport() {
            if (closed.get() || !unexporting.compareAndSet(false, true)) {
                return;
            }
            try {
                if (closed.get()) {
                    return;
                }
                try {
                    delegate.unexport();
                } catch (RuntimeException | Error error) {
                    // Preserve this handle for another unexport/destroy; failure is not socket-close proof.
                    lease.failClosed();
                    throw error;
                }
                closed.set(true);
                synchronized (NativeSecurityProtocol.this) {
                    exporters.remove(this);
                }
            } finally {
                try {
                    lease.close();
                } finally {
                    unexporting.set(false);
                }
            }
        }

        void release() {
            // Retirement was done before delegate.destroy, even if unexport is still in its delegate.
            closed.set(true);
        }
    }
}

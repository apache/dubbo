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
import org.apache.dubbo.common.extension.ExtensionLoader;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.qos.probe.ReadinessProbe;
import org.apache.dubbo.remoting.RemotingServer;
import org.apache.dubbo.remoting.Transporters;
import org.apache.dubbo.remoting.transport.ChannelHandlerAdapter;
import org.apache.dubbo.rpc.DefaultProtocolServer;
import org.apache.dubbo.rpc.Exporter;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.ProtocolServer;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.xds.bootstrap.Bootstrapper;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.BootstrapInfo;
import org.apache.dubbo.xds.client.XdsClient;
import org.apache.dubbo.xds.client.XdsRuntimePool;
import org.apache.dubbo.xds.security.XdsServerBindings.ServerLease;
import org.apache.dubbo.xds.security.XdsServerBindings.ServingStatus;
import org.apache.dubbo.xds.security.XdsServerBindings.ServingStatus.State;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.grpc.xds.shaded.io.envoyproxy.envoy.config.listener.v3.Listener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.apache.dubbo.xds.security.InboundSecurityTest.PRINCIPAL;
import static org.apache.dubbo.xds.security.InboundSecurityTest.bootstrapJson;
import static org.apache.dubbo.xds.security.InboundSecurityTest.listener;
import static org.apache.dubbo.xds.security.InboundSecurityTest.writeIdentity;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class XdsServerBindingsTest {
    @TempDir
    Path directory;

    private final Map<ServerLease, RemotingServer> sockets = new IdentityHashMap<>();

    @Test
    void reserveInitialExportAndRetirementAreDistinctAndSnapshotsAreImmutable() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease lease = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        try {
            ServingStatus reserved = status(application, port);
            assertEquals(State.RESERVED, reserved.getState());
            assertFalse(XdsServerBindings.isReady(framework));
            Map<Integer, ServingStatus> snapshot = XdsServerBindings.inspect(application);
            assertThrows(UnsupportedOperationException.class, snapshot::clear);
            accept(port, plaintext(port), bootstrap);
            lease.awaitInitial(1000);
            assertEquals(State.EXPORT_PENDING, status(application, port).getState());
            assertFalse(XdsServerBindings.isReady(framework));
            markExported(lease, application);
            markExported(lease, application);
            ServingStatus serving = status(application, port);
            assertEquals(State.SERVING, serving.getState());
            assertEquals(1, serving.getExportedReferences());
            assertFalse(serving.isTls());
            assertTrue(XdsServerBindings.isReady(framework));
            XdsServerBindings.binding(port).lastError = "StatusRuntimeException";
            assertTrue(XdsServerBindings.isReady(framework), "ADS errors do not revoke last-good serving policy");
            assertEquals("StatusRuntimeException", status(application, port).getLastError());
            assertEquals(State.RESERVED, reserved.getState());
            lease.close();
            lease.close();
            assertEquals(State.RETIRED, status(application, port).getState());
            assertEquals(0, status(application, port).getReferences());
            assertEquals(0, status(application, port).getExportedReferences());
            assertEquals(-1, status(application, port).getSecurityEpoch());
            assertFalse(XdsServerBindings.isReady(framework));
            assertTrue(XdsServerBindings.isManaged(port), "Closing the lease must retain the fail-closed guard");
            assertThrows(IllegalStateException.class, lease::markExported);
            assertEquals(State.SERVING, serving.getState());
        } finally {
            release(lease);
            framework.destroy();
        }
        assertFalse(XdsServerBindings.isManaged(port));
    }

    @Test
    void actualRemotingServerClosedFlagRevokesServingAndAllowsRetiredGuardRemoval() throws Exception {
        assertConfirmedSocketClose(true);
    }

    @Test
    void actualDefaultProtocolServerCloseRevokesServingAndAllowsRetiredGuardRemoval() throws Exception {
        assertConfirmedSocketClose(false);
    }

    @SuppressWarnings("unchecked")
    private void assertConfirmedSocketClose(boolean closeRemoting) throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease reservation = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        URL url = URL.valueOf("tri://127.0.0.1:" + port + "/test?server=netty4&codec=telnet&xds.enabled=true")
                .setScopeModel(application.getInternalModule())
                .addParameter("xds.bootstrap.config", bootstrapJson(directory, 1, "bindings-test"));
        RemotingServer remoting = Transporters.bind(url, new ChannelHandlerAdapter());
        DefaultProtocolServer server = new DefaultProtocolServer(remoting);
        Protocol delegate = mock(Protocol.class);
        NativeSecurityProtocol protocol = new NativeSecurityProtocol(delegate);
        Invoker<Object> invoker = mock(Invoker.class);
        when(invoker.getUrl()).thenReturn(url);
        when(delegate.export(invoker)).thenReturn(mock(Exporter.class));
        when(delegate.getServers()).thenReturn(Collections.singletonList(server));
        doAnswer(call -> {
                    server.close();
                    return null;
                })
                .when(delegate)
                .destroy();
        try {
            accept(port, plaintext(port), bootstrap);
            protocol.export(invoker);
            release(reservation);
            assertFalse(remoting.isClosed());
            assertTrue(remoting.isBound());
            assertTrue(status(application, port).isServing());
            if (closeRemoting) {
                remoting.close();
            } else {
                server.close();
            }
            assertTrue(remoting.isClosed());
            assertEquals(State.TRANSPORT_CLOSED, status(application, port).getState());
            assertEquals(1, status(application, port).getExportedReferences());
            assertFalse(XdsServerBindings.isReady(framework));
            protocol.destroy();
            assertFalse(XdsServerBindings.isManaged(port));
        } finally {
            remoting.close();
            protocol.destroy();
            release(reservation);
            framework.destroy();
        }
    }

    @Test
    void successfulExportWithoutTransportEvidenceIsUnprovenAndCannotDiscardItsGuard() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease lease = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        URL url = URL.valueOf("tri://127.0.0.1:" + port).setScopeModel(application);
        RemotingServer server = socket(url);
        try {
            accept(port, plaintext(port), bootstrap);
            lease.bindTransport(url, Collections.singletonList(mock(ProtocolServer.class)));
            lease.markExported();
            assertEquals(1, status(application, port).getExportedReferences());
            assertEquals(State.TRANSPORT_UNPROVEN, status(application, port).getState());
            assertFalse(XdsServerBindings.isReady(framework));
            lease.close();
            assertFalse(XdsServerBindings.discardRetired(lease));
            assertTrue(XdsServerBindings.isManaged(port));
            assertThrows(
                    IllegalStateException.class,
                    () -> XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application));
            lease.bindTransport(url, Collections.singletonList(new DefaultProtocolServer(server)));
            assertFalse(XdsServerBindings.discardRetired(lease), "A live socket still owns the retired generation");
            server.close();
            assertTrue(XdsServerBindings.discardRetired(lease));
            assertFalse(XdsServerBindings.isManaged(port));
        } finally {
            server.close();
            lease.bindTransport(url, Collections.singletonList(new DefaultProtocolServer(server)));
            release(lease);
            framework.destroy();
        }
    }

    @Test
    void transportEvidenceMatchesActualBindPortAndExplicitApplicationOrFrameworkOwnership() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        FrameworkModel other = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        ApplicationModel sibling = framework.newApplication();
        ApplicationModel foreign = other.newApplication();
        int port = NetUtils.getAvailablePort();
        int advertised = NetUtils.getAvailablePort(port + 1);
        BootstrapInfo bootstrap = bootstrap();
        ServerLease lease = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        URL provider = URL.valueOf("tri://127.0.0.1:" + advertised)
                .addParameter("bind.port", port)
                .setScopeModel(application);
        RemotingServer wrongPort = socket(provider.addParameter("bind.port", advertised));
        RemotingServer wrongApp = socket(URL.valueOf(provider.toFullString()).setScopeModel(sibling));
        RemotingServer wrongFramework =
                socket(URL.valueOf(provider.toFullString()).setScopeModel(foreign));
        RemotingServer unscoped = socket(URL.valueOf(provider.toFullString()));
        RemotingServer actual = socket(provider);
        try {
            accept(port, plaintext(port), bootstrap);
            lease.bindTransport(
                    provider,
                    Arrays.asList(
                            new DefaultProtocolServer(wrongPort),
                            new DefaultProtocolServer(wrongApp),
                            new DefaultProtocolServer(wrongFramework),
                            new DefaultProtocolServer(unscoped)));
            lease.markExported();
            assertEquals(State.TRANSPORT_UNPROVEN, status(application, port).getState());
            assertTrue(XdsServerBindings.inspect(sibling).isEmpty());
            assertTrue(XdsServerBindings.inspect(foreign).isEmpty());
            assertTrue(XdsServerBindings.isReady(other));
            lease.bindTransport(
                    provider,
                    Arrays.asList(
                            new DefaultProtocolServer(wrongApp),
                            new DefaultProtocolServer(wrongFramework),
                            new DefaultProtocolServer(actual)));
            assertTrue(XdsServerBindings.isReady(framework));
            actual.close();
            assertEquals(State.TRANSPORT_CLOSED, status(application, port).getState());
            assertFalse(XdsServerBindings.isReady(framework), "Unrelated live servers cannot make this owner ready");
            RemotingServer frameworkOwned =
                    socket(URL.valueOf(provider.toFullString()).setScopeModel(framework));
            try {
                lease.bindTransport(provider, Collections.singletonList(new DefaultProtocolServer(frameworkOwned)));
                assertTrue(XdsServerBindings.isReady(framework));
            } finally {
                frameworkOwned.close();
            }
        } finally {
            actual.close();
            wrongPort.close();
            wrongApp.close();
            wrongFramework.close();
            unscoped.close();
            release(lease);
            framework.destroy();
            other.destroy();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void normalDestroyReturnWithLiveSocketRetainsGenerationAndRetriesEvenIfServerListIsCleared() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        FrameworkModel other = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        ApplicationModel replacementApplication = other.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease reservation = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        Protocol delegate = mock(Protocol.class);
        NativeSecurityProtocol protocol = new NativeSecurityProtocol(delegate);
        Invoker<Object> invoker = nativeInvoker(application, port, 1000);
        RemotingServer server = transport(delegate, invoker.getUrl());
        when(delegate.export(invoker)).thenReturn(mock(Exporter.class));
        doAnswer(call -> {
                    when(delegate.getServers()).thenReturn(Collections.emptyList());
                    return null;
                })
                .when(delegate)
                .destroy();
        XdsServerBindings.Binding generation = XdsServerBindings.binding(port);
        try {
            accept(port, plaintext(port), bootstrap);
            protocol.export(invoker);
            release(reservation);
            assertTrue(XdsServerBindings.isReady(framework));
            protocol.destroy();
            protocol.destroy();
            assertFalse(server.isClosed());
            assertSame(generation, XdsServerBindings.binding(port));
            assertNull(generation.policy);
            assertEquals(State.RETIRED, status(application, port).getState());
            assertFalse(XdsServerBindings.isReady(framework));
            assertTrue(XdsServerBindings.isReady(other));
            assertThrows(
                    IllegalStateException.class,
                    () -> XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, replacementApplication));
            assertSame(generation, XdsServerBindings.binding(port));
            server.close();
            protocol.destroy();
            protocol.destroy();
            verify(delegate, times(3)).destroy();
            assertTrue(XdsServerBindings.inspect(application).isEmpty());
            assertFalse(XdsServerBindings.isManaged(port));
            ServerLease replacement =
                    XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, replacementApplication);
            try {
                assertNotSame(generation, XdsServerBindings.binding(port));
                protocol.destroy();
                assertTrue(XdsServerBindings.isManaged(port));
            } finally {
                release(replacement);
            }
        } finally {
            server.close();
            protocol.destroy();
            release(reservation);
            framework.destroy();
            other.destroy();
        }
    }

    @Test
    void sharedPortTracksEachApplicationAndDoesNotReportAnotherFrameworksReadiness() throws Exception {
        FrameworkModel first = new FrameworkModel();
        FrameworkModel second = new FrameworkModel();
        ApplicationModel a = first.newApplication();
        ApplicationModel b = first.newApplication();
        ApplicationModel c = second.newApplication();
        ApplicationModel unrelated = second.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease a1 = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, a);
        ServerLease a2 = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, a);
        ServerLease b1 = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, b);
        ServerLease c1 = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, c);
        try {
            accept(port, plaintext(port), bootstrap);
            markExported(a1, a);
            assertTrue(status(a, port).isServing());
            assertFalse(status(b, port).isServing(), "An application's pending export is not another's socket");
            assertFalse(XdsServerBindings.isReady(first));
            assertFalse(XdsServerBindings.isReady(second));
            assertTrue(XdsServerBindings.inspect(unrelated).isEmpty());
            markExported(a2, a);
            markExported(b1, b);
            markExported(c1, c);
            assertEquals(2, status(a, port).getExportedReferences());
            assertTrue(XdsServerBindings.isReady(first));
            assertTrue(XdsServerBindings.isReady(second));
            a1.close();
            assertTrue(status(a, port).isServing());
            a2.close();
            assertEquals(State.RETIRED, status(a, port).getState());
            assertFalse(XdsServerBindings.isReady(first));
            assertTrue(XdsServerBindings.isReady(second));
            release(a1);
            release(a2);
            assertTrue(XdsServerBindings.inspect(a).isEmpty());
            assertTrue(XdsServerBindings.isReady(first));
            b1.close();
            c1.close();
            release(b1);
            assertTrue(XdsServerBindings.isManaged(port), "Another protocol still owns a retired socket guard");
            assertTrue(XdsServerBindings.isReady(first));
            assertFalse(XdsServerBindings.isReady(second));
            release(c1);
            assertFalse(XdsServerBindings.isManaged(port));
        } finally {
            release(a1);
            release(a2);
            release(b1);
            release(c1);
            first.destroy();
            second.destroy();
        }
    }

    @Test
    void retiredGenerationBlocksCrossApplicationReplacementUntilEveryOwnerConfirmsShutdown() throws Exception {
        FrameworkModel first = new FrameworkModel();
        FrameworkModel second = new FrameworkModel();
        ApplicationModel oldApplication = first.newApplication();
        ApplicationModel newApplication = second.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease old = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, oldApplication);
        ServerLease shared = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, newApplication);
        XdsServerBindings.Binding generation = XdsServerBindings.binding(port);
        ServerLease replacement = null;
        try {
            accept(port, plaintext(port), bootstrap);
            markExported(old, oldApplication);
            markExported(shared, newApplication);
            old.close();
            shared.close();
            assertThrows(
                    IllegalStateException.class,
                    () -> XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, newApplication));
            assertSame(generation, XdsServerBindings.binding(port));
            assertNull(generation.policy);
            assertEquals(State.RETIRED, status(oldApplication, port).getState());
            assertEquals(State.RETIRED, status(newApplication, port).getState());
            assertFalse(XdsServerBindings.isReady(first));
            assertFalse(XdsServerBindings.isReady(second));
            release(old);
            assertTrue(XdsServerBindings.inspect(oldApplication).isEmpty());
            assertTrue(XdsServerBindings.isReady(first));
            assertFalse(XdsServerBindings.isReady(second));
            assertThrows(
                    IllegalStateException.class,
                    () -> XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, newApplication));
            release(shared);
            replacement = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, newApplication);
            release(old);
            release(shared);
            assertNotSame(generation, XdsServerBindings.binding(port));
            assertTrue(XdsServerBindings.isManaged(port));
            assertEquals(State.RESERVED, status(newApplication, port).getState());
            assertTrue(XdsServerBindings.inspect(oldApplication).isEmpty());
        } finally {
            release(old);
            release(shared);
            if (replacement != null) release(replacement);
            first.destroy();
            second.destroy();
        }
    }

    @Test
    void tlsInspectionDoesNotLoadProvidersOrReadMissingKeyFilesAndUsesActualRuntime() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease lease = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        try {
            accept(port, listener(port), bootstrap);
            markExported(lease, application);
            XdsSecurityRuntime security =
                    XdsServerBindings.binding(port).runtime.getSecurity();
            for (int i = 0; i < 10; i++) {
                assertEquals(
                        State.CREDENTIALS_UNAVAILABLE, status(application, port).getState());
                assertFalse(XdsServerBindings.isReady(framework));
            }
            CertificateFiles.Status unloaded =
                    security.inspectCertificateProviders().get("default");
            assertEquals(CertificateFiles.Status.State.NOT_LOADED, unloaded.getState());
            assertNull(unloaded.getLastRefreshError());
            assertFalse(Files.exists(directory.resolve("key.pem")));
            XdsSecurityTest.Authority authority = new XdsSecurityTest.Authority();
            writeIdentity(directory, authority.identity(PRINCIPAL), authority);
            assertEquals(
                    State.CREDENTIALS_UNAVAILABLE, status(application, port).getState());
            lease.awaitInitial(1000);
            ServingStatus ready = status(application, port);
            assertTrue(ready.isServing());
            assertTrue(ready.isTls());
            assertEquals(security.getEpoch(), ready.getSecurityEpoch());
            Files.delete(directory.resolve("key.pem"));
            assertTrue(status(application, port).isServing(), "Missing agent files retain valid accepted material");
            assertEquals(
                    CertificateFiles.Status.State.READY,
                    security.inspectCertificateProviders().get("default").getState());
        } finally {
            release(lease);
            framework.destroy();
        }
    }

    @Test
    void expiredAcceptedCredentialsAreNotServingWithoutPollingFiles() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        int port = NetUtils.getAvailablePort();
        String config = bootstrapJson(directory, 1, "expiry-test").replace("0.1s", "900s");
        BootstrapInfo bootstrap = Bootstrapper.parse(config);
        XdsSecurityTest.Authority authority = new XdsSecurityTest.Authority();
        long now = System.currentTimeMillis();
        XdsSecurityTest.Identity identity = authority.identity(PRINCIPAL, now - 60_000, now + 5000);
        writeIdentity(directory, identity, authority);
        ServerLease lease = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        try {
            accept(port, listener(port), bootstrap);
            lease.awaitInitial(1000);
            markExported(lease, application);
            assertTrue(status(application, port).isServing());
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (System.currentTimeMillis()
                            <= identity.certificate.getNotAfter().getTime()
                    && System.nanoTime() < end) {
                Thread.sleep(20);
            }
            XdsSecurityRuntime security =
                    XdsServerBindings.binding(port).runtime.getSecurity();
            assertEquals(
                    CertificateFiles.Status.State.EXPIRED,
                    security.inspectCertificateProviders().get("default").getState());
            assertEquals(
                    State.CREDENTIALS_UNAVAILABLE, status(application, port).getState());
            assertFalse(XdsServerBindings.isReady(framework));
        } finally {
            release(lease);
            framework.destroy();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void protocolMarksOnlySuccessfulExportsAndClosesEachReferenceOnce() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease reservation = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        Protocol delegate = mock(Protocol.class);
        NativeSecurityProtocol protocol = new NativeSecurityProtocol(delegate);
        Invoker<Object> invoker = mock(Invoker.class);
        URL url = URL.valueOf("tri://127.0.0.1:" + port + "/test?xds.enabled=true&xds.bootstrap.wait=1000")
                .setScopeModel(application)
                .addParameter("xds.bootstrap.config", bootstrapJson(directory, 1, "bindings-test"));
        when(invoker.getUrl()).thenReturn(url);
        transport(delegate, url);
        Exporter<Object> first = mock(Exporter.class);
        Exporter<Object> second = mock(Exporter.class);
        RuntimeException failed = new IllegalStateException("delegate export failed");
        when(delegate.export(invoker))
                .thenAnswer(call -> {
                    assertEquals(0, status(application, port).getExportedReferences());
                    return first;
                })
                .thenReturn(second)
                .thenThrow(failed);
        try {
            accept(port, plaintext(port), bootstrap);
            Exporter<Object> a = protocol.export(invoker);
            Exporter<Object> b = protocol.export(invoker);
            assertEquals(2, status(application, port).getExportedReferences());
            assertSame(failed, assertThrows(IllegalStateException.class, () -> protocol.export(invoker)));
            assertEquals(2, status(application, port).getExportedReferences());
            reservation.close();
            doThrow(new IllegalStateException("unexport failed"))
                    .doNothing()
                    .when(first)
                    .unexport();
            assertThrows(IllegalStateException.class, a::unexport);
            assertEquals(State.RETIRED, status(application, port).getState());
            assertNull(XdsServerBindings.binding(port).policy, "An uncertain shared socket revokes the port policy");
            assertFalse(XdsServerBindings.isReady(framework));
            a.unexport();
            a.unexport();
            verify(first, times(2)).unexport();
            assertEquals(1, status(application, port).getExportedReferences());
            b.unexport();
            b.unexport();
            verify(second, times(1)).unexport();
            assertEquals(State.RETIRED, status(application, port).getState());
            protocol.destroy();
            protocol.destroy();
            verify(delegate, times(1)).destroy();
            assertTrue(XdsServerBindings.isManaged(port), "The independent reservation still retains its guard");
            release(reservation);
            assertFalse(XdsServerBindings.isManaged(port));
            assertTrue(XdsServerBindings.isReady(framework));
        } finally {
            protocol.destroy();
            release(reservation);
            framework.destroy();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void registryExportBindsProviderSocketRatherThanRegistryAddress() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease reservation = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        Protocol delegate = mock(Protocol.class);
        NativeSecurityProtocol protocol = new NativeSecurityProtocol(delegate);
        URL provider = URL.valueOf("tri://127.0.0.1:17070/test")
                .setScopeModel(application)
                .addParameter("bind.port", port);
        URL registry = URL.valueOf("registry://127.0.0.1:1?registry=xds")
                .setScopeModel(application)
                .addParameter("xds.bootstrap.config", bootstrapJson(directory, 1, "bindings-test"))
                .putAttribute(org.apache.dubbo.rpc.cluster.Constants.EXPORT_KEY, provider);
        Invoker<Object> invoker = mock(Invoker.class);
        when(invoker.getUrl()).thenReturn(registry);
        RemotingServer server = transport(delegate, provider);
        when(delegate.export(invoker)).thenReturn(mock(Exporter.class));
        try {
            accept(port, plaintext(port), bootstrap);
            protocol.export(invoker);
            assertTrue(status(application, port).isServing());
            verify(delegate).getServers();
            release(reservation);
            new DefaultProtocolServer(server).close();
            assertEquals(State.TRANSPORT_CLOSED, status(application, port).getState());
            assertFalse(XdsServerBindings.isReady(framework));
            protocol.destroy();
            assertFalse(XdsServerBindings.isManaged(port));
        } finally {
            server.close();
            protocol.destroy();
            release(reservation);
            framework.destroy();
        }
    }

    @Test
    void throwingDelegateExportNeverServesEvenIfItCreatedALiveServer() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease reservation = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        Protocol delegate = mock(Protocol.class);
        NativeSecurityProtocol protocol = new NativeSecurityProtocol(delegate);
        Invoker<Object> invoker = nativeInvoker(application, port, 1000);
        RemotingServer server = transport(delegate, invoker.getUrl());
        when(delegate.export(invoker)).thenThrow(new IllegalStateException("failed after bind"));
        try {
            accept(port, plaintext(port), bootstrap);
            assertThrows(IllegalStateException.class, () -> protocol.export(invoker));
            assertEquals(0, status(application, port).getExportedReferences());
            assertFalse(XdsServerBindings.isReady(framework));
            release(reservation);
            assertEquals(State.RETIRED, status(application, port).getState());
            protocol.destroy();
            assertTrue(server.isClosed());
            assertFalse(XdsServerBindings.isManaged(port));
        } finally {
            server.close();
            protocol.destroy();
            release(reservation);
            framework.destroy();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void failedDestroyRetainsFailClosedGuardAndCleanupHandlesUntilRetrySucceeds() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease reservation = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        Protocol delegate = mock(Protocol.class);
        NativeSecurityProtocol protocol = new NativeSecurityProtocol(delegate);
        Invoker<Object> invoker = mock(Invoker.class);
        when(invoker.getUrl())
                .thenReturn(URL.valueOf("tri://127.0.0.1:" + port + "/test?xds.enabled=true")
                        .setScopeModel(application)
                        .addParameter("xds.bootstrap.config", bootstrapJson(directory, 1, "bindings-test")));
        RemotingServer server = transport(delegate, invoker.getUrl());
        Exporter<Object> transport = mock(Exporter.class);
        when(delegate.export(any())).thenReturn(transport);
        try {
            accept(port, plaintext(port), bootstrap);
            Exporter<Object> exported = protocol.export(invoker);
            release(reservation);
            assertTrue(status(application, port).isServing());
            doThrow(new IllegalStateException("destroy failed"))
                    .doThrow(new IllegalStateException("destroy failed again"))
                    .doAnswer(call -> {
                        server.close();
                        return null;
                    })
                    .when(delegate)
                    .destroy();
            assertThrows(IllegalStateException.class, protocol::destroy);
            assertTrue(XdsServerBindings.isManaged(port));
            assertEquals(State.RETIRED, status(application, port).getState());
            assertNull(XdsServerBindings.binding(port).policy);
            assertFalse(XdsServerBindings.isReady(framework));
            assertThrows(IllegalStateException.class, () -> protocol.export(invoker));
            exported.unexport();
            verify(transport).unexport();
            assertTrue(XdsServerBindings.isManaged(port), "Unexport is not confirmation that the port closed");
            assertThrows(IllegalStateException.class, protocol::destroy);
            assertEquals(State.RETIRED, status(application, port).getState());
            protocol.destroy();
            protocol.destroy();
            verify(delegate, times(3)).destroy();
            assertTrue(XdsServerBindings.inspect(application).isEmpty());
            assertFalse(XdsServerBindings.isManaged(port));
        } finally {
            server.close();
            doNothing().when(delegate).destroy();
            protocol.destroy();
            release(reservation);
            framework.destroy();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void destroyDuringUnexportDoesNotLeakLeaseOrRetiredGuard() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease reservation = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        Protocol delegate = mock(Protocol.class);
        NativeSecurityProtocol protocol = new NativeSecurityProtocol(delegate);
        Invoker<Object> invoker = mock(Invoker.class);
        when(invoker.getUrl())
                .thenReturn(URL.valueOf("tri://127.0.0.1:" + port + "/test?xds.enabled=true")
                        .setScopeModel(application)
                        .addParameter("xds.bootstrap.config", bootstrapJson(directory, 1, "bindings-test")));
        transport(delegate, invoker.getUrl());
        Exporter<Object> exported = mock(Exporter.class);
        when(delegate.export(any())).thenReturn(exported);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        CompletableFuture<Void> unexport = null;
        doAnswer(call -> {
                    entered.countDown();
                    assertTrue(finish.await(5, TimeUnit.SECONDS));
                    return null;
                })
                .when(exported)
                .unexport();
        try {
            accept(port, plaintext(port), bootstrap);
            Exporter<Object> owned = protocol.export(invoker);
            release(reservation);
            unexport = CompletableFuture.runAsync(owned::unexport);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            protocol.destroy();
            assertFalse(XdsServerBindings.isManaged(port));
            assertTrue(XdsServerBindings.inspect(application).isEmpty());
            finish.countDown();
            unexport.get(5, TimeUnit.SECONDS);
            owned.unexport();
            verify(exported, times(1)).unexport();
        } finally {
            finish.countDown();
            if (unexport != null) unexport.get(5, TimeUnit.SECONDS);
            protocol.destroy();
            release(reservation);
            framework.destroy();
        }
    }

    @Test
    void slowRuntimeCleanupDoesNotHoldGlobalMonitorOrBlockAnotherFrameworkProbe() throws Exception {
        FrameworkModel first = new FrameworkModel();
        FrameworkModel second = new FrameworkModel();
        ApplicationModel a = first.newApplication();
        ApplicationModel b = second.newApplication();
        int slowPort = NetUtils.getAvailablePort();
        int readyPort = NetUtils.getAvailablePort(slowPort + 1);
        int acquiringPort = NetUtils.getAvailablePort(readyPort + 1);
        BootstrapInfo bootstrap = bootstrap();
        ServerLease ready = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + readyPort, readyPort, b);
        ServerLease slow = null;
        CompletableFuture<Void> cleanup = null;
        CompletableFuture<ServerLease> acquisition = null;
        AtomicReference<Thread> acquiringThread = new AtomicReference<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        XdsRuntimePool.Lease runtime = mock(XdsRuntimePool.Lease.class);
        XdsClient client = mock(XdsClient.class);
        AutoCloseable watch = mock(AutoCloseable.class);
        when(runtime.getClient()).thenReturn(client);
        when(client.watch(any(), any(), any())).thenReturn(watch);
        doAnswer(call -> {
                    assertFalse(Thread.holdsLock(XdsServerBindings.class));
                    synchronized (XdsRuntimePool.class) {
                        entered.countDown();
                        assertTrue(finish.await(10, TimeUnit.SECONDS));
                    }
                    return null;
                })
                .when(runtime)
                .close();
        try {
            accept(readyPort, plaintext(readyPort), bootstrap);
            markExported(ready, b);
            try (org.mockito.MockedStatic<XdsRuntimePool> pool = mockStatic(XdsRuntimePool.class)) {
                pool.when(() -> XdsRuntimePool.acquire(bootstrap)).thenReturn(runtime);
                slow = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + slowPort, slowPort, a);
            }
            ServerLease closing = slow;
            cleanup = CompletableFuture.runAsync(closing::close);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            acquisition = CompletableFuture.supplyAsync(() -> {
                acquiringThread.set(Thread.currentThread());
                return XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + acquiringPort, acquiringPort, a);
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((acquiringThread.get() == null || acquiringThread.get().getState() != Thread.State.BLOCKED)
                    && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertNotNull(acquiringThread.get());
            assertEquals(Thread.State.BLOCKED, acquiringThread.get().getState());
            CompletableFuture<Void> probes = CompletableFuture.runAsync(() -> {
                assertEquals(State.RETIRED, status(a, slowPort).getState());
                assertFalse(XdsServerBindings.isReady(first));
                assertTrue(status(b, readyPort).isServing());
                assertTrue(XdsServerBindings.isReady(second));
                closing.close();
                assertThrows(
                        IllegalStateException.class,
                        () -> XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + slowPort, slowPort, b));
            });
            probes.get(2, TimeUnit.SECONDS);
            assertFalse(cleanup.isDone());
            finish.countDown();
            cleanup.get(5, TimeUnit.SECONDS);
            verify(watch).close();
            verify(runtime, times(1)).close();
        } finally {
            finish.countDown();
            if (cleanup != null) cleanup.get(5, TimeUnit.SECONDS);
            if (acquisition != null) release(acquisition.get(5, TimeUnit.SECONDS));
            if (slow != null) release(slow);
            release(ready);
            first.destroy();
            second.destroy();
        }
    }

    @Test
    void destroyCancelsLdsWaitWithoutHoldingProtocolMonitor() throws Exception {
        assertDestroyCancelsWait(false);
    }

    @Test
    void destroyCancelsCertificateWaitWithoutHoldingProtocolMonitor() throws Exception {
        assertDestroyCancelsWait(true);
    }

    @SuppressWarnings("unchecked")
    private void assertDestroyCancelsWait(boolean tls) throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease reservation = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        Protocol delegate = mock(Protocol.class);
        NativeSecurityProtocol protocol = new NativeSecurityProtocol(delegate);
        Invoker<Object> invoker = nativeInvoker(application, port, 10000);
        CompletableFuture<Exporter<Object>> exporting = null;
        try {
            if (tls) accept(port, listener(port), bootstrap);
            exporting = CompletableFuture.supplyAsync(() -> protocol.export(invoker));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (status(application, port).getReferences() != 2 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(2, status(application, port).getReferences());
            release(reservation);
            CompletableFuture.runAsync(protocol::destroy).get(2, TimeUnit.SECONDS);
            CompletableFuture<Exporter<Object>> result = exporting;
            ExecutionException failure = assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            verify(delegate, never()).export(any());
            protocol.destroy();
            assertFalse(XdsServerBindings.isManaged(port));
            assertTrue(XdsServerBindings.inspect(application).isEmpty());
        } finally {
            protocol.destroy();
            if (exporting != null) exporting.handle((value, error) -> null).get(5, TimeUnit.SECONDS);
            protocol.destroy();
            release(reservation);
            framework.destroy();
        }
    }

    @Test
    void exportCompletingAfterDestroyIsNeverServingAndItsExporterIsCleaned() throws Exception {
        assertExportDestroyRace(false);
    }

    @Test
    void exportCompletingAfterDestroyKeepsGuardWhenExporterCleanupFails() throws Exception {
        assertExportDestroyRace(true);
    }

    @SuppressWarnings("unchecked")
    private void assertExportDestroyRace(boolean cleanupFails) throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        int port = NetUtils.getAvailablePort();
        BootstrapInfo bootstrap = bootstrap();
        ServerLease reservation = XdsServerBindings.acquire(bootstrap, "0.0.0.0:" + port, port, application);
        Protocol delegate = mock(Protocol.class);
        NativeSecurityProtocol protocol = new NativeSecurityProtocol(delegate);
        Invoker<Object> invoker = nativeInvoker(application, port, 1000);
        RemotingServer server = transport(delegate, invoker.getUrl());
        Exporter<Object> transport = mock(Exporter.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        CompletableFuture<Exporter<Object>> exporting = null;
        when(delegate.export(invoker)).thenAnswer(call -> {
            assertFalse(Thread.holdsLock(protocol));
            entered.countDown();
            assertTrue(finish.await(5, TimeUnit.SECONDS));
            return transport;
        });
        doAnswer(call -> {
                    assertFalse(Thread.holdsLock(protocol));
                    assertEquals(State.RETIRED, status(application, port).getState());
                    assertNull(XdsServerBindings.binding(port).policy);
                    server.close();
                    return null;
                })
                .when(delegate)
                .destroy();
        if (cleanupFails) {
            doThrow(new IllegalStateException("racing exporter cleanup failed"))
                    .when(transport)
                    .unexport();
        }
        try {
            accept(port, plaintext(port), bootstrap);
            exporting = CompletableFuture.supplyAsync(() -> protocol.export(invoker));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            release(reservation);
            CompletableFuture.runAsync(protocol::destroy).get(2, TimeUnit.SECONDS);
            assertTrue(XdsServerBindings.isManaged(port), "In-flight export is not covered by this destroy");
            assertEquals(State.RETIRED, status(application, port).getState());
            assertFalse(XdsServerBindings.isReady(framework));
            finish.countDown();
            CompletableFuture<Exporter<Object>> result = exporting;
            ExecutionException failure = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            assertEquals(cleanupFails ? 1 : 0, failure.getCause().getSuppressed().length);
            verify(transport).unexport();
            assertTrue(XdsServerBindings.isManaged(port));
            assertEquals(State.RETIRED, status(application, port).getState());
            assertEquals(0, status(application, port).getExportedReferences());
            protocol.destroy();
            verify(delegate, times(2)).destroy();
            assertFalse(XdsServerBindings.isManaged(port));
        } finally {
            finish.countDown();
            if (exporting != null) exporting.handle((value, error) -> null).get(5, TimeUnit.SECONDS);
            protocol.destroy();
            release(reservation);
            framework.destroy();
        }
    }

    @SuppressWarnings("unchecked")
    private Invoker<Object> nativeInvoker(ApplicationModel application, int port, int waitMillis) {
        Invoker<Object> invoker = mock(Invoker.class);
        when(invoker.getUrl())
                .thenReturn(URL.valueOf("tri://127.0.0.1:" + port + "/test?xds.enabled=true")
                        .setScopeModel(application)
                        .addParameter("xds.bootstrap.wait", waitMillis)
                        .addParameter("xds.bootstrap.config", bootstrapJson(directory, 1, "bindings-test")));
        return invoker;
    }

    @Test
    void qosSpiActivatesForItsFrameworkAndNoXdsLeavesNormalReadinessUnchanged() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        FrameworkModel other = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        int port = NetUtils.getAvailablePort();
        ServerLease lease = null;
        try {
            ExtensionLoader<ReadinessProbe> loader = framework.getExtensionLoader(ReadinessProbe.class);
            List<ReadinessProbe> activated = loader.getActivateExtension(URL.valueOf("tri://localhost"), new String[0]);
            ReadinessProbe probe = loader.getExtension("xds");
            assertInstanceOf(XdsReadinessProbe.class, probe);
            assertTrue(activated.contains(probe));
            assertTrue(probe.check());
            boolean ordinaryReady =
                    activated.stream().filter(candidate -> candidate != probe).allMatch(ReadinessProbe::check);
            assertEquals(ordinaryReady, activated.stream().allMatch(ReadinessProbe::check));
            ReadinessProbe otherProbe =
                    other.getExtensionLoader(ReadinessProbe.class).getExtension("xds");
            lease = XdsServerBindings.acquire(bootstrap(), "0.0.0.0:" + port, port, application);
            assertFalse(probe.check());
            assertTrue(otherProbe.check());
            release(lease);
            assertTrue(probe.check());
        } finally {
            if (lease != null) release(lease);
            framework.destroy();
            other.destroy();
        }
    }

    @Test
    void coreSecurityClassesRemainLoadableWithoutOptionalQos() throws Exception {
        java.net.URL classes =
                XdsServerBindings.class.getProtectionDomain().getCodeSource().getLocation();
        try (URLClassLoader withoutQos =
                new URLClassLoader(new java.net.URL[] {classes}, getClass().getClassLoader()) {
                    @Override
                    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                        if (name.startsWith("org.apache.dubbo.qos.")) {
                            throw new ClassNotFoundException(name);
                        }
                        if (name.startsWith("org.apache.dubbo.xds.security.")) {
                            Class<?> loaded = findLoadedClass(name);
                            if (loaded == null) loaded = findClass(name);
                            if (resolve) resolveClass(loaded);
                            return loaded;
                        }
                        return super.loadClass(name, resolve);
                    }
                }) {
            Class<?> bindings = Class.forName(XdsServerBindings.class.getName(), true, withoutQos);
            FrameworkModel framework = new FrameworkModel();
            try {
                assertEquals(
                        true,
                        bindings.getMethod("isReady", FrameworkModel.class).invoke(null, framework));
                Class<?> protocol = Class.forName(NativeSecurityProtocol.class.getName(), true, withoutQos);
                assertNotNull(protocol.getConstructor(Protocol.class).newInstance(mock(Protocol.class)));
                assertThrows(
                        NoClassDefFoundError.class,
                        () -> Class.forName(XdsReadinessProbe.class.getName(), true, withoutQos));
            } finally {
                framework.destroy();
            }
        }
    }

    private BootstrapInfo bootstrap() throws Exception {
        return Bootstrapper.parse(bootstrapJson(directory, 1, "bindings-test"));
    }

    private static ServingStatus status(ApplicationModel application, int port) {
        ServingStatus status = XdsServerBindings.inspect(application).get(port);
        assertNotNull(status);
        return status;
    }

    private static Listener plaintext(int port) {
        Listener tls = listener(port);
        return tls.toBuilder()
                .setFilterChains(0, tls.getFilterChains(0).toBuilder().clearTransportSocket())
                .build();
    }

    private static void accept(int port, Listener listener, BootstrapInfo bootstrap) {
        // Focused lease fixture; real ADS ACK/NACK/delete coverage lives in InboundSecurityTest.
        XdsServerBindings.Binding binding = XdsServerBindings.binding(port);
        binding.policy = InboundPolicy.parse(listener, bootstrap);
        binding.initial.complete(null);
    }

    private void markExported(ServerLease lease, ApplicationModel application) {
        RemotingServer server = sockets.computeIfAbsent(
                lease,
                ignored ->
                        socket(URL.valueOf("tri://127.0.0.1:" + lease.getPort()).setScopeModel(application)));
        lease.bindTransport(server.getUrl(), Collections.singletonList(new DefaultProtocolServer(server)));
        lease.markExported();
    }

    private static RemotingServer socket(URL url) {
        RemotingServer server = mock(RemotingServer.class);
        AtomicBoolean closed = new AtomicBoolean();
        when(server.getUrl()).thenReturn(url);
        when(server.isBound()).thenAnswer(call -> {
            assertFalse(Thread.holdsLock(XdsServerBindings.class));
            return !closed.get();
        });
        when(server.isClosed()).thenAnswer(call -> {
            assertFalse(Thread.holdsLock(XdsServerBindings.class));
            return closed.get();
        });
        doAnswer(call -> {
                    closed.set(true);
                    return null;
                })
                .when(server)
                .close();
        return server;
    }

    private static RemotingServer transport(Protocol delegate, URL url) {
        RemotingServer server = socket(url);
        when(delegate.getServers()).thenAnswer(call -> {
            assertFalse(Thread.holdsLock(XdsServerBindings.class));
            return Collections.singletonList(new DefaultProtocolServer(server));
        });
        doAnswer(call -> {
                    server.close();
                    return null;
                })
                .when(delegate)
                .destroy();
        return server;
    }

    private void release(ServerLease lease) {
        RemotingServer server = sockets.get(lease);
        if (server != null) server.close();
        lease.close();
        XdsServerBindings.discardRetired(lease);
    }
}

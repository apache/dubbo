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
import org.apache.dubbo.common.ssl.CertManager;
import org.apache.dubbo.common.ssl.CertProvider;
import org.apache.dubbo.remoting.transport.netty4.ssl.SslContexts;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.xds.bootstrap.Bootstrapper;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.BootstrapInfo;
import org.apache.dubbo.xds.client.XdsClient;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.client.XdsRuntimePool;
import org.apache.dubbo.xds.registry.DiscoveryTarget;
import org.apache.dubbo.xds.registry.XdsEndpoint;
import org.apache.dubbo.xds.security.CertificateFiles.Material;
import org.apache.dubbo.xds.security.CertificateFiles.Status;

import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.google.protobuf.Any;
import com.google.protobuf.BoolValue;
import com.google.protobuf.UnknownFieldSet;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.Address;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.SocketAddress;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.TransportSocket;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.Endpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LocalityLbEndpoints;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.listener.v3.FilterChain;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.CertificateProviderPluginInstance;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.CertificateValidationContext;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.CommonTlsContext;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.DownstreamTlsContext;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.UpstreamTlsContext;
import io.grpc.xds.shaded.io.envoyproxy.envoy.type.matcher.v3.StringMatcher;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class XdsSecurityTest {
    private static final String PRINCIPAL = "spiffe://cluster.local/ns/test/sa/provider";
    private static final AtomicLong SERIAL = new AtomicLong(1);

    @TempDir
    Path directory;

    @Test
    void trustRequiresBothTrustedChainAndMatchingSan() throws Exception {
        Authority ca = new Authority();
        Identity identity = ca.identity(PRINCIPAL);
        CertificateValidationContext validation = validation(PRINCIPAL);
        XdsTrustManager trust = new XdsTrustManager(pem(ca.certificate), validation);
        trust.checkServerTrusted(new X509Certificate[] {identity.certificate}, "RSA");
        trust.checkClientTrusted(new X509Certificate[] {identity.certificate}, "RSA");
        assertThrows(
                CertificateException.class, () -> new XdsTrustManager(pem(ca.certificate), validation("spiffe://wrong"))
                        .checkServerTrusted(new X509Certificate[] {identity.certificate}, "RSA"));
        Authority stranger = new Authority();
        assertThrows(CertificateException.class, () -> new XdsTrustManager(pem(stranger.certificate), validation)
                .checkServerTrusted(new X509Certificate[] {identity.certificate}, "RSA"));
        assertThrows(IllegalArgumentException.class, () -> new XdsTrustManager(new byte[0], validation));
    }

    @Test
    void certificateRotationRetainsCoherentSnapshotAndNormalizesAgentKey() throws Exception {
        Authority ca = new Authority();
        Identity first = ca.identity(PRINCIPAL);
        Identity second = ca.identity(PRINCIPAL);
        writeIdentity(first, ca);
        CertificateFiles files =
                new CertificateFiles(bootstrap().getCertificateProviders().get("default"));
        assertTrue(files.refresh());
        Material old = files.current();
        assertTrue(new String(old.key, StandardCharsets.US_ASCII).contains("BEGIN PRIVATE KEY"));
        Files.write(directory.resolve("cert.pem"), pem(second.certificate));
        assertFalse(files.refresh());
        assertSame(old, files.current());
        assertNotNull(files.getLastError());
        Files.write(directory.resolve("key.pem"), pem(second.keys.getPrivate()));
        assertTrue(files.refresh());
        assertNotEquals(old.getFingerprint(), files.current().getFingerprint());
        Material rotated = files.current();
        Files.write(directory.resolve("key.pem"), new byte[1024 * 1024 + 1]);
        assertFalse(files.refresh());
        assertSame(rotated, files.current());
    }

    @Test
    void fullIdentityChainIsValidatedBeforeAcceptingAnUpdate() throws Exception {
        Authority root = new Authority();
        Authority other = new Authority();
        Identity identity = root.identity(PRINCIPAL);
        Identity unrelated = other.identity(PRINCIPAL);
        writeIdentity(identity, root);
        CertificateFiles files =
                new CertificateFiles(bootstrap().getCertificateProviders().get("default"));
        assertTrue(files.refresh());
        Material good = files.current();
        Status accepted = files.inspect();
        Files.write(
                directory.resolve("cert.pem"),
                concatenate(pem(identity.certificate), pem(root.certificate), pem(unrelated.certificate)));
        // Even an exact trust-bundle member cannot turn a non-CA workload into an appended root.
        Files.write(directory.resolve("root.pem"), concatenate(pem(root.certificate), pem(unrelated.certificate)));
        assertFalse(files.refresh());
        assertSame(good, files.current());
        assertEquals(Status.State.READY, files.inspect().getState());
        assertEquals("IllegalArgumentException", files.inspect().getLastRefreshError());
        assertEquals(accepted.getLastSuccessfulRefreshMillis(), files.inspect().getLastSuccessfulRefreshMillis());
        assertEquals(accepted.getIdentityNotAfterMillis(), files.inspect().getIdentityNotAfterMillis());
        writeIdentity(identity, root);
        assertFalse(files.refresh(), "Rejected bytes must not advance the accepted fingerprint");
        assertNull(files.inspect().getLastRefreshError());
        assertSame(good, files.current());

        Files.write(
                directory.resolve("cert.pem"),
                concatenate(pem(identity.certificate), pem(root.certificate), pem(other.certificate)));
        assertTrue(files.refresh(), "A retired appended self-signed CA is not restored to trust");
        assertEquals(
                2,
                CertificateFactory.getInstance("X.509")
                        .generateCertificates(new ByteArrayInputStream(files.current().chain))
                        .size());
        assertArrayEquals(pem(root.certificate), files.current().roots);
    }

    @Test
    void expiredIdentityIssuerIsRejectedEvenWhenTheLeafIsValid() throws Exception {
        Authority root = new Authority();
        Authority intermediate = new Authority(root);
        Identity identity = intermediate.identity(PRINCIPAL);
        writeIdentity(identity, root);
        CertificateFiles files =
                new CertificateFiles(bootstrap().getCertificateProviders().get("default"));
        assertTrue(files.refresh());
        Material good = files.current();
        long now = System.currentTimeMillis();
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                root.name,
                BigInteger.valueOf(SERIAL.getAndIncrement()),
                new Date(now - 120_000),
                new Date(now - 60_000),
                intermediate.name,
                intermediate.keys.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(0));
        X509Certificate expiredIssuer = root.sign(builder);
        Files.write(
                directory.resolve("cert.pem"),
                concatenate(pem(identity.certificate), pem(expiredIssuer), pem(root.certificate)));
        assertFalse(files.refresh());
        assertSame(good, files.current());
        assertEquals("IllegalArgumentException", files.inspect().getLastRefreshError());
    }

    @Test
    void cachedEndpointRejectsAnIssuerThatExpiresWithoutAnEpochChange() throws Exception {
        Authority root = new Authority();
        Authority intermediate = new Authority(root);
        long now = System.currentTimeMillis();
        Identity identity = intermediate.identity(PRINCIPAL, now - 60_000, now + 7_200_000);
        writeIdentity(identity, root);
        Files.write(
                directory.resolve("cert.pem"), concatenate(pem(identity.certificate), pem(intermediate.certificate)));
        BootstrapInfo bootstrap = bootstrap();
        AtomicReference<Runnable> polling = new AtomicReference<>();
        try (XdsSecurityRuntime runtime = manualRuntime(bootstrap, polling)) {
            XdsEndpoint endpoint = endpoint(runtime, cluster(common(PRINCIPAL)));
            assertThrows(IllegalStateException.class, endpoint::getCertificate);
            pollNow(runtime, polling);
            CertificateFiles files = registeredFiles(runtime, "default");
            Material material = files.current();
            // Control only the accepted issuer's validity clock; keep real PEM, key and signatures.
            Field chain = Material.class.getDeclaredField("identityChain");
            chain.setAccessible(true);
            X509Certificate[] acceptedChain = (X509Certificate[]) chain.get(material);
            assertEquals(2, acceptedChain.length);
            AtomicReference<Date> clock = new AtomicReference<>(new Date(now));
            X509Certificate issuer = spy(acceptedChain[1]);
            doAnswer(invocation -> {
                        intermediate.certificate.checkValidity(clock.get());
                        return null;
                    })
                    .when(issuer)
                    .checkValidity();
            acceptedChain[1] = issuer;
            NativeCertificate cached = endpoint.getCertificate();
            long epoch = runtime.getEpoch();
            String version = cached.getVersion();
            assertSame(cached, endpoint.getCertificate());
            assertSame(material, files.current());

            clock.set(new Date(intermediate.certificate.getNotAfter().getTime() + 1));
            identity.certificate.checkValidity(clock.get());
            assertThrows(CertificateExpiredException.class, issuer::checkValidity);
            try (MockedStatic<Files> ignored = mockStatic(Files.class, invocation -> {
                throw new AssertionError("Cached validity checks must not read credential files");
            })) {
                assertInstanceOf(
                        CertificateExpiredException.class,
                        assertThrows(IllegalStateException.class, endpoint::getCertificate)
                                .getCause());
                assertThrows(IllegalStateException.class, cached::checkValidity);
                assertThrows(IllegalStateException.class, files::current);
            }
            assertEquals(epoch, runtime.getEpoch());
            assertEquals(version, cached.getVersion());
        }
    }

    @Test
    void certificateInspectionKeepsAcceptedValidityAndClearsRecoveredRefreshErrors() throws Exception {
        Authority ca = new Authority();
        Identity identity = ca.identity(PRINCIPAL);
        writeIdentity(identity, ca);
        CertificateFiles files =
                new CertificateFiles(bootstrap().getCertificateProviders().get("default"));
        assertEquals(Status.State.NOT_LOADED, files.inspect().getState());
        assertNull(files.inspect().getIdentityNotAfterMillis());
        assertTrue(files.refresh());
        Status accepted = files.inspect();
        assertEquals(Status.State.READY, accepted.getState());
        assertEquals(identity.certificate.getNotBefore().getTime(), accepted.getIdentityNotBeforeMillis());
        assertEquals(identity.certificate.getNotAfter().getTime(), accepted.getIdentityNotAfterMillis());
        assertNotNull(accepted.getLastSuccessfulRefreshMillis());
        assertNull(accepted.getLastRefreshError());
        assertFalse(files.refresh());
        assertEquals(accepted.getLastSuccessfulRefreshMillis(), files.inspect().getLastSuccessfulRefreshMillis());
        Material retained = files.current();
        Files.delete(directory.resolve("key.pem"));
        assertFalse(files.refresh());
        Status interrupted = files.inspect();
        assertEquals(Status.State.READY, interrupted.getState());
        assertEquals("NoSuchFileException", interrupted.getLastRefreshError());
        assertEquals(accepted.getIdentityNotAfterMillis(), interrupted.getIdentityNotAfterMillis());
        assertSame(retained, files.current());
        assertNull(accepted.getLastRefreshError());
        Files.write(directory.resolve("key.pem"), pem(identity.keys.getPrivate()));
        assertFalse(files.refresh(), "Same accepted bytes do not create a new generation");
        assertEquals(Status.State.READY, files.inspect().getState());
        assertNull(files.inspect().getLastRefreshError());
        assertEquals(accepted.getLastSuccessfulRefreshMillis(), files.inspect().getLastSuccessfulRefreshMillis());
        assertEquals("NoSuchFileException", interrupted.getLastRefreshError());
    }

    @Test
    void certificateInspectionDoesNotWaitForFileRefreshAndPublishesOnlyCompletedChanges() throws Exception {
        Authority ca = new Authority();
        Identity first = ca.identity(PRINCIPAL);
        writeIdentity(first, ca);
        CertificateFiles files =
                new CertificateFiles(bootstrap().getCertificateProviders().get("default"));
        assertTrue(files.refresh());
        Material retained = files.current();
        Status accepted = files.inspect();

        Files.delete(directory.resolve("key.pem"));
        assertFalse(refreshWhileInspecting(files, during -> {
            assertEquals(Status.State.READY, during.getState());
            assertEquals(accepted.getIdentityNotBeforeMillis(), during.getIdentityNotBeforeMillis());
            assertEquals(accepted.getIdentityNotAfterMillis(), during.getIdentityNotAfterMillis());
            assertEquals(accepted.getLastSuccessfulRefreshMillis(), during.getLastSuccessfulRefreshMillis());
            assertNull(during.getLastRefreshError());
            assertSame(retained, files.current());
        }));
        Status failed = files.inspect();
        assertEquals(Status.State.READY, failed.getState());
        assertEquals("NoSuchFileException", failed.getLastRefreshError());
        assertEquals(accepted.getLastSuccessfulRefreshMillis(), failed.getLastSuccessfulRefreshMillis());
        assertSame(retained, files.current());

        long now = System.currentTimeMillis();
        Identity next = ca.identity(PRINCIPAL, now - 30_000, now + 7_200_000);
        writeIdentity(next, ca);
        assertTrue(refreshWhileInspecting(files, during -> {
            assertEquals(Status.State.READY, during.getState());
            assertEquals(failed.getIdentityNotBeforeMillis(), during.getIdentityNotBeforeMillis());
            assertEquals(failed.getIdentityNotAfterMillis(), during.getIdentityNotAfterMillis());
            assertEquals(failed.getLastSuccessfulRefreshMillis(), during.getLastSuccessfulRefreshMillis());
            assertEquals("NoSuchFileException", during.getLastRefreshError());
            assertSame(retained, files.current());
        }));
        Status rotated = files.inspect();
        assertEquals(Status.State.READY, rotated.getState());
        assertEquals(next.certificate.getNotBefore().getTime(), rotated.getIdentityNotBeforeMillis());
        assertEquals(next.certificate.getNotAfter().getTime(), rotated.getIdentityNotAfterMillis());
        assertTrue(rotated.getLastSuccessfulRefreshMillis() > accepted.getLastSuccessfulRefreshMillis());
        assertNull(rotated.getLastRefreshError());
        assertNotSame(retained, files.current());
        assertNull(accepted.getLastRefreshError());
        assertEquals("NoSuchFileException", failed.getLastRefreshError());
    }

    @Test
    void certificateInspectionPublishesMissingAndInvalidInitialRefreshes() throws Exception {
        CertificateFiles files =
                new CertificateFiles(bootstrap().getCertificateProviders().get("default"));
        assertFalse(refreshWhileInspecting(files, during -> {
            assertEquals(Status.State.NOT_LOADED, during.getState());
            assertNull(during.getLastRefreshError());
            assertNull(during.getLastSuccessfulRefreshMillis());
        }));
        Status missing = files.inspect();
        assertEquals(Status.State.UNAVAILABLE, missing.getState());
        assertEquals("NoSuchFileException", missing.getLastRefreshError());
        assertNull(missing.getIdentityNotBeforeMillis());
        assertNull(missing.getIdentityNotAfterMillis());
        assertNull(missing.getLastSuccessfulRefreshMillis());
        assertThrows(IllegalStateException.class, files::current);

        Files.write(directory.resolve("cert.pem"), "invalid certificate".getBytes(StandardCharsets.US_ASCII));
        Files.write(
                directory.resolve("key.pem"),
                "private key must not appear in diagnostics".getBytes(StandardCharsets.US_ASCII));
        Files.write(directory.resolve("root.pem"), "invalid roots".getBytes(StandardCharsets.US_ASCII));
        assertFalse(refreshWhileInspecting(files, during -> {
            assertEquals(Status.State.UNAVAILABLE, during.getState());
            assertEquals("NoSuchFileException", during.getLastRefreshError());
        }));
        Status invalid = files.inspect();
        assertEquals(Status.State.UNAVAILABLE, invalid.getState());
        assertEquals("CertificateException", invalid.getLastRefreshError());
        assertEquals(files.getLastError(), invalid.getLastRefreshError());
        assertNull(invalid.getIdentityNotBeforeMillis());
        assertNull(invalid.getIdentityNotAfterMillis());
        assertNull(invalid.getLastSuccessfulRefreshMillis());
        assertThrows(IllegalStateException.class, files::current);
        assertEquals("NoSuchFileException", missing.getLastRefreshError());
    }

    private boolean refreshWhileInspecting(CertificateFiles files, Consumer<Status> inspection) throws Exception {
        Path certificate = directory.resolve("cert.pem");
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<Boolean> refresh = executor.submit(() -> {
            // Static mocks are thread-local: only the refresh worker's file IO is delayed.
            try (MockedStatic<Files> ignored = mockStatic(Files.class, invocation -> {
                if (invocation.getMethod().getName().equals("newInputStream")
                        && certificate.equals(invocation.getArgument(0))) {
                    assertTrue(Thread.holdsLock(files), "Refresh must be blocked while holding its monitor");
                    reading.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS), "Blocked file read was not released");
                }
                return invocation.callRealMethod();
            })) {
                return files.refresh();
            }
        });
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS), "Refresh did not reach file IO");
            inspection.accept(assertTimeoutPreemptively(Duration.ofMillis(250), files::inspect));
            assertFalse(refresh.isDone(), "Inspection must finish before the blocked refresh");
            release.countDown();
            return refresh.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "Refresh worker did not stop");
        }
    }

    @Test
    void runtimeCertificateInspectionDoesNotLoadFilesAndSharedOwnersObserveRecovery() throws Exception {
        BootstrapInfo bootstrap = bootstrap("900s");
        try (XdsRuntimePool.Lease first = XdsRuntimePool.acquire(bootstrap);
                XdsRuntimePool.Lease second = XdsRuntimePool.acquire(bootstrap)) {
            Map<String, Status> unloaded = first.getSecurity().inspectCertificateProviders();
            assertEquals(Status.State.NOT_LOADED, unloaded.get("default").getState());
            assertNull(unloaded.get("default").getLastRefreshError());
            assertThrows(UnsupportedOperationException.class, unloaded::clear);
            assertEquals(0, first.getSecurity().getEpoch());
            TlsPolicy policy = TlsPolicy.client(cluster(common(PRINCIPAL)), bootstrap);
            assertThrows(IllegalStateException.class, () -> first.getSecurity().certificate(policy));
            Status missing = second.getSecurity().inspectCertificateProviders().get("default");
            assertEquals(Status.State.UNAVAILABLE, missing.getState());
            assertEquals("NoSuchFileException", missing.getLastRefreshError());
            assertNull(missing.getLastSuccessfulRefreshMillis());
            Authority ca = new Authority();
            CountDownLatch ready = new CountDownLatch(1);
            try (AutoCloseable recovery = second.getSecurity().watchCertificates(ready::countDown)) {
                writeIdentity(ca.identity(PRINCIPAL), ca);
                assertTrue(ready.await(5, TimeUnit.SECONDS));
            }
            assertEquals(
                    Status.State.READY,
                    first.getSecurity()
                            .inspectCertificateProviders()
                            .get("default")
                            .getState());
            assertNull(second.getSecurity()
                    .inspectCertificateProviders()
                    .get("default")
                    .getLastRefreshError());
            assertEquals(Status.State.NOT_LOADED, unloaded.get("default").getState());
            Map<String, Status> accepted = first.getSecurity().inspectCertificateProviders();
            second.getSecurity().close();
            assertTrue(assertTimeoutPreemptively(
                            Duration.ofMillis(250), () -> first.getSecurity().inspectCertificateProviders())
                    .isEmpty());
            assertTrue(second.getSecurity().inspectCertificateProviders().isEmpty());
            assertThrows(IllegalStateException.class, () -> first.getSecurity().certificate(policy));
            assertEquals(Status.State.READY, accepted.get("default").getState());
            assertNull(accepted.get("default").getLastRefreshError());
            assertEquals(Status.State.UNAVAILABLE, missing.getState());
            assertEquals("NoSuchFileException", missing.getLastRefreshError());
        }
    }

    @Test
    void readinessAndNativeConstructionUseOnlyAcceptedMaterialForThePolicy() throws Exception {
        Authority root = new Authority();
        Identity identity = root.identity(PRINCIPAL);
        Identity unrelated = root.identity("spiffe://unrelated");
        writeIdentity(identity, root);
        BootstrapInfo bootstrap = bootstrap();
        AtomicReference<Runnable> polling = new AtomicReference<>();
        try (XdsSecurityRuntime runtime = manualRuntime(bootstrap, polling)) {
            TlsPolicy policy = TlsPolicy.client(cluster(common(PRINCIPAL)), bootstrap);
            AtomicInteger notifications = new AtomicInteger();
            runtime.watchCertificates(notifications::incrementAndGet);
            try (MockedStatic<Files> ignored = mockStatic(Files.class, invocation -> {
                throw new AssertionError("Inspection and initial registration must not read files");
            })) {
                assertFalse(runtime.credentialsReady(policy));
                assertThrows(IllegalStateException.class, () -> runtime.currentCertificate(policy));
                assertFalse(runtime.credentialsReady(policy));
                assertEquals(
                        Status.State.NOT_LOADED,
                        runtime.inspectCertificateProviders().get("default").getState());
            }
            pollNow(runtime, polling);
            long epoch = runtime.getEpoch();
            NativeCertificate accepted = runtime.currentCertificate(policy);
            assertTrue(runtime.credentialsReady(policy));
            assertNotNull(nativeClientContext(accepted));
            int delivered = notifications.get();
            Files.write(
                    directory.resolve("cert.pem"), concatenate(pem(identity.certificate), pem(unrelated.certificate)));
            pollNow(runtime, polling);
            assertEquals(epoch, runtime.getEpoch());
            assertEquals(delivered, notifications.get());
            assertEquals(
                    "IllegalArgumentException",
                    runtime.inspectCertificateProviders().get("default").getLastRefreshError());
            try (MockedStatic<Files> ignored = mockStatic(Files.class, invocation -> {
                throw new AssertionError("Accepted material checks must never perform file IO");
            })) {
                assertTrue(assertTimeoutPreemptively(Duration.ofMillis(250), () -> runtime.credentialsReady(policy)));
                assertEquals(
                        accepted.getVersion(),
                        runtime.currentCertificate(policy).getVersion());
            }
            Files.write(directory.resolve("cert.pem"), pem(identity.certificate));
            pollNow(runtime, polling);
            assertEquals(epoch, runtime.getEpoch());
            assertNull(runtime.inspectCertificateProviders().get("default").getLastRefreshError());
        }
    }

    @Test
    void identityOnlyAndIndependentRootsOnlyProviderSupportRootBundleRotation() throws Exception {
        Authority root = new Authority();
        Authority retired = new Authority();
        Authority intermediate = new Authority(root);
        Identity identity = intermediate.identity(PRINCIPAL);
        writeIdentity(identity, root);
        Files.write(
                directory.resolve("cert.pem"),
                concatenate(
                        pem(identity.certificate),
                        pem(intermediate.certificate),
                        pem(root.certificate),
                        pem(retired.certificate)));
        byte[] overlap = concatenate(pem(root.certificate), pem(retired.certificate));
        Files.write(directory.resolve("root.pem"), overlap);
        BootstrapInfo bootstrap = separateProvidersBootstrap();
        CommonTlsContext common = common(PRINCIPAL).toBuilder()
                .clearTlsCertificateCertificateProviderInstance()
                .setCombinedValidationContext(common(PRINCIPAL).getCombinedValidationContext().toBuilder()
                        .clearValidationContextCertificateProviderInstance()
                        .setDefaultValidationContext(validation(PRINCIPAL).toBuilder()
                                .setCaCertificateProviderInstance(CertificateProviderPluginInstance.newBuilder()
                                        .setInstanceName("roots")
                                        .setCertificateName("ROOTCA"))))
                .build();
        TlsPolicy policy = TlsPolicy.client(cluster(common), bootstrap);
        AtomicReference<Runnable> polling = new AtomicReference<>();
        try (XdsSecurityRuntime runtime = manualRuntime(bootstrap, polling)) {
            assertThrows(IllegalStateException.class, () -> runtime.currentCertificate(policy));
            pollNow(runtime, polling);
            assertTrue(runtime.credentialsReady(policy));
            NativeCertificate before = runtime.currentCertificate(policy);
            assertArrayEquals(overlap, before.getTrustCert());
            assertNotNull(nativeClientContext(before));
            Status roots = runtime.inspectCertificateProviders().get("roots");
            assertEquals(Status.State.READY, roots.getState());
            assertNull(roots.getIdentityNotAfterMillis());
            long epoch = runtime.getEpoch();
            Files.write(directory.resolve("root.pem"), pem(root.certificate));
            pollNow(runtime, polling);
            NativeCertificate after = runtime.currentCertificate(policy);
            assertTrue(runtime.credentialsReady(policy));
            assertTrue(runtime.getEpoch() > epoch);
            assertNotEquals(before.getVersion(), after.getVersion());
            assertArrayEquals(before.getKeyCertChain(), after.getKeyCertChain());
            assertArrayEquals(pem(root.certificate), after.getTrustCert());
            new XdsTrustManager(after.getTrustCert(), validation(PRINCIPAL))
                    .checkServerTrusted(new X509Certificate[] {identity.certificate, intermediate.certificate}, "RSA");
            Identity retiredIdentity = retired.identity(PRINCIPAL);
            assertThrows(
                    CertificateException.class, () -> new XdsTrustManager(after.getTrustCert(), validation(PRINCIPAL))
                            .checkServerTrusted(new X509Certificate[] {retiredIdentity.certificate}, "RSA"));
            Files.write(directory.resolve("root.pem"), "invalid roots".getBytes(StandardCharsets.US_ASCII));
            epoch = runtime.getEpoch();
            pollNow(runtime, polling);
            assertEquals(epoch, runtime.getEpoch());
            assertTrue(runtime.credentialsReady(policy));
            assertEquals(after.getVersion(), runtime.currentCertificate(policy).getVersion());
            assertNotNull(runtime.inspectCertificateProviders().get("roots").getLastRefreshError());
        }
    }

    @Test
    void endpointDecorationFailsFastDuringFirstReadAndRecoversOnCertificateWatch() throws Exception {
        Authority root = new Authority();
        writeIdentity(root.identity(PRINCIPAL), root);
        BootstrapInfo bootstrap = bootstrap();
        AtomicReference<Runnable> polling = new AtomicReference<>();
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(5);
        FrameworkModel framework = new FrameworkModel();
        framework.newApplication();
        try (XdsSecurityRuntime runtime = manualRuntime(bootstrap, polling)) {
            XdsEndpoint endpoint = endpoint(runtime, cluster(common(PRINCIPAL)));
            URL url = URL.valueOf("tri://127.0.0.1:17070/SecurityTest")
                    .setScopeModel(framework.getApplicationModels().get(0))
                    .putAttribute(XdsEndpoint.ATTRIBUTE, endpoint);
            AtomicReference<URL> recovered = new AtomicReference<>();
            CountDownLatch ready = new CountDownLatch(1);
            try (AutoCloseable watch = runtime.watchCertificates(() -> {
                recovered.set(NativeTlsAdapter.decorate(url));
                ready.countDown();
            })) {
                assertTimeoutPreemptively(
                        Duration.ofMillis(250),
                        () -> assertThrows(IllegalStateException.class, endpoint::getCertificate));
                Future<?> firstRead = executor.submit(() -> {
                    try (MockedStatic<Files> ignored = mockStatic(Files.class, invocation -> {
                        if (invocation.getMethod().getName().equals("newInputStream")) {
                            reading.countDown();
                            assertTrue(release.await(10, TimeUnit.SECONDS));
                        }
                        return invocation.callRealMethod();
                    })) {
                        polling.get().run();
                    }
                });
                assertTrue(reading.await(5, TimeUnit.SECONDS));
                // This is the decoration invoked by PointToPointMetadataFetcher before its RPC budget.
                List<Future<IllegalStateException>> attempts = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    attempts.add(executor.submit(
                            () -> assertThrows(IllegalStateException.class, () -> NativeTlsAdapter.decorate(url))));
                }
                for (Future<IllegalStateException> attempt : attempts) {
                    assertNotNull(attempt.get(1, TimeUnit.SECONDS));
                }
                assertFalse(firstRead.isDone(), "All four metadata workers must finish before certificate IO");
                assertEquals(0, runtime.getEpoch());
                assertNull(recovered.get());
                release.countDown();
                firstRead.get(5, TimeUnit.SECONDS);
                assertTrue(ready.await(1, TimeUnit.SECONDS));
                assertTrue(runtime.getEpoch() > 0);
                NativeCertificate certificate = endpoint.getCertificate();
                assertTrue(certificate.isTlsEnabled());
                assertSame(certificate, recovered.get().getAttribute(NativeTlsAdapter.CERTIFICATE_ATTRIBUTE));
                assertSame(
                        certificate,
                        NativeTlsAdapter.decorate(url).getAttribute(NativeTlsAdapter.CERTIFICATE_ATTRIBUTE));
            }
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            framework.destroy();
        }
    }

    @Test
    void blockedFirstReadDoesNotBlockCloseInspectOrInboundDeadlineAndCannotPublishLate() throws Exception {
        Authority root = new Authority();
        writeIdentity(root.identity(PRINCIPAL), root);
        BootstrapInfo bootstrap = bootstrap();
        TlsPolicy policy = TlsPolicy.client(cluster(common(PRINCIPAL)), bootstrap);
        AtomicReference<Runnable> polling = new AtomicReference<>();
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (XdsSecurityRuntime runtime = manualRuntime(bootstrap, polling)) {
            AtomicInteger notifications = new AtomicInteger();
            runtime.watchCertificates(notifications::incrementAndGet);
            assertThrows(IllegalStateException.class, () -> runtime.currentCertificate(policy));
            CertificateFiles files = registeredFiles(runtime, "default");
            Future<?> firstRead = executor.submit(() -> {
                try (MockedStatic<Files> ignored = mockStatic(Files.class, invocation -> {
                    if (invocation.getMethod().getName().equals("newInputStream")) {
                        reading.countDown();
                        assertTrue(release.await(10, TimeUnit.SECONDS));
                    }
                    return invocation.callRealMethod();
                })) {
                    polling.get().run();
                }
            });
            assertTrue(reading.await(5, TimeUnit.SECONDS));
            Future<?> outbound =
                    executor.submit(() -> assertThrows(IllegalStateException.class, () -> runtime.certificate(policy)));
            assertTimeoutPreemptively(Duration.ofMillis(250), () -> {
                assertEquals(
                        Status.State.NOT_LOADED,
                        runtime.inspectCertificateProviders().get("default").getState());
                assertEquals(Status.State.NOT_LOADED, files.inspect().getState());
                assertFalse(runtime.credentialsReady(policy));
                assertThrows(IllegalStateException.class, () -> runtime.currentCertificate(policy));
            });
            assertFalse(firstRead.isDone());
            assertTimeoutPreemptively(Duration.ofMillis(250), runtime::close);
            outbound.get(1, TimeUnit.SECONDS);
            assertTrue(runtime.inspectCertificateProviders().isEmpty());
            assertEquals(0, registeredSlots(runtime).size());
            assertEquals(0, runtime.getEpoch());
            assertFalse(firstRead.isDone(), "Close must not depend on first IO completing");
            release.countDown();
            firstRead.get(5, TimeUnit.SECONDS);
            assertEquals(0, registeredSlots(runtime).size());
            assertEquals(Status.State.NOT_LOADED, files.inspect().getState());
            assertThrows(IllegalStateException.class, files::current);
            assertThrows(IllegalStateException.class, () -> runtime.currentCertificate(policy));
            assertThrows(IllegalStateException.class, () -> runtime.watchCertificates(() -> {}));
            assertEquals(0, runtime.getEpoch());
            assertEquals(0, notifications.get());
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private XdsSecurityRuntime manualRuntime(BootstrapInfo bootstrap, AtomicReference<Runnable> polling) {
        ScheduledExecutorService monitor = mock(ScheduledExecutorService.class);
        doAnswer(invocation -> {
                    polling.set(invocation.getArgument(0));
                    return null;
                })
                .when(monitor)
                .scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
        return new XdsSecurityRuntime(bootstrap, mock(XdsClient.class), monitor);
    }

    private static Map<?, ?> registeredSlots(XdsSecurityRuntime runtime) throws Exception {
        Field providers = XdsSecurityRuntime.class.getDeclaredField("providers");
        providers.setAccessible(true);
        return (Map<?, ?>) providers.get(runtime);
    }

    private static CertificateFiles registeredFiles(XdsSecurityRuntime runtime, String name) throws Exception {
        Object slot = registeredSlots(runtime).get(name);
        Field files = slot.getClass().getDeclaredField("files");
        files.setAccessible(true);
        return (CertificateFiles) files.get(slot);
    }

    private static void pollNow(XdsSecurityRuntime runtime, AtomicReference<Runnable> polling) throws Exception {
        for (Object slot : registeredSlots(runtime).values()) {
            Field nextPoll = slot.getClass().getDeclaredField("nextPoll");
            nextPoll.setAccessible(true);
            nextPoll.setLong(slot, System.nanoTime());
        }
        polling.get().run();
    }

    @Test
    void expiredAcceptedIdentityRemainsObservableButCannotBeUsed() throws Exception {
        Authority ca = new Authority();
        long now = System.currentTimeMillis();
        Identity identity = ca.identity(PRINCIPAL, now - 60_000, now + 5000);
        writeIdentity(identity, ca);
        CertificateFiles files =
                new CertificateFiles(bootstrap().getCertificateProviders().get("default"));
        assertTrue(files.refresh());
        Status ready = files.inspect();
        assertFalse(refreshWhileInspecting(files, during -> {
            assertEquals(Status.State.READY, during.getState());
            Status expired = assertTimeoutPreemptively(Duration.ofSeconds(6), () -> {
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                while (System.currentTimeMillis()
                                <= identity.certificate.getNotAfter().getTime()
                        && System.nanoTime() < limit) {
                    Thread.sleep(20);
                }
                return assertTimeoutPreemptively(Duration.ofMillis(250), files::inspect);
            });
            assertEquals(Status.State.EXPIRED, expired.getState());
            assertTrue(expired.getObservedAtMillis() > expired.getIdentityNotAfterMillis());
            assertEquals(ready.getIdentityNotBeforeMillis(), expired.getIdentityNotBeforeMillis());
            assertEquals(ready.getIdentityNotAfterMillis(), expired.getIdentityNotAfterMillis());
            assertEquals(ready.getLastSuccessfulRefreshMillis(), expired.getLastSuccessfulRefreshMillis());
            assertNull(expired.getLastRefreshError());
            assertThrows(IllegalStateException.class, files::current);
        }));
        Status unavailable = files.inspect();
        assertEquals(Status.State.UNAVAILABLE, unavailable.getState());
        assertEquals("CertificateExpiredException", unavailable.getLastRefreshError());
        assertEquals(ready.getIdentityNotBeforeMillis(), unavailable.getIdentityNotBeforeMillis());
        assertEquals(ready.getIdentityNotAfterMillis(), unavailable.getIdentityNotAfterMillis());
        assertEquals(ready.getLastSuccessfulRefreshMillis(), unavailable.getLastSuccessfulRefreshMillis());
        assertThrows(IllegalStateException.class, files::current);
        assertEquals(Status.State.READY, ready.getState());
        writeIdentity(ca.identity(PRINCIPAL), ca);
        assertTrue(files.refresh());
        assertEquals(Status.State.READY, files.inspect().getState());
        assertNull(files.inspect().getLastRefreshError());
    }

    @Test
    void rejectsConflictingProvidersAndUnknownSecurityRestrictions() throws Exception {
        BootstrapInfo bootstrap = bootstrap();
        CommonTlsContext common = common(PRINCIPAL);
        assertTrue(TlsPolicy.client(cluster(common), bootstrap).isTls());
        CommonTlsContext conflicting = common.toBuilder()
                .setTlsCertificateCertificateProviderInstance(CommonTlsContext.CertificateProviderInstance.newBuilder()
                        .setInstanceName("other")
                        .setCertificateName("default"))
                .build();
        assertThrows(IllegalArgumentException.class, () -> TlsPolicy.client(cluster(conflicting), bootstrap));
        CommonTlsContext mismatchedRoot = common.toBuilder()
                .setCombinedValidationContext(common.getCombinedValidationContext().toBuilder()
                        .setValidationContextCertificateProviderInstance(
                                CommonTlsContext.CertificateProviderInstance.newBuilder()
                                        .setInstanceName("default")
                                        .setCertificateName("different")))
                .build();
        assertThrows(IllegalArgumentException.class, () -> TlsPolicy.client(cluster(mismatchedRoot), bootstrap));
        CommonTlsContext unknown = common.toBuilder()
                .setUnknownFields(UnknownFieldSet.newBuilder()
                        .addField(
                                10000,
                                UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                        .build())
                .build();
        assertThrows(IllegalArgumentException.class, () -> TlsPolicy.client(cluster(unknown), bootstrap));
        CertificateValidationContext unsupported =
                common.getCombinedValidationContext().getDefaultValidationContext().toBuilder()
                        .setRequireSignedCertificateTimestamp(BoolValue.of(true))
                        .build();
        CommonTlsContext ct = common.toBuilder()
                .setCombinedValidationContext(
                        common.getCombinedValidationContext().toBuilder().setDefaultValidationContext(unsupported))
                .build();
        assertThrows(IllegalArgumentException.class, () -> TlsPolicy.client(cluster(ct), bootstrap));
    }

    @Test
    void realMutualTlsHandshakeRejectsWrongSanAndMissingClientIdentity() throws Exception {
        Authority ca = new Authority();
        Identity identity = ca.identity(PRINCIPAL);
        writeIdentity(identity, ca);
        BootstrapInfo bootstrap = bootstrap();
        FilterChain inbound = FilterChain.newBuilder()
                .setTransportSocket(TransportSocket.newBuilder()
                        .setName("envoy.transport_sockets.tls")
                        .setTypedConfig(Any.pack(DownstreamTlsContext.newBuilder()
                                .setCommonTlsContext(common(PRINCIPAL))
                                .setRequireClientCertificate(BoolValue.of(true))
                                .build())))
                .build();
        try (XdsRuntimePool.Lease lease = XdsRuntimePool.acquire(bootstrap)) {
            NativeCertificate server = lease.getSecurity().certificate(TlsPolicy.server(inbound, bootstrap));
            NativeCertificate client =
                    lease.getSecurity().certificate(TlsPolicy.client(cluster(common(PRINCIPAL)), bootstrap));
            SslContext serverContext = SslContexts.buildServerSslContext(server);
            assertTrue(handshake(serverContext, client, true));
            NativeCertificate wrong =
                    lease.getSecurity().certificate(TlsPolicy.client(cluster(common("spiffe://wrong")), bootstrap));
            assertFalse(handshake(serverContext, wrong, true));
            assertFalse(handshake(serverContext, client, false));
        }
        assertEquals(0, XdsRuntimePool.activeRuntimeCount());
    }

    @Test
    void agentIntermediateChainWithAppendedRootsBuildsNativeTls() throws Exception {
        Authority root = new Authority();
        Authority other = new Authority();
        Authority intermediate = new Authority(root);
        Identity identity = intermediate.identity(PRINCIPAL);
        byte[] roots = concatenate(pem(root.certificate), pem(other.certificate));
        Files.write(
                directory.resolve("cert.pem"),
                concatenate(
                        pem(identity.certificate),
                        pem(intermediate.certificate),
                        pem(root.certificate),
                        pem(root.certificate),
                        pem(other.certificate)));
        Files.write(directory.resolve("key.pem"), pem(identity.keys.getPrivate()));
        Files.write(directory.resolve("root.pem"), roots);
        BootstrapInfo bootstrap = bootstrap();
        FilterChain inbound = FilterChain.newBuilder()
                .setTransportSocket(TransportSocket.newBuilder()
                        .setName("envoy.transport_sockets.tls")
                        .setTypedConfig(Any.pack(DownstreamTlsContext.newBuilder()
                                .setCommonTlsContext(common(PRINCIPAL))
                                .setRequireClientCertificate(BoolValue.of(true))
                                .build())))
                .build();
        try (XdsRuntimePool.Lease lease = XdsRuntimePool.acquire(bootstrap)) {
            NativeCertificate server = lease.getSecurity().certificate(TlsPolicy.server(inbound, bootstrap));
            NativeCertificate client =
                    lease.getSecurity().certificate(TlsPolicy.client(cluster(common(PRINCIPAL)), bootstrap));
            assertTrue(handshake(SslContexts.buildServerSslContext(server), client, true));
            assertArrayEquals(roots, client.getTrustCert());
            NativeCertificate wrongSan =
                    lease.getSecurity().certificate(TlsPolicy.client(cluster(common("spiffe://wrong")), bootstrap));
            assertFalse(handshake(SslContexts.buildServerSslContext(server), wrongSan, true));
            assertThrows(CertificateException.class, () -> new XdsTrustManager(
                            pem(other.certificate), validation(PRINCIPAL))
                    .checkServerTrusted(new X509Certificate[] {identity.certificate, intermediate.certificate}, "RSA"));
        }
        assertEquals(0, XdsRuntimePool.activeRuntimeCount());
    }

    @Test
    void appendedUnrelatedWorkloadCertificateIsNotAnIdentityChain() throws Exception {
        Authority root = new Authority();
        Authority other = new Authority();
        Identity identity = root.identity(PRINCIPAL);
        Identity unrelated = other.identity(PRINCIPAL);
        writeIdentity(identity, root);
        Files.write(
                directory.resolve("cert.pem"),
                concatenate(pem(identity.certificate), pem(root.certificate), pem(unrelated.certificate)));
        Files.write(directory.resolve("root.pem"), concatenate(pem(root.certificate), pem(other.certificate)));
        BootstrapInfo bootstrap = bootstrap();
        try (XdsRuntimePool.Lease lease = XdsRuntimePool.acquire(bootstrap)) {
            TlsPolicy policy = TlsPolicy.client(cluster(common(PRINCIPAL)), bootstrap);
            assertFalse(lease.getSecurity().credentialsReady(policy));
            assertThrows(IllegalStateException.class, () -> lease.getSecurity().certificate(policy));
            assertFalse(lease.getSecurity().credentialsReady(policy));
            Status status = lease.getSecurity().inspectCertificateProviders().get("default");
            assertEquals(Status.State.UNAVAILABLE, status.getState());
            assertEquals("IllegalArgumentException", status.getLastRefreshError());
            assertEquals(0, lease.getSecurity().getEpoch());
        }
    }

    @Test
    void retiredRootAppendedToIdentityDoesNotRestoreTrust() throws Exception {
        Authority root = new Authority();
        Authority retired = new Authority();
        Authority intermediate = new Authority(root);
        Identity identity = intermediate.identity(PRINCIPAL);
        writeIdentity(identity, root);
        // ROOTCA can retire A before the next CSR replaces a chain ending in the former A+B bundle.
        Files.write(
                directory.resolve("cert.pem"),
                concatenate(
                        pem(identity.certificate),
                        pem(intermediate.certificate),
                        pem(root.certificate),
                        pem(retired.certificate),
                        pem(root.certificate)));
        BootstrapInfo bootstrap = bootstrap();
        FilterChain inbound = FilterChain.newBuilder()
                .setTransportSocket(TransportSocket.newBuilder()
                        .setName("envoy.transport_sockets.tls")
                        .setTypedConfig(Any.pack(DownstreamTlsContext.newBuilder()
                                .setCommonTlsContext(common(PRINCIPAL))
                                .setRequireClientCertificate(BoolValue.of(true))
                                .build())))
                .build();
        try (XdsRuntimePool.Lease lease = XdsRuntimePool.acquire(bootstrap)) {
            NativeCertificate server = lease.getSecurity().certificate(TlsPolicy.server(inbound, bootstrap));
            NativeCertificate client =
                    lease.getSecurity().certificate(TlsPolicy.client(cluster(common(PRINCIPAL)), bootstrap));
            assertTrue(handshake(SslContexts.buildServerSslContext(server), client, true));
            assertArrayEquals(pem(root.certificate), client.getTrustCert());
            Identity retiredIdentity = retired.identity(PRINCIPAL);
            assertThrows(
                    CertificateException.class, () -> new XdsTrustManager(client.getTrustCert(), validation(PRINCIPAL))
                            .checkClientTrusted(new X509Certificate[] {retiredIdentity.certificate}, "RSA"));
        }
    }

    private static byte[] concatenate(byte[]... certificates) throws Exception {
        StringWriter output = new StringWriter();
        for (byte[] certificate : certificates) output.write(new String(certificate, StandardCharsets.US_ASCII));
        return output.toString().getBytes(StandardCharsets.US_ASCII);
    }

    @Test
    void nativeCertProviderBuildsTlsAndSeparatesPoliciesAtTheSameSocket() throws Exception {
        Authority ca = new Authority();
        writeIdentity(ca.identity(PRINCIPAL), ca);
        FrameworkModel framework = new FrameworkModel();
        framework.newApplication();
        try (XdsRuntimePool.Lease lease = XdsRuntimePool.acquire(bootstrap())) {
            // This test exercises already-loaded credentials; endpoint decoration no longer waits for IO.
            lease.getSecurity()
                    .certificate(TlsPolicy.client(
                            cluster(common(PRINCIPAL)), lease.getSecurity().getBootstrap()));
            URL first = clientUrl(lease, cluster(common(PRINCIPAL)), framework);
            URL other = clientUrl(lease, cluster(common("spiffe://different-policy")), framework);
            assertTrue(framework.getExtensionLoader(CertProvider.class).hasExtension("xds"));
            assertTrue(framework
                    .getExtensionLoader(CertProvider.class)
                    .getExtension("xds")
                    .isSupport(first));
            assertNotNull(SslContexts.buildClientSslContext(first));
            assertNotNull(SslContexts.buildClientSslContext(other));
            assertEquals(first.getAddress(), other.getAddress());
            assertNotEquals(first.getAttribute("connection.identity"), other.getAttribute("connection.identity"));
            assertEquals("echo.test.svc.cluster.local", first.getAttribute("ssl.server-name"));
            CertManager manager = framework.getBeanFactory().getBean(CertManager.class);
            assertSame(NativeTlsAdapter.endpoint(first).getCertificate(), manager.getConsumerConnectionConfig(first));
            URL plaintext = clientUrl(
                    lease,
                    cluster(common(PRINCIPAL)).toBuilder()
                            .clearTransportSocket()
                            .build(),
                    framework);
            assertNull(SslContexts.buildClientSslContext(plaintext));
            assertFalse(manager.getConsumerConnectionConfig(plaintext).isTlsEnabled());
        } finally {
            framework.destroy();
        }
    }

    @Test
    void sharedRuntimeNotifiesOnlyAfterAValidCertificateRotation() throws Exception {
        Authority ca = new Authority();
        Identity first = ca.identity(PRINCIPAL);
        Identity next = ca.identity(PRINCIPAL);
        writeIdentity(first, ca);
        BootstrapInfo bootstrap = bootstrap();
        try (XdsRuntimePool.Lease owner = XdsRuntimePool.acquire(bootstrap);
                XdsRuntimePool.Lease secondOwner = XdsRuntimePool.acquire(bootstrap)) {
            assertSame(owner.getSecurity(), secondOwner.getSecurity());
            assertEquals(1, XdsRuntimePool.activeRuntimeCount());
            TlsPolicy policy = TlsPolicy.client(cluster(common(PRINCIPAL)), bootstrap);
            NativeCertificate old = owner.getSecurity().certificate(policy);
            CountDownLatch rotated = new CountDownLatch(1);
            try (AutoCloseable watch = owner.getSecurity().watchCertificates(rotated::countDown)) {
                long epoch = owner.getSecurity().getEpoch();
                Files.write(directory.resolve("cert.pem"), pem(next.certificate));
                assertFalse(rotated.await(300, TimeUnit.MILLISECONDS));
                assertEquals(epoch, owner.getSecurity().getEpoch());
                Files.write(directory.resolve("key.pem"), pem(next.keys.getPrivate()));
                assertTrue(rotated.await(5, TimeUnit.SECONDS));
                assertTrue(owner.getSecurity().getEpoch() > epoch);
                assertNotEquals(
                        old.getVersion(),
                        secondOwner.getSecurity().certificate(policy).getVersion());
                old.checkValidity();
            }
        }
        assertEquals(0, XdsRuntimePool.activeRuntimeCount());
    }

    @Test
    void independentRootRolloverSupportsOverlapAndRejectsRetiredPeers() throws Exception {
        Authority oldAuthority = new Authority();
        Authority newAuthority = new Authority();
        Identity oldIdentity = oldAuthority.identity(PRINCIPAL);
        Identity newIdentity = newAuthority.identity(PRINCIPAL);
        writeIdentity(oldIdentity, oldAuthority);
        BootstrapInfo bootstrap = bootstrap();
        FilterChain inbound = FilterChain.newBuilder()
                .setTransportSocket(TransportSocket.newBuilder()
                        .setName("envoy.transport_sockets.tls")
                        .setTypedConfig(Any.pack(DownstreamTlsContext.newBuilder()
                                .setCommonTlsContext(common(PRINCIPAL))
                                .setRequireClientCertificate(BoolValue.of(true))
                                .build())))
                .build();
        try (XdsRuntimePool.Lease lease = XdsRuntimePool.acquire(bootstrap)) {
            TlsPolicy clientPolicy = TlsPolicy.client(cluster(common(PRINCIPAL)), bootstrap);
            TlsPolicy serverPolicy = TlsPolicy.server(inbound, bootstrap);
            NativeCertificate initialClient = lease.getSecurity().certificate(clientPolicy);
            assertTrue(handshake(
                    SslContexts.buildServerSslContext(lease.getSecurity().certificate(serverPolicy)),
                    initialClient,
                    true));

            // Roots alone change first. The identity remains A while both independent CAs are trusted.
            long epoch = lease.getSecurity().getEpoch();
            byte[] overlap = (new String(pem(oldAuthority.certificate), StandardCharsets.US_ASCII)
                            + new String(pem(newAuthority.certificate), StandardCharsets.US_ASCII))
                    .getBytes(StandardCharsets.US_ASCII);
            Files.write(directory.resolve("root.pem"), overlap);
            awaitEpoch(lease, epoch);
            NativeCertificate overlapClient = lease.getSecurity().certificate(clientPolicy);
            NativeCertificate overlapServer = lease.getSecurity().certificate(serverPolicy);
            assertArrayEquals(initialClient.getKeyCertChain(), overlapClient.getKeyCertChain());
            assertFalse(initialClient.getVersion().equals(overlapClient.getVersion()));
            assertTrue(handshake(SslContexts.buildServerSslContext(overlapServer), overlapClient, true));

            // Issue B's identity while A+B remain trusted: both directions of mixed A/B mTLS must work.
            epoch = lease.getSecurity().getEpoch();
            Files.write(directory.resolve("cert.pem"), pem(newIdentity.certificate));
            Files.write(directory.resolve("key.pem"), pem(newIdentity.keys.getPrivate()));
            awaitEpoch(lease, epoch);
            NativeCertificate newClient = lease.getSecurity().certificate(clientPolicy);
            NativeCertificate newServer = lease.getSecurity().certificate(serverPolicy);
            assertTrue(handshake(SslContexts.buildServerSslContext(overlapServer), newClient, true));
            assertTrue(handshake(SslContexts.buildServerSslContext(newServer), overlapClient, true));
            assertFalse(handshake(SslContexts.buildServerSslContext(newServer), initialClient, true));

            // Retire A without changing B's identity. New contexts must reject either old peer role.
            epoch = lease.getSecurity().getEpoch();
            Files.write(directory.resolve("root.pem"), pem(newAuthority.certificate));
            awaitEpoch(lease, epoch);
            NativeCertificate finalClient = lease.getSecurity().certificate(clientPolicy);
            NativeCertificate finalServer = lease.getSecurity().certificate(serverPolicy);
            assertArrayEquals(newClient.getKeyCertChain(), finalClient.getKeyCertChain());
            assertFalse(newClient.getVersion().equals(finalClient.getVersion()));
            assertTrue(handshake(SslContexts.buildServerSslContext(finalServer), finalClient, true));
            assertFalse(handshake(SslContexts.buildServerSslContext(finalServer), overlapClient, true));
            assertFalse(handshake(SslContexts.buildServerSslContext(overlapServer), finalClient, true));
            NativeCertificate wrongSan =
                    lease.getSecurity().certificate(TlsPolicy.client(cluster(common("spiffe://wrong")), bootstrap));
            assertFalse(handshake(SslContexts.buildServerSslContext(finalServer), wrongSan, true));
        }
        assertEquals(0, XdsRuntimePool.activeRuntimeCount());
    }

    private static void awaitEpoch(XdsRuntimePool.Lease lease, long previous) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (lease.getSecurity().getEpoch() <= previous && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(lease.getSecurity().getEpoch() > previous, "Certificate update did not notify the shared runtime");
    }

    @Test
    void missingAgentFilesRecoverWithoutWaitingForTheNormalRefreshInterval() throws Exception {
        Authority ca = new Authority();
        BootstrapInfo bootstrap = bootstrap("900s");
        try (XdsRuntimePool.Lease lease = XdsRuntimePool.acquire(bootstrap)) {
            XdsEndpoint endpoint = endpoint(lease.getSecurity(), cluster(common(PRINCIPAL)));
            assertTimeoutPreemptively(
                    Duration.ofMillis(250), () -> assertThrows(IllegalStateException.class, endpoint::getCertificate));
            // Complete an actual failed initial read, then prove the 900-second interval cannot stall recovery.
            assertThrows(IllegalStateException.class, () -> lease.getSecurity()
                    .certificate(TlsPolicy.client(endpoint.getCluster(), bootstrap)));
            CountDownLatch ready = new CountDownLatch(1);
            try (AutoCloseable watch = lease.getSecurity().watchCertificates(ready::countDown)) {
                writeIdentity(ca.identity(PRINCIPAL), ca);
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                assertTrue(endpoint.getCertificate().isTlsEnabled());
                assertSame(endpoint.getCertificate(), endpoint.getCertificate());
            }
        }
    }

    private static XdsEndpoint endpoint(XdsSecurityRuntime security, Cluster cluster) {
        Snapshot snapshot = mock(Snapshot.class);
        when(snapshot.getClusters()).thenReturn(Collections.singletonMap(cluster.getName(), cluster));
        when(snapshot.getTarget()).thenReturn(new DiscoveryTarget("echo.test.svc.cluster.local", 7070, "tri"));
        LbEndpoint lb = LbEndpoint.newBuilder()
                .setEndpoint(Endpoint.newBuilder()
                        .setAddress(Address.newBuilder()
                                .setSocketAddress(SocketAddress.newBuilder()
                                        .setAddress("127.0.0.1")
                                        .setPortValue(17070))))
                .build();
        return new XdsEndpoint(snapshot, cluster, LocalityLbEndpoints.getDefaultInstance(), lb, security);
    }

    private static URL clientUrl(XdsRuntimePool.Lease lease, Cluster cluster, FrameworkModel framework) {
        XdsEndpoint endpoint = endpoint(lease.getSecurity(), cluster);
        URL url = URL.valueOf("tri://127.0.0.1:17070/SecurityTest")
                .setScopeModel(framework.getApplicationModels().get(0));
        url = url.putAttribute(XdsEndpoint.ATTRIBUTE, endpoint);
        return NativeTlsAdapter.decorate(url);
    }

    private static SslContext nativeClientContext(NativeCertificate certificate) throws Exception {
        return SslContextBuilder.forClient()
                .keyManager(
                        new ByteArrayInputStream(certificate.getKeyCertChain()),
                        new ByteArrayInputStream(certificate.getPrivateKey()))
                .trustManager(certificate.getTrustManagerFactory())
                .build();
    }

    private static boolean handshake(SslContext server, NativeCertificate client, boolean identity) throws Exception {
        SslContextBuilder builder = SslContextBuilder.forClient()
                .protocols("TLSv1.2")
                .trustManager(client.getTrustManagerFactory())
                .applicationProtocolConfig(new ApplicationProtocolConfig(
                        ApplicationProtocolConfig.Protocol.ALPN,
                        ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                        ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                        "h2"));
        if (identity) {
            builder.keyManager(
                    new ByteArrayInputStream(client.getKeyCertChain()),
                    new ByteArrayInputStream(client.getPrivateKey()));
        }
        SslContext context = builder.build();
        EventLoopGroup group = new NioEventLoopGroup(2);
        Channel listener = null;
        Channel connection = null;
        try {
            listener = new ServerBootstrap()
                    .group(group)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            channel.pipeline().addLast(server.newHandler(channel.alloc()));
                        }
                    })
                    .bind("127.0.0.1", 0)
                    .sync()
                    .channel();
            connection = new Bootstrap()
                    .group(group)
                    .channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            channel.pipeline().addLast(context.newHandler(channel.alloc()));
                        }
                    })
                    .connect((InetSocketAddress) listener.localAddress())
                    .sync()
                    .channel();
            SslHandler handler = connection.pipeline().get(SslHandler.class);
            assertTrue(handler.handshakeFuture().await(5, TimeUnit.SECONDS));
            if (handler.handshakeFuture().isSuccess()) {
                assertEquals("h2", handler.applicationProtocol());
            }
            return handler.handshakeFuture().isSuccess();
        } finally {
            if (connection != null) {
                connection.close().sync();
            }
            if (listener != null) {
                listener.close().sync();
            }
            group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
        }
    }

    private BootstrapInfo bootstrap() throws Exception {
        return bootstrap("0.1s");
    }

    private BootstrapInfo bootstrap(String interval) throws Exception {
        return Bootstrapper.parse(
                "{\"xds_servers\":[{\"server_uri\":\"127.0.0.1:1\",\"channel_creds\":[{\"type\":\"insecure\"}],\"server_features\":[\"xds_v3\"]}],"
                        + "\"node\":{\"id\":\"security-test\"},\"certificate_providers\":{\"default\":{\"plugin_name\":\"file_watcher\",\"config\":{"
                        + "\"certificate_file\":\"" + directory.resolve("cert.pem") + "\",\"private_key_file\":\""
                        + directory.resolve("key.pem")
                        + "\",\"ca_certificate_file\":\"" + directory.resolve("root.pem")
                        + "\",\"refresh_interval\":\"" + interval + "\"}}}}");
    }

    private BootstrapInfo separateProvidersBootstrap() throws Exception {
        return Bootstrapper.parse(
                "{\"xds_servers\":[{\"server_uri\":\"127.0.0.1:1\",\"channel_creds\":[{\"type\":\"insecure\"}],\"server_features\":[\"xds_v3\"]}],"
                        + "\"node\":{\"id\":\"security-test\"},\"certificate_providers\":{\"default\":{\"plugin_name\":\"file_watcher\",\"config\":{"
                        + "\"certificate_file\":\"" + directory.resolve("cert.pem") + "\",\"private_key_file\":\""
                        + directory.resolve("key.pem") + "\",\"refresh_interval\":\"0.1s\"}},"
                        + "\"roots\":{\"plugin_name\":\"file_watcher\",\"config\":{\"ca_certificate_file\":\""
                        + directory.resolve("root.pem") + "\",\"refresh_interval\":\"0.1s\"}}}}");
    }

    private void writeIdentity(Identity identity, Authority ca) throws Exception {
        Files.write(directory.resolve("cert.pem"), pem(identity.certificate));
        Files.write(directory.resolve("key.pem"), pem(identity.keys.getPrivate()));
        Files.write(directory.resolve("root.pem"), pem(ca.certificate));
    }

    private static CertificateValidationContext validation(String principal) {
        return CertificateValidationContext.newBuilder()
                .addMatchSubjectAltNames(StringMatcher.newBuilder().setExact(principal))
                .build();
    }

    static CommonTlsContext common(String principal) {
        CertificateProviderPluginInstance identity = CertificateProviderPluginInstance.newBuilder()
                .setInstanceName("default")
                .setCertificateName("default")
                .build();
        CertificateValidationContext validation = validation(principal).toBuilder()
                .setCaCertificateProviderInstance(CertificateProviderPluginInstance.newBuilder()
                        .setInstanceName("default")
                        .setCertificateName("ROOTCA"))
                .build();
        return CommonTlsContext.newBuilder()
                .setTlsCertificateProviderInstance(identity)
                .setTlsCertificateCertificateProviderInstance(CommonTlsContext.CertificateProviderInstance.newBuilder()
                        .setInstanceName("default")
                        .setCertificateName("default"))
                .setCombinedValidationContext(CommonTlsContext.CombinedCertificateValidationContext.newBuilder()
                        .setDefaultValidationContext(validation)
                        .setValidationContextCertificateProviderInstance(
                                CommonTlsContext.CertificateProviderInstance.newBuilder()
                                        .setInstanceName("default")
                                        .setCertificateName("ROOTCA")))
                .build();
    }

    static Cluster cluster(CommonTlsContext context) {
        return Cluster.newBuilder()
                .setName("outbound|7070||echo.test.svc.cluster.local")
                .setTransportSocket(TransportSocket.newBuilder()
                        .setName("envoy.transport_sockets.tls")
                        .setTypedConfig(Any.pack(UpstreamTlsContext.newBuilder()
                                .setCommonTlsContext(context)
                                .setSni("echo.test.svc.cluster.local")
                                .build())))
                .build();
    }

    static byte[] pem(Object value) throws Exception {
        StringWriter output = new StringWriter();
        try (JcaPEMWriter writer = new JcaPEMWriter(output)) {
            writer.writeObject(value);
        }
        return output.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static KeyPair keyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    static final class Identity {
        final KeyPair keys;
        final X509Certificate certificate;

        Identity(KeyPair keys, X509Certificate certificate) {
            this.keys = keys;
            this.certificate = certificate;
        }
    }

    static final class Authority {
        final KeyPair keys = keyPair();
        final X500Name name = new X500Name("CN=xds-test-root-" + SERIAL.getAndIncrement());
        final X509Certificate certificate;

        Authority() throws Exception {
            this(null);
        }

        Authority(Authority parent) throws Exception {
            JcaX509v3CertificateBuilder builder = builder(parent == null ? name : parent.name, name, keys);
            builder.addExtension(
                    Extension.basicConstraints,
                    true,
                    parent == null ? new BasicConstraints(true) : new BasicConstraints(0));
            builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
            certificate = parent == null ? sign(builder) : parent.sign(builder);
        }

        Identity identity(String principal) throws Exception {
            long now = System.currentTimeMillis();
            return identity(principal, now - 60_000, now + 3_600_000);
        }

        Identity identity(String principal, long notBefore, long notAfter) throws Exception {
            KeyPair leaf = keyPair();
            JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                    name,
                    BigInteger.valueOf(SERIAL.getAndIncrement()),
                    new Date(notBefore),
                    new Date(notAfter),
                    new X500Name("CN=xds-test-workload"),
                    leaf.getPublic());
            builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
            builder.addExtension(
                    Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
            builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(new KeyPurposeId[] {
                KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth
            }));
            builder.addExtension(
                    Extension.subjectAlternativeName,
                    false,
                    new GeneralNames(new GeneralName(GeneralName.uniformResourceIdentifier, principal)));
            return new Identity(leaf, sign(builder));
        }

        private X509Certificate sign(JcaX509v3CertificateBuilder builder) throws Exception {
            return new JcaX509CertificateConverter()
                    .getCertificate(
                            builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(keys.getPrivate())));
        }

        private static JcaX509v3CertificateBuilder builder(X500Name issuer, X500Name subject, KeyPair pair) {
            long now = System.currentTimeMillis();
            return new JcaX509v3CertificateBuilder(
                    issuer,
                    BigInteger.valueOf(SERIAL.getAndIncrement()),
                    new Date(now - 60_000),
                    new Date(now + 3_600_000),
                    subject,
                    pair.getPublic());
        }
    }
}

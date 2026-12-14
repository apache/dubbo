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
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.MetadataReportConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.metadata.MappingChangedEvent;
import org.apache.dubbo.metadata.MappingListener;
import org.apache.dubbo.metadata.MetadataInfo;
import org.apache.dubbo.metadata.report.MetadataReport;
import org.apache.dubbo.metadata.report.MetadataReportFactory;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.xds.workload.v2.ApplicationNames;
import org.apache.dubbo.xds.workload.v2.Binding;
import org.apache.dubbo.xds.workload.v2.SyncRequest;
import org.apache.dubbo.xds.workload.v2.SyncResponse;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.google.protobuf.ListValue;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ManagedWorkloadTest {
    private static final URL SERVICE = URL.valueOf("tri://localhost:50051/demo.Inventory");
    private static final Struct LEGACY_EMPTY = Struct.newBuilder()
            .putFields(
                    "bindings",
                    Value.newBuilder()
                            .setListValue(ListValue.getDefaultInstance())
                            .build())
            .build();
    private static final SyncResponse EMPTY =
            SyncResponse.newBuilder().setComplete(true).build();

    public static class TestReportFactory implements MetadataReportFactory {
        @Override
        public MetadataReport getMetadataReport(URL url) {
            return null;
        }
    }

    @Test
    void manualOptInRequiresTheSelectedMetadataAdapter() {
        FrameworkModel framework = new FrameworkModel();
        try {
            for (String backend : Arrays.asList("nacos", "zookeeper")) {
                for (boolean manual : new boolean[] {false, true}) {
                    ApplicationModel app = framework.newApplication();
                    app.getApplicationConfigManager().setApplication(new ApplicationConfig(app, "orders"));
                    TestWorkloadAgent.install(app, "unused", declaration -> LEGACY_EMPTY);
                    String address = backend + "://backend:2181";
                    if (manual) {
                        app.getApplicationConfigManager().addMetadataReport(new MetadataReportConfig(app, address));
                    } else {
                        app.modelEnvironment()
                                .getAppConfiguration()
                                .addProperty("dubbo.xds.managed.report.address", address);
                    }
                    app.modelEnvironment()
                            .getAppConfiguration()
                            .addProperty("dubbo.xds.managed.metadata-center", "true");
                    assertFalse(
                            app.getExtensionLoader(MetadataReportFactory.class).hasExtension(backend));
                    IllegalStateException error =
                            assertThrows(IllegalStateException.class, () -> new ManagedDeployment().onInitialize(app));
                    assertTrue(error.getMessage().contains("dubbo-metadata-report-" + backend), error::getMessage);
                }
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void rejectsIncompleteSnapshots() {
        try (ManagedWorkload workload =
                new ManagedWorkload("inventory", 50051, ignored -> SyncResponse.getDefaultInstance())) {
            assertThrows(IllegalArgumentException.class, () -> workload.declare(SERVICE, 50051));
        }
    }

    @Test
    void injectsOptionalReportWithoutOverwritingExplicitSettings() {
        FrameworkModel framework = new FrameworkModel();
        try {
            for (String backend : Arrays.asList("nacos", "zookeeper")) {
                for (String mode : Arrays.asList("missing", "auto", "explicit", "disabled")) {
                    ApplicationModel app = framework.newApplication();
                    app.getApplicationConfigManager().setApplication(new ApplicationConfig(app, "orders"));
                    TestWorkloadAgent.install(app, "unused", declaration -> LEGACY_EMPTY);
                    String prefix = "dubbo.xds.managed.report.";
                    String address = backend + "://backend.example:8848";
                    app.modelEnvironment().getAppConfiguration().addProperty(prefix + "address", address);
                    app.modelEnvironment().getAppConfiguration().addProperty(prefix + "username", "app");
                    app.modelEnvironment().getAppConfiguration().addProperty(prefix + "password", "p@ss#1");
                    app.modelEnvironment().getAppConfiguration().addProperty(prefix + "namespace", "tenant");
                    if (mode.equals("missing")
                            && app.getExtensionLoader(MetadataReportFactory.class)
                                    .hasExtension(backend)) continue;
                    if (!mode.equals("missing")
                            && !app.getExtensionLoader(MetadataReportFactory.class)
                                    .hasExtension(backend))
                        app.getExtensionLoader(MetadataReportFactory.class)
                                .addExtension(backend, TestReportFactory.class);
                    if (mode.equals("disabled"))
                        app.modelEnvironment()
                                .getAppConfiguration()
                                .addProperty("dubbo.xds.managed.metadata-center", "false");
                    if (mode.equals("explicit"))
                        app.getApplicationConfigManager()
                                .addMetadataReport(new MetadataReportConfig(app, "nacos://manual:8848"));
                    ManagedDeployment deployment = new ManagedDeployment();
                    deployment.onInitialize(app);
                    assertNotNull(ManagedWorkload.get(app));
                    if (mode.equals("disabled") || mode.equals("missing")) {
                        assertTrue(app.getApplicationConfigManager()
                                .getMetadataConfigs()
                                .isEmpty());
                    } else {
                        assertEquals(
                                1,
                                app.getApplicationConfigManager()
                                        .getMetadataConfigs()
                                        .size());
                        MetadataReportConfig report = app.getApplicationConfigManager()
                                .getMetadataConfigs()
                                .iterator()
                                .next();
                        if (mode.equals("explicit")) {
                            assertEquals("nacos://manual:8848", report.getAddress());
                            assertNull(report.getPassword());
                        } else {
                            URL url = report.toUrl();
                            assertEquals(address, report.getAddress());
                            assertEquals("app", url.getUsername());
                            assertEquals("p@ss#1", url.getPassword());
                            assertEquals(backend.equals("nacos") ? "tenant" : null, url.getParameter("namespace"));
                            assertFalse(url.getParameter("check", true));
                            assertTrue(report.getReportMetadata());
                        }
                    }
                    deployment.onStopping(app);
                }
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void defaultsApplicationIdentityOnlyWhenTheApplicationHasNoName() {
        FrameworkModel framework = new FrameworkModel();
        try {
            for (String mode : Arrays.asList("absent", "empty", "partial", "property", "programmatic")) {
                ApplicationModel app = framework.newApplication();
                TestWorkloadAgent.install(app, "unused", declaration -> LEGACY_EMPTY);
                app.modelEnvironment().getAppConfiguration().addProperty("dubbo.xds.managed.application", "inventory");
                if (mode.equals("property")) {
                    app.modelEnvironment().getAppConfiguration().addProperty("dubbo.application.name", "custom");
                } else if (mode.equals("partial")) {
                    app.modelEnvironment().getAppConfiguration().addProperty("dubbo.application.owner", "team");
                } else if (!mode.equals("absent")) {
                    app.getApplicationConfigManager()
                            .setApplication(new ApplicationConfig(app, mode.equals("empty") ? null : "custom"));
                }
                ManagedDeployment deployment = new ManagedDeployment();
                deployment.onInitialize(app);
                assertEquals(
                        mode.equals("property") || mode.equals("programmatic") ? "custom" : "inventory",
                        app.getApplicationName());
                assertNotNull(ManagedWorkload.get(app));
                deployment.onStopping(app);
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void portOnlyDefaultsToTripleWithoutReplacingExplicitProtocols() {
        FrameworkModel framework = new FrameworkModel();
        ManagedDeployment deployment = new ManagedDeployment();
        try {
            for (boolean explicit : new boolean[] {false, true}) {
                ApplicationModel app = framework.newApplication();
                app.getApplicationConfigManager().setApplication(new ApplicationConfig(app, "orders"));
                TestWorkloadAgent.install(app, "unused", declaration -> LEGACY_EMPTY);
                app.modelEnvironment().getAppConfiguration().addProperty("dubbo.protocol.port", "50052");
                if (explicit) {
                    app.modelEnvironment().getAppConfiguration().addProperty("dubbo.protocol.name", "dubbo");
                }
                deployment.onInitialize(app);
                ProtocolConfig protocol = app.getApplicationConfigManager()
                        .getProtocols()
                        .iterator()
                        .next();
                assertEquals(explicit ? "dubbo" : "tri", protocol.getName());
                assertEquals(50052, protocol.getPort());
                if (explicit) assertNull(ManagedWorkload.get(app));
                else assertNotNull(ManagedWorkload.get(app));
                deployment.onStopping(app);
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void stripsReservedReceiptAndNeverReusesAnEarlierHit() {
        String hit = "83162881-a95c-42d1-9129-abb12aaaab26:31";
        WorkloadReport.Counts counts = new WorkloadReport.Counts();
        AppResponse response = new AppResponse("hello");
        response.setAttachment(WorkloadReport.RECEIPT, hit);
        response.setAttachment("trace", "kept");
        counts.finishAttempt(System.nanoTime(), null, response);
        assertEquals(hit, counts.lastHit());
        assertEquals("kept", response.getAttachment("trace"));
        assertEquals("absent", response.getAttachment(WorkloadReport.RECEIPT, "absent"));
        counts.finishAttempt(System.nanoTime(), null, response);
        assertEquals("", counts.lastHit());
        response.setAttachment(WorkloadReport.RECEIPT, "not a receipt");
        counts.finishAttempt(System.nanoTime(), null, response);
        assertEquals("", counts.lastHit());
        response.setAttachment(WorkloadReport.RECEIPT, hit);
        counts.finishAttempt(System.nanoTime(), new IllegalArgumentException(), response);
        assertEquals("", counts.lastHit());
        assertEquals("absent", response.getAttachment(WorkloadReport.RECEIPT, "absent"));
    }

    @Test
    void withdrawsBeforeWaitingForOutstandingUnaryCalls() throws Exception {
        CountDownLatch withdrawn = new CountDownLatch(1);
        try (ManagedWorkload workload = new ManagedWorkload("inventory", 50051, declaration -> {
            if (declaration.getStopping()) withdrawn.countDown();
            return EMPTY;
        })) {
            assertTrue(workload.tryEnter());
            assertTrue(workload.tryEnter());
            CompletableFuture<Void> drained = CompletableFuture.runAsync(() -> workload.drain(10000));
            assertTrue(withdrawn.await(3, TimeUnit.SECONDS));
            assertFalse(workload.tryEnter());
            workload.leave();
            assertFalse(drained.isDone());
            workload.leave();
            drained.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void drainingIsBoundedWhenCallNeverFinishes() throws Exception {
        try (ManagedWorkload workload = new ManagedWorkload("inventory", 50051, declaration -> EMPTY)) {
            assertTrue(workload.tryEnter());
            CompletableFuture.runAsync(() -> workload.drain(10)).get(3, TimeUnit.SECONDS);
            assertFalse(workload.tryEnter());
            workload.leave();
        }
    }

    @Test
    void renegotiatesAfterRollbackToAnAgentRejectingNewFields() throws Exception {
        CountDownLatch rejected = new CountDownLatch(1);
        LinkedBlockingQueue<SyncRequest> retried = new LinkedBlockingQueue<>();
        try (ManagedWorkload workload = new ManagedWorkload("inventory", 50051, request -> {
            if (!request.getReady()) {
                return EMPTY.toBuilder().setMetadataProtocol("revision-v1").build();
            }
            if (rejected.getCount() != 0 && !request.getMetadataRevision().isEmpty()) {
                rejected.countDown();
                throw Status.INVALID_ARGUMENT.asRuntimeException();
            }
            retried.add(request);
            return EMPTY;
        })) {
            workload.declare(SERVICE, 50051);
            MetadataInfo info = new MetadataInfo("inventory");
            MetadataInfo.ServiceInfo service = new MetadataInfo.ServiceInfo(
                    "demo.Inventory", null, null, "tri", 50051, "demo.Inventory", Collections.emptyMap());
            info.getServices().put(service.getMatchKey(), service);
            info.calAndGetRevision();
            workload.publish(info);
            workload.started();
            assertTrue(rejected.await(3, TimeUnit.SECONDS));
            workload.publish(info);
            SyncRequest retry = retried.poll(3, TimeUnit.SECONDS);
            assertNotNull(retry);
            assertTrue(retry.getMetadataRevision().isEmpty());
            assertFalse(retry.getMappingCandidatesCount() != 0);
            assertEquals(1, retry.getProvidersCount());
        }
    }

    @Test
    void neverSendsRevisionToAnOldAgentAndClearsItOnWithdrawal() throws Exception {
        for (boolean upgraded : new boolean[] {false, true}) {
            LinkedBlockingQueue<SyncRequest> requests = new LinkedBlockingQueue<>();
            try (ManagedWorkload workload = new ManagedWorkload("inventory", 50051, request -> {
                requests.add(request);
                if (!upgraded) return EMPTY;
                return EMPTY.toBuilder().setMetadataProtocol("revision-v1").build();
            })) {
                workload.declare(SERVICE, 50051);
                assertTrue(requests.take().getMetadataRevision().isEmpty());
                MetadataInfo info = new MetadataInfo("inventory");
                MetadataInfo.ServiceInfo service = new MetadataInfo.ServiceInfo(
                        "demo.Inventory", null, null, "tri", 50051, "demo.Inventory", Collections.emptyMap());
                info.getServices().put(service.getMatchKey(), service);
                info.calAndGetRevision();
                workload.publish(info);
                workload.started();
                SyncRequest published;
                do {
                    published = requests.poll(3, TimeUnit.SECONDS);
                    assertNotNull(published);
                } while (!published.getReady());
                assertEquals(upgraded, !published.getMetadataRevision().isEmpty());
                if (upgraded) assertEquals(info.getRevision(), published.getMetadataRevision());
                workload.withdraw();
                SyncRequest withdrawn;
                do {
                    withdrawn = requests.poll(3, TimeUnit.SECONDS);
                    assertNotNull(withdrawn);
                } while (withdrawn.getReady());
                assertTrue(withdrawn.getMetadataRevision().isEmpty());
            }
        }
    }

    @Test
    void watchesDeleteAndRecreateAndFencesLateEvents() throws Exception {
        MetadataReport report = mock(MetadataReport.class);
        LinkedBlockingQueue<MappingListener> callbacks = new LinkedBlockingQueue<>();
        when(report.getServiceAppMapping(eq("demo.Inventory"), any(MappingListener.class), eq(SERVICE)))
                .thenAnswer(call -> {
                    MappingListener listener = call.getArgument(1);
                    listener.onEvent(new MappingChangedEvent("demo.Inventory", Collections.singleton("new")));
                    callbacks.add(listener);
                    return Collections.singleton("old");
                });
        Consumer<Binding> owner = ignored -> {};
        try (MappingCandidates candidates = new MappingCandidates(report, () -> {})) {
            candidates.watch(owner, SERVICE);
            MappingListener first = callbacks.poll(3, TimeUnit.SECONDS);
            assertEquals("new", candidates.snapshot().get("demo.Inventory").getNames(0));
            first.onMappingDeleted("demo.Inventory");
            assertEquals(0, candidates.snapshot().size());
            first.onEvent(new MappingChangedEvent("demo.Inventory", Collections.singleton("recreated")));
            assertEquals(1, candidates.snapshot().size());
            candidates.unwatch(owner);
            candidates.watch(owner, SERVICE);
            MappingListener second = callbacks.poll(3, TimeUnit.SECONDS);
            first.onMappingDeleted("demo.Inventory");
            assertEquals(1, candidates.snapshot().size());
            candidates.unwatch(owner);
            verify(report, timeout(3000)).removeServiceAppMappingListener("demo.Inventory", second);
        }
    }

    @Test
    void deduplicatesReferencesAndDropsCandidatesOnLastUnsubscribe() throws Exception {
        MetadataReport report = mock(MetadataReport.class);
        when(report.getServiceAppMapping(eq("demo.Inventory"), any(MappingListener.class), eq(SERVICE)))
                .thenReturn(new HashSet<>(Arrays.asList("stock", "blue")));
        CountDownLatch available = new CountDownLatch(1);
        Consumer<Binding> first = ignored -> {};
        Consumer<Binding> second = ignored -> {};
        try (MappingCandidates candidates = new MappingCandidates(report, available::countDown)) {
            candidates.watch(first, SERVICE);
            candidates.watch(second, URL.valueOf("tri://localhost:50051/demo.Inventory?group=blue"));
            assertTrue(available.await(3, TimeUnit.SECONDS));
            candidates.unwatch(first);
            ApplicationNames apps = candidates.snapshot().get("demo.Inventory");
            assertEquals("blue", apps.getNames(0));
            assertEquals("stock", apps.getNames(1));
            candidates.unwatch(second);
            assertEquals(0, candidates.snapshot().size());
        }
    }

    @Test
    void retriesPendingPodBeforeFirstInboundListener() {
        AtomicInteger attempts = new AtomicInteger();
        try (ManagedWorkload workload = new ManagedWorkload("inventory", 50051, declaration -> {
            if (attempts.incrementAndGet() == 1) throw Status.UNAVAILABLE.asRuntimeException();
            return EMPTY;
        })) {
            workload.declare(SERVICE, 50051);
            workload.declare(SERVICE, 50051);
            assertEquals(2, attempts.get());
        }
    }

    @Test
    void rejectedIdentityDoesNotRetry() {
        AtomicInteger attempts = new AtomicInteger();
        try (ManagedWorkload workload = new ManagedWorkload("inventory", 50051, declaration -> {
            attempts.incrementAndGet();
            throw Status.PERMISSION_DENIED.asRuntimeException();
        })) {
            assertThrows(StatusRuntimeException.class, () -> workload.declare(SERVICE, 50051));
            assertEquals(1, attempts.get());
        }
    }
}

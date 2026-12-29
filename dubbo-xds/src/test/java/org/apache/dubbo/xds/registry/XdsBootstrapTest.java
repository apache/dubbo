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
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.MetricsConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;
import org.apache.dubbo.metadata.MetadataService;
import org.apache.dubbo.registry.client.metadata.MetadataServiceDelegation;
import org.apache.dubbo.registry.support.RegistryManager;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.xds.client.XdsResourceType;
import org.apache.dubbo.xds.managed.ManagedWorkload;
import org.apache.dubbo.xds.managed.TestWorkloadAgent;
import org.apache.dubbo.xds.registry.XdsServiceDiscoveryTest.Ads;
import org.apache.dubbo.xds.security.NativeSecurityTestSupport;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import com.google.protobuf.ListValue;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class XdsBootstrapTest {
    private static final String CLUSTER = "outbound|7070||echo.test.svc.cluster.local";

    @TempDir
    Path certificates;

    public interface Business {
        String echo(String value);

        CompletableFuture<String> asyncEcho(String value);
    }

    @Test
    void normalBootstrapExportsRealMetadataAndReferenceUsesNativeDiscoveryTlsAndRouting() throws Exception {
        normalBootstrap(false);
    }

    @Test
    void normalBootstrapSupportsTwoReferencesToTheSameServiceWithDifferentProtocols() throws Exception {
        normalBootstrap(true);
    }

    @Test
    void managedConsumerStartsBeforeProviderAndRecoversFromAnEmptyMapping() throws Exception {
        NativeSecurityTestSupport.writeIdentity(certificates);
        FrameworkModel providerFramework = new FrameworkModel();
        FrameworkModel consumerFramework = new FrameworkModel();
        DubboBootstrap provider = DubboBootstrap.newInstance(providerFramework);
        DubboBootstrap consumer = DubboBootstrap.newInstance(consumerFramework);
        AtomicReference<Struct> available = new AtomicReference<>();
        AtomicReference<String> revision = new AtomicReference<>();
        String target = "tri://echo.test.svc.cluster.local:7070";
        Value supported = Value.newBuilder().setBoolValue(true).build();
        AtomicBoolean declaredBeforeLds = new AtomicBoolean();
        AtomicBoolean observedCall = new AtomicBoolean();
        AtomicBoolean observedProvider = new AtomicBoolean();
        AtomicBoolean visible = new AtomicBoolean(true);
        AtomicBoolean stopped = new AtomicBoolean();
        try (Ads ads = new Ads()) {
            int port = NetUtils.getAvailablePort();
            String bootstrap = NativeSecurityTestSupport.bootstrap(certificates, ads.server.getPort());
            Path file = certificates.resolve("bootstrap.json");
            Files.write(file, bootstrap.getBytes(StandardCharsets.UTF_8));
            ads.workloadPort = port;
            String inbound = "xds.istio.io/grpc/lds/inbound/0.0.0.0:" + port;
            ads.clusterOverrides.put(CLUSTER, NativeSecurityTestSupport.cluster(CLUSTER, false));
            ads.listenerOverrides.put(inbound, NativeSecurityTestSupport.listener(port, false));
            ads.endpoints("127.0.0.1");
            TestWorkloadAgent.install(consumer.getApplicationModel(), file.toString(), request -> {
                if (request.containsFields("reports")) {
                    for (Value item :
                            request.getFieldsOrThrow("reports").getListValue().getValuesList()) {
                        Struct report = item.getStructValue();
                        if (!report.getFieldsOrThrow("ready").getBoolValue()) continue;
                        boolean acked = report.getFieldsOrThrow("resources").getListValue().getValuesList().stream()
                                .allMatch(resource -> "ACKED"
                                        .equals(resource.getStructValue()
                                                .getFieldsOrThrow("status")
                                                .getStringValue()));
                        for (Value destination : report.getFieldsOrThrow("destinations")
                                .getListValue()
                                .getValuesList()) {
                            if (acked
                                    && destination
                                                    .getStructValue()
                                                    .getFieldsOrThrow("logical")
                                                    .getStructValue()
                                                    .getFieldsOrThrow("successful")
                                                    .getNumberValue()
                                            > 0
                                    && destination
                                                    .getStructValue()
                                                    .getFieldsOrThrow("successful")
                                                    .getNumberValue()
                                            > 0) observedCall.set(true);
                        }
                    }
                }
                Struct contract = available.get();
                ListValue.Builder bindings = ListValue.newBuilder();
                if (visible.get()
                        && contract != null
                        && request.getFieldsOrThrow("references")
                                .getListValue()
                                .getValuesList()
                                .contains(Value.newBuilder()
                                        .setStructValue(contract)
                                        .build())) {
                    Struct binding = Struct.newBuilder()
                            .putFields(
                                    "contract",
                                    Value.newBuilder().setStructValue(contract).build())
                            .putFields(
                                    "application",
                                    Value.newBuilder()
                                            .setStringValue("sdk-provider")
                                            .build())
                            .putFields(
                                    "target",
                                    Value.newBuilder()
                                            .setStringValue("tri://echo.test.svc.cluster.local:7070")
                                            .build())
                            .build();
                    bindings.addValues(Value.newBuilder().setStructValue(binding));
                }
                Struct.Builder response = Struct.newBuilder()
                        .putFields("revisionSupport", supported)
                        .putFields(
                                "bindings",
                                Value.newBuilder().setListValue(bindings).build());
                if (bindings.getValuesCount() != 0 && revision.get() != null) {
                    response.putFields("metadataRevisions", revisionHints(target, revision.get()));
                }
                return response.build();
            });
            TestWorkloadAgent.install(provider.getApplicationModel(), file.toString(), request -> {
                if (request.getFieldsOrThrow("stopping").getBoolValue()) stopped.set(true);
                if (request.getFieldsOrThrow("served")
                                .getStructValue()
                                .getFieldsOrThrow("successful")
                                .getNumberValue()
                        > 0) observedProvider.set(true);
                for (Value item :
                        request.getFieldsOrThrow("providers").getListValue().getValuesList()) {
                    Struct contract = item.getStructValue();
                    if (Business.class
                            .getName()
                            .equals(contract.getFieldsOrThrow("interface").getStringValue())) {
                        if (!ads.names
                                .getOrDefault(XdsResourceType.LDS.getTypeUrl(), Collections.emptyList())
                                .contains(inbound)) {
                            declaredBeforeLds.set(true);
                        }
                        if (request.getFieldsOrThrow("ready").getBoolValue()) {
                            revision.set(
                                    request.getFieldsOrThrow("metadataRevision").getStringValue());
                            available.set(contract);
                        } else {
                            assertFalse(request.containsFields("metadataRevision"));
                        }
                    }
                }
                return Struct.newBuilder()
                        .putFields("revisionSupport", supported)
                        .putFields(
                                "bindings",
                                Value.newBuilder()
                                        .setListValue(ListValue.getDefaultInstance())
                                        .build())
                        .build();
            });
            ReferenceConfig<Business> reference = new ReferenceConfig<>();
            reference.setInterface(Business.class);
            reference.setGroup("business-group");
            reference.setVersion("1.2.3");
            reference.setTimeout(1000);
            reference.setRetries(0);
            consumer.application(new ApplicationConfig("sdk-consumer"))
                    .reference(reference)
                    .start();
            assertNotNull(ManagedWorkload.get(consumer.getApplicationModel()));
            Business remote = reference.get();
            assertThrows(RuntimeException.class, () -> remote.echo("early"));
            ServiceConfig<Business> service = new ServiceConfig<>();
            service.setInterface(Business.class);
            service.setGroup("business-group");
            service.setVersion("1.2.3");
            service.setRef(new Business() {
                public String echo(String value) {
                    return "managed:" + value;
                }

                public CompletableFuture<String> asyncEcho(String value) {
                    return CompletableFuture.completedFuture(echo(value));
                }
            });
            provider.application(new ApplicationConfig("sdk-provider"))
                    .protocol(new ProtocolConfig("tri", port))
                    .service(service)
                    .start();
            assertTrue(declaredBeforeLds.get());
            await(() -> available.get() != null);
            awaitEcho(remote, true);
            assertTrue(revision.get().matches("[0-9a-f]{32}"));
            await(() -> hasRevision(consumer, target, revision.get()));
            long reportDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while ((!observedCall.get() || !observedProvider.get()) && System.nanoTime() < reportDeadline)
                Thread.sleep(50);
            assertTrue(observedCall.get(), "Missing client logical call or attempt");
            assertTrue(observedProvider.get(), "Missing provider execution");

            // Change the application metadata without changing ADS, the Pod or the original contract.
            String initial = revision.get();
            XdsServiceDiscovery local =
                    RegistryManager.getInstance(provider.getApplicationModel()).getServiceDiscoveries().stream()
                            .filter(XdsServiceDiscovery.class::isInstance)
                            .map(XdsServiceDiscovery.class::cast)
                            .findFirst()
                            .get();
            local.getLocalMetadata()
                    .addService(URL.valueOf("tri://127.0.0.1:" + port + "/demo.Additional")
                            .setScopeModel(provider.getApplicationModel()));
            local.update();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            while (System.nanoTime() < deadline
                    && (initial.equals(revision.get()) || !hasRevision(consumer, target, revision.get())))
                Thread.sleep(50);
            assertNotEquals(initial, revision.get());
            assertTrue(hasRevision(consumer, target, revision.get()));
            awaitEcho(remote, true);
            visible.set(false);
            awaitEcho(remote, false);
            visible.set(true);
            awaitEcho(remote, true);
            provider.destroy();
            assertTrue(stopped.get());
        } finally {
            consumer.destroy();
            provider.destroy();
            consumerFramework.destroy();
            providerFramework.destroy();
            RpcContext.removeContext();
        }
    }

    private static void awaitEcho(Business remote, boolean expected) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        do {
            try {
                if ("managed:call".equals(remote.echo("call")) && expected) return;
            } catch (RuntimeException unavailable) {
                if (!expected) return;
            } finally {
                RpcContext.removeContext();
            }
            Thread.sleep(250);
        } while (System.nanoTime() < end);
        fail("Did not converge to expected availability " + expected);
    }

    private void normalBootstrap(boolean dual) throws Exception {
        NativeSecurityTestSupport.writeIdentity(certificates);
        FrameworkModel providerFramework = new FrameworkModel();
        FrameworkModel consumerFramework = new FrameworkModel();
        DubboBootstrap provider = DubboBootstrap.newInstance(providerFramework);
        DubboBootstrap consumer = DubboBootstrap.newInstance(consumerFramework);
        AtomicInteger calls = new AtomicInteger();
        try (Ads ads = new Ads()) {
            int port = NetUtils.getAvailablePort();
            int binaryPort = NetUtils.getAvailablePort();
            String bootstrap = NativeSecurityTestSupport.bootstrap(certificates, ads.server.getPort());
            String inbound = "xds.istio.io/grpc/lds/inbound/0.0.0.0:" + port;
            ads.workloadPort = port;
            if (dual) {
                String binaryCluster = "outbound|7071||echo.test.svc.cluster.local";
                ads.clusters = Arrays.asList(CLUSTER, binaryCluster);
                ads.clusterPorts.put(CLUSTER, port);
                ads.clusterPorts.put(binaryCluster, binaryPort);
                ads.routeOverride = XdsMetadataPortTest.route(CLUSTER);
            }
            ads.clusterOverrides.put(CLUSTER, NativeSecurityTestSupport.cluster(CLUSTER, false));
            ads.listenerOverrides.put(inbound, NativeSecurityTestSupport.listener(port, false));
            ads.endpoints("127.0.0.1");
            ApplicationConfig providerApp = new ApplicationConfig("sdk-provider");
            providerApp.setOnlyUseMetadataV2(false);
            providerApp.setMetadataServiceProtocol("tri");
            providerApp.setMetadataServicePort(port);
            ServiceConfig<Business> service = new ServiceConfig<>();
            service.setInterface(Business.class);
            service.setRef(new Business() {
                public String echo(String value) {
                    calls.incrementAndGet();
                    return "sdk:" + value;
                }

                public CompletableFuture<String> asyncEcho(String value) {
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture("sdk:" + value);
                }
            });
            service.setGroup("business-group");
            service.setVersion("1.2.3");
            provider.application(providerApp)
                    .registry(registry(bootstrap))
                    .protocol(new ProtocolConfig("tri", port))
                    .metrics(metrics())
                    .service(service);
            if (dual) provider.protocol(new ProtocolConfig("dubbo", binaryPort));
            provider.start();
            assertTrue(service.isExported());
            MetadataService metadata =
                    provider.getApplicationModel().getBeanFactory().getBean(MetadataServiceDelegation.class);
            assertFalse(metadata.getMetadataInfos().isEmpty());
            assertTrue(metadata.getMetadataInfos().stream()
                    .flatMap(info -> info.getServices().values().stream())
                    .anyMatch(info -> Business.class.getName().equals(info.getName())
                            && info.getProtocol().equals("tri")
                            && info.getPort() == port
                            && "business-group".equals(info.getGroup())
                            && "1.2.3".equals(info.getVersion())));
            ReferenceConfig<Business> reference = new ReferenceConfig<>();
            reference.setInterface(Business.class);
            reference.setGroup("business-group");
            reference.setVersion("1.2.3");
            reference.setProtocol("tri");
            reference.setInjvm(false);
            reference.setProvidedBy("echo");
            reference.setTimeout(3000);
            reference.setRetries(0);
            Map<String, String> params = new HashMap<>();
            params.put("provider-namespace", "test");
            params.put("provider-port", "7070");
            params.put("xds.metadata.application", "sdk-provider");
            reference.setParameters(params);
            ReferenceConfig<Business> binary = null;
            if (dual) {
                binary = new ReferenceConfig<>();
                binary.setInterface(Business.class);
                binary.setGroup("business-group");
                binary.setVersion("1.2.3");
                binary.setProtocol("dubbo");
                binary.setInjvm(false);
                binary.setProvidedBy("echo");
                binary.setTimeout(3000);
                binary.setRetries(0);
                Map<String, String> binaryParams = new HashMap<>(params);
                binaryParams.put("provider-port", "7071");
                binaryParams.put("xds.metadata.protocol", "tri");
                binaryParams.put("xds.metadata.service-port", "7070");
                binary.setParameters(binaryParams);
                consumer.reference(binary);
            }
            consumer.application(new ApplicationConfig("sdk-consumer"))
                    .registry(registry(bootstrap))
                    .metrics(metrics())
                    .reference(reference)
                    .start();
            // The default ReferenceCache shares interface/group/version keys across protocols.
            // Explicit references can therefore initialize lazily; retain the normal bounded
            // availability check while waiting for asynchronous ADS and metadata discovery.
            Business remote = reference.get(false);
            reference.checkOrDestroy(5000);
            assertEquals("sdk:sync", remote.echo("sync"));
            assertEquals("sdk:async", remote.asyncEcho("async").get(5, TimeUnit.SECONDS));
            assertEquals(2, calls.get());
            if (dual) {
                Business binaryRemote = binary.get(false);
                binary.checkOrDestroy(5000);
                assertEquals("sdk:binary", binaryRemote.echo("binary"));
                assertEquals(
                        "sdk:binary-async",
                        binaryRemote.asyncEcho("binary-async").get(5, TimeUnit.SECONDS));
                assertEquals(4, calls.get());
            }
            assertTrue(ads.names.get(XdsResourceType.LDS.getTypeUrl()).contains(inbound));
            assertTrue(ads.names.get(XdsResourceType.LDS.getTypeUrl()).contains("echo.test.svc.cluster.local:7070"));
            ads.listenerOverrides.put(inbound, NativeSecurityTestSupport.listener(port, true));
            ads.send(XdsResourceType.LDS.getTypeUrl());
            await(() -> {
                try {
                    remote.echo("denied");
                    return false;
                } catch (RuntimeException error) {
                    return TriRpcStatus.getStatus(error).code == TriRpcStatus.Code.PERMISSION_DENIED;
                } finally {
                    RpcContext.removeContext();
                }
            });
            int denied = calls.get();
            ads.listenerOverrides.put(inbound, NativeSecurityTestSupport.listener(port, false));
            ads.send(XdsResourceType.LDS.getTypeUrl());
            await(() -> {
                try {
                    return "sdk:restored".equals(remote.echo("restored"));
                } catch (RuntimeException error) {
                    return false;
                } finally {
                    RpcContext.removeContext();
                }
            });
            assertTrue(calls.get() > denied);
        } finally {
            consumer.destroy();
            provider.destroy();
            consumerFramework.destroy();
            providerFramework.destroy();
            RpcContext.removeContext();
        }
    }

    private static MetricsConfig metrics() {
        MetricsConfig metrics = new MetricsConfig();
        metrics.setExportMetricsService(false);
        return metrics;
    }

    private static RegistryConfig registry(String bootstrap) {
        RegistryConfig config = new RegistryConfig("xds://localhost");
        config.setRegisterMode("instance");
        config.setUseAsConfigCenter(false);
        config.setUseAsMetadataCenter(false);
        Map<String, String> params = new HashMap<>();
        params.put("xds.bootstrap.config", bootstrap);
        params.put("registry-type", "service");
        params.put("file-cache", "false");
        config.setParameters(params);
        return config;
    }

    private static boolean hasRevision(DubboBootstrap consumer, String target, String revision) {
        return RegistryManager.getInstance(consumer.getApplicationModel()).getServiceDiscoveries().stream()
                .filter(discovery -> discovery instanceof XdsServiceDiscovery)
                .flatMap(discovery -> discovery.getInstances(target).stream())
                .anyMatch(instance ->
                        revision.equals(instance.getServiceMetadata().getRevision())
                                && revision.equals(instance.getMetadata().get("dubbo.metadata.revision")));
    }

    private static Value revisionHints(String target, String revision) {
        Struct hints = Struct.newBuilder()
                .putFields(
                        "application",
                        Value.newBuilder().setStringValue("sdk-provider").build())
                .putFields(
                        "generation",
                        Value.newBuilder().setStringValue(revision + revision).build())
                .putFields(
                        "revisions",
                        Value.newBuilder()
                                .setListValue(ListValue.newBuilder()
                                        .addValues(Value.newBuilder().setStringValue(revision)))
                                .build())
                .build();
        return Value.newBuilder()
                .setStructValue(Struct.newBuilder()
                        .putFields(
                                target, Value.newBuilder().setStructValue(hints).build()))
                .build();
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(25);
        assertTrue(condition.getAsBoolean());
    }
}

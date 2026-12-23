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
import org.apache.dubbo.common.utils.ClassUtils;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.MetricsConfig;
import org.apache.dubbo.metadata.MetadataInfo;
import org.apache.dubbo.metadata.MetadataService;
import org.apache.dubbo.metrics.collector.MetricsCollector;
import org.apache.dubbo.metrics.model.sample.GaugeMetricSample;
import org.apache.dubbo.metrics.model.sample.MetricSample;
import org.apache.dubbo.registry.NotifyListener;
import org.apache.dubbo.registry.Registry;
import org.apache.dubbo.registry.RegistryFactory;
import org.apache.dubbo.registry.client.InstanceAddressURL;
import org.apache.dubbo.registry.client.ServiceDiscoveryRegistryDirectory;
import org.apache.dubbo.registry.client.event.listener.ServiceInstancesChangedListener;
import org.apache.dubbo.registry.support.RegistryManager;
import org.apache.dubbo.rpc.Exporter;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.ProxyFactory;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ProviderModel;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.apache.dubbo.rpc.model.ServiceMetadata;
import org.apache.dubbo.xds.client.XdsResourceGraph;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.client.XdsResourceType;
import org.apache.dubbo.xds.client.XdsRuntimePool;
import org.apache.dubbo.xds.managed.ManagedDeployment;
import org.apache.dubbo.xds.managed.ManagedWorkload;
import org.apache.dubbo.xds.managed.TestWorkloadAgent;
import org.apache.dubbo.xds.tools.XdsMetricsCollector;
import org.apache.dubbo.xds.traffic.XdsLoadStats;

import javax.net.ssl.SSLHandshakeException;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.KeyStoreException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.google.protobuf.Any;
import com.google.protobuf.Duration;
import com.google.protobuf.ListValue;
import com.google.protobuf.Struct;
import com.google.protobuf.UInt32Value;
import com.google.protobuf.Value;
import io.grpc.BindableService;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.Address;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.AggregatedConfigSource;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.ApiVersion;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.ConfigSource;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.HttpProtocolOptions;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.SocketAddress;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.TransportSocket;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.Endpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LocalityLbEndpoints;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.listener.v3.ApiListener;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.listener.v3.Listener;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.Route;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RouteAction;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RouteConfiguration;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RouteMatch;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.VirtualHost;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.WeightedCluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.http.router.v3.Router;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.HttpFilter;
import io.grpc.xds.shaded.io.envoyproxy.envoy.service.discovery.v3.AggregatedDiscoveryServiceGrpc;
import io.grpc.xds.shaded.io.envoyproxy.envoy.service.discovery.v3.DiscoveryRequest;
import io.grpc.xds.shaded.io.envoyproxy.envoy.service.discovery.v3.DiscoveryResponse;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.common.constants.MetricsConstants.TAG_APPLICATION_MODULE;
import static org.apache.dubbo.common.constants.MetricsConstants.TAG_APPLICATION_NAME;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class XdsServiceDiscoveryTest {
    @Test
    void normalServiceRegistryDispatcherLoadsTheNativeXdsRegistry() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-test"));
        try (Ads ads = new Ads()) {
            URL url = ads.registry(application)
                    .setProtocol("service-discovery-registry")
                    .addParameter("registry", "xds");
            Registry registry = application
                    .getExtensionLoader(RegistryFactory.class)
                    .getExtension("service-discovery-registry", false)
                    .getRegistry(url);
            assertInstanceOf(XdsRegistry.class, registry);
            assertEquals(
                    1,
                    application
                            .getBeanFactory()
                            .getBean(RegistryManager.class)
                            .getServiceDiscoveries()
                            .size());
            registry.destroy();
        } finally {
            framework.destroy();
        }
    }

    @Test
    void sharedRuntimeAccountingIsLeasedByApplicationIdentity() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel first = framework.newApplication();
        ApplicationModel second = framework.newApplication();
        first.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-first"));
        second.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-second"));
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery a = new XdsServiceDiscovery(first, ads.registry(first));
            XdsServiceDiscovery same = new XdsServiceDiscovery(first, ads.registry(first));
            XdsServiceDiscovery b = new XdsServiceDiscovery(second, ads.registry(second));
            try {
                assertSame(a.getLoadStatsIdentity(), same.getLoadStatsIdentity());
                assertNotSame(a.getLoadStatsIdentity(), b.getLoadStatsIdentity());
                XdsLoadStats stats = (XdsLoadStats) a.getLoadStatsIdentity();
                Cluster cluster =
                        Cluster.newBuilder().setName("application-only").build();
                XdsLoadStats.Attempt attempt = stats.started(cluster);
                assertEquals(1, a.inspectLoadStats().get(0).getInProgress());
                assertEquals(1, same.inspectLoadStats().get(0).getIssued());
                assertTrue(b.inspectLoadStats().isEmpty());
                a.destroy();
                assertTrue(a.inspectLoadStats().isEmpty());
                attempt.finished(null);
                assertEquals(1, same.inspectLoadStats().get(0).getSuccessful());
                same.destroy();
                assertTrue(stats.snapshot().isEmpty());
                assertTrue(b.inspectLoadStats().isEmpty());
            } finally {
                a.destroy();
                same.destroy();
                b.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void sharedAdsDiagnosticsExposeOnlyEachDiscoverysSubscriptions() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel first = framework.newApplication();
        ApplicationModel second = framework.newApplication();
        first.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-first"));
        second.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-second"));
        try (Ads ads = new Ads()) {
            String firstCluster = "outbound|7070||echo.test.svc.cluster.local";
            String secondCluster = "outbound|7071||echo.test.svc.cluster.local";
            ads.clusters = Arrays.asList(firstCluster, secondCluster);
            ads.listenerRoutes.put("echo.test.svc.cluster.local:7070", route(firstCluster));
            ads.listenerRoutes.put("echo.test.svc.cluster.local:7071", route(secondCluster));
            XdsServiceDiscovery a = new XdsServiceDiscovery(
                    first, ads.registry(first), (endpoint, metadataEndpoint, options) -> metadata("First"));
            XdsServiceDiscovery b = new XdsServiceDiscovery(
                    second, ads.registry(second), (endpoint, metadataEndpoint, options) -> metadata("First"));
            try {
                a.bindReference(reference(first, "First"));
                b.bindReference(reference(second, "First").addParameter("provider-port", "7071"));
                ads.endpoints("127.0.0.1");
                String cds = XdsResourceType.CDS.getTypeUrl() + ":";
                String eds = XdsResourceType.EDS.getTypeUrl() + ":";
                String lds = XdsResourceType.LDS.getTypeUrl() + ":";
                await(() -> a.inspectResources().containsKey(eds + firstCluster)
                        && b.inspectResources().containsKey(eds + secondCluster));
                assertTrue(a.inspectResources().containsKey(cds + firstCluster));
                assertTrue(a.inspectResources().containsKey(lds + "echo.test.svc.cluster.local:7070"));
                assertFalse(a.inspectResources().containsKey(cds + secondCluster));
                assertFalse(a.inspectResources().containsKey(eds + secondCluster));
                assertFalse(b.inspectResources().containsKey(cds + firstCluster));
                assertFalse(b.inspectResources().containsKey(lds + "echo.test.svc.cluster.local:7070"));
                assertThrows(UnsupportedOperationException.class, () -> a.inspectResources()
                        .clear());
                a.destroy();
                assertTrue(a.inspectResources().isEmpty());
                assertTrue(b.inspectResources().containsKey(eds + secondCluster));
            } finally {
                a.destroy();
                b.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void twoFrameworksShareRealAdsButKeepDiagnosticsAccountingAndMetricsIsolatedAfterDestroy() throws Exception {
        FrameworkModel firstFramework = new FrameworkModel();
        FrameworkModel secondFramework = new FrameworkModel();
        ApplicationModel first = firstFramework.newApplication();
        ApplicationModel second = secondFramework.newApplication();
        // Identical names and local application indexes must still yield distinct meter identities.
        first.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-shared-name"));
        second.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-shared-name"));
        int runtimes = XdsRuntimePool.activeRuntimeCount();
        AtomicInteger metadataReads = new AtomicInteger();
        try (Ads ads = new Ads()) {
            String firstCluster = "outbound|7070||echo.test.svc.cluster.local";
            String secondCluster = "outbound|7071||echo.test.svc.cluster.local";
            ads.clusters = Arrays.asList(firstCluster, secondCluster);
            ads.listenerRoutes.put("echo.test.svc.cluster.local:7070", route(firstCluster));
            ads.listenerRoutes.put("echo.test.svc.cluster.local:7071", route(secondCluster));
            ads.workloadPort = NetUtils.getAvailablePort();
            MetadataInfo metadata = new MetadataInfo("provider-app");
            MetadataInfo.ServiceInfo service = new MetadataInfo.ServiceInfo(
                    Business.class.getName(),
                    null,
                    null,
                    "tri",
                    ads.workloadPort,
                    Business.class.getName(),
                    Collections.emptyMap());
            metadata.getServices().put(service.getMatchKey(), service);
            MetadataService metadataService = mock(MetadataService.class);
            when(metadataService.getMetadataInfos()).thenAnswer(unused -> {
                metadataReads.incrementAndGet();
                return Collections.singletonList(metadata);
            });
            // Both consumers use real sockets; the surviving framework owns the provider exports.
            Exporter<MetadataService> metadataExporter = export(
                    second,
                    metadataService,
                    MetadataService.class,
                    ads.workloadPort,
                    "?group=provider-app&version=1.0.0&filter=-default");
            Exporter<Business> businessExporter =
                    export(second, value -> "hello " + value, Business.class, ads.workloadPort, "");
            try (NativeConsumer a = new NativeConsumer(first, ads, 7070);
                    NativeConsumer b = new NativeConsumer(second, ads, 7071)) {
                assertEquals(
                        ads.registry(first).getParameter("xds.bootstrap.config"),
                        ads.registry(second).getParameter("xds.bootstrap.config"));
                assertEquals(runtimes + 1, XdsRuntimePool.activeRuntimeCount());
                XdsRuntimePool.Lease firstLease = (XdsRuntimePool.Lease) field(a.discovery, "runtime");
                XdsRuntimePool.Lease secondLease = (XdsRuntimePool.Lease) field(b.discovery, "runtime");
                assertSame(firstLease.getClient(), secondLease.getClient());
                assertNotSame(a.discovery.getLoadStatsIdentity(), b.discovery.getLoadStatsIdentity());
                assertNotEquals(first.getInternalId(), second.getInternalId());
                ads.endpoints("127.0.0.1");
                await(() -> a.directory.getAllInvokers().size() == 1
                        && b.directory.getAllInvokers().size() == 1);
                Set<String> firstResources = resourceNames(7070);
                Set<String> secondResources = resourceNames(7071);
                await(() -> a.discovery.inspectResources().keySet().equals(firstResources)
                        && b.discovery.inspectResources().keySet().equals(secondResources));
                assertEquals(
                        Collections.singleton(a.target),
                        a.discovery.inspectTargets().get(5, TimeUnit.SECONDS).keySet());
                assertEquals(
                        Collections.singleton(b.target),
                        b.discovery.inspectTargets().get(5, TimeUnit.SECONDS).keySet());
                assertThrows(
                        UnsupportedOperationException.class,
                        () -> a.discovery.inspectResources().clear());
                assertEquals("hello first", a.remote.hello("first"));
                assertEquals("hello second", b.remote.hello("second"));
                assertEquals("hello first-again", a.remote.hello("first-again"));
                await(() -> successful(a.discovery) == 3 && successful(b.discovery) == 2);
                assertEquals(2, metadataReads.get());
                assertEquals(firstCluster, a.discovery.inspectLoadStats().get(0).getCluster());
                assertEquals(
                        secondCluster, b.discovery.inspectLoadStats().get(0).getCluster());
                assertEquals(1, a.discovery.inspectLoadStats().size());
                assertEquals(1, b.discovery.inspectLoadStats().size());
                XdsMetricsCollector firstMetrics = metrics(first);
                XdsMetricsCollector secondMetrics = metrics(second);
                assertNotSame(firstMetrics, secondMetrics);
                List<MetricSample> firstSamples = firstMetrics.collect();
                List<MetricSample> secondSamples = secondMetrics.collect();
                assertEquals(19, firstSamples.size());
                assertEquals(19, secondSamples.size());
                assertEquals(1, metric(firstSamples, "registries"));
                assertEquals(1, metric(secondSamples, "registries"));
                assertEquals(3, metric(firstSamples, "requests.issued"));
                assertEquals(2, metric(secondSamples, "requests.issued"));
                assertEquals(3, metric(firstSamples, "requests.successful"));
                assertEquals(2, metric(secondSamples, "requests.successful"));
                assertEquals(firstResources.size(), resourcesMetric(firstSamples));
                assertEquals(secondResources.size(), resourcesMetric(secondSamples));
                Set<String> meterIds = new HashSet<>();
                for (MetricSample sample : firstSamples) assertTrue(meterIds.add(sample.getName() + sample.getTags()));
                for (MetricSample sample : secondSamples) assertTrue(meterIds.add(sample.getName() + sample.getTags()));
                a.close();
                firstFramework.destroy();
                assertTrue(a.discovery.inspectResources().isEmpty());
                assertTrue(a.discovery.inspectLoadStats().isEmpty());
                assertTrue(a.discovery.inspectTargets().get(5, TimeUnit.SECONDS).isEmpty());
                assertTrue(firstMetrics.collect().isEmpty());
                for (MetricSample sample : firstSamples) assertEquals(0, ((GaugeMetricSample<?>) sample).applyAsLong());
                assertEquals(runtimes + 1, XdsRuntimePool.activeRuntimeCount());
                assertEquals(secondResources, b.discovery.inspectResources().keySet());
                assertEquals(2, metric(secondSamples, "requests.successful"));
                // A fresh ADS update removes and restores B, forcing another real metadata RPC.
                ads.endpoints();
                await(() -> b.directory.getAllInvokers().isEmpty());
                ads.endpoints("127.0.0.1");
                await(() -> b.directory.getAllInvokers().size() == 1
                        && status(b.discovery, b.target).getMetadataSuccesses() == 2);
                assertEquals(3, metadataReads.get());
                assertEquals("hello survivor", b.remote.hello("survivor"));
                await(() -> successful(b.discovery) == 4);
                assertSame(secondSamples, secondMetrics.collect());
                assertEquals(4, metric(secondSamples, "requests.issued"));
                assertEquals(4, metric(secondSamples, "requests.successful"));
                assertEquals(0, metric(secondSamples, "requests.errors"));
                assertEquals(0, metric(secondSamples, "requests.in_progress"));
                assertEquals(secondResources.size(), resourcesMetric(secondSamples));
                assertEquals(secondResources, b.discovery.inspectResources().keySet());
                assertEquals(
                        Collections.singleton(b.target),
                        b.discovery.inspectTargets().get(5, TimeUnit.SECONDS).keySet());
                assertEquals(
                        secondCluster, b.discovery.inspectLoadStats().get(0).getCluster());
                // Check the collector's exported labels, not tags manufactured by the test fixture.
                assertAll(
                        "application and module labels on both frameworks' meters",
                        () -> assertMetricLabels(firstSamples, first),
                        () -> assertMetricLabels(secondSamples, second));
            } finally {
                businessExporter.unexport();
                metadataExporter.unexport();
            }
        } finally {
            firstFramework.destroy();
            secondFramework.destroy();
            assertEquals(runtimes, XdsRuntimePool.activeRuntimeCount());
        }
    }

    private static <T> Exporter<T> export(
            ApplicationModel application, T service, Class<T> type, int port, String parameters) {
        URL url = URL.valueOf("tri://127.0.0.1:" + port + "/" + type.getName() + parameters)
                .setScopeModel(application.getInternalModule());
        ServiceDescriptor descriptor =
                application.getInternalModule().getServiceRepository().registerService(type);
        ProviderModel provider = new ProviderModel(
                url.getServiceKey(), service, descriptor, new ServiceMetadata(), ClassUtils.getClassLoader(type));
        application.getInternalModule().getServiceRepository().registerProvider(provider);
        url = url.setServiceModel(provider);
        ProxyFactory proxy = application.getExtensionLoader(ProxyFactory.class).getAdaptiveExtension();
        return application
                .getExtensionLoader(Protocol.class)
                .getExtension("tri")
                .export(proxy.getInvoker(service, type, url));
    }

    private static final class NativeConsumer implements AutoCloseable {
        final XdsRegistry registry;
        final XdsServiceDiscovery discovery;
        final ServiceDiscoveryRegistryDirectory<Business> directory;
        final Business remote;
        final String target;
        private final AtomicBoolean closed = new AtomicBoolean();

        NativeConsumer(ApplicationModel application, Ads ads, int port) {
            registry = new XdsRegistry(ads.registry(application), application);
            RegistryManager.getInstance(application).putRegistry("xds-native", registry);
            discovery = (XdsServiceDiscovery) registry.getServiceDiscovery();
            ServiceDescriptor descriptor =
                    application.getInternalModule().getServiceRepository().registerService(Business.class);
            URL consumer = reference(application, Business.class.getName())
                    .addParameter("provider-port", port)
                    .addParameter("interface", Business.class.getName())
                    .addParameter("retries", "0")
                    .setScopeModel(application.getInternalModule());
            consumer = consumer.setServiceModel(
                    application.getInternalModule().registerInternalConsumer(Business.class, consumer, descriptor));
            URL directoryUrl = ads.registry(application)
                    .setPath(Business.class.getName())
                    .setScopeModel(application.getInternalModule())
                    .setServiceModel(consumer.getServiceModel())
                    .addParameterAndEncoded("refer", consumer.toParameterString());
            directory = new ServiceDiscoveryRegistryDirectory<>(Business.class, directoryUrl);
            directory.setRegistry(registry);
            directory.setProtocol(application.getExtensionLoader(Protocol.class).getExtension("tri"));
            directory.buildRouterChain(consumer);
            directory.subscribe(consumer);
            target = new DiscoveryTarget("echo.test.svc.cluster.local", port, "tri").toString();
            remote = application
                    .getExtensionLoader(ProxyFactory.class)
                    .getAdaptiveExtension()
                    .getProxy(application
                            .getExtensionLoader(org.apache.dubbo.rpc.cluster.Cluster.class)
                            .getAdaptiveExtension()
                            .join(directory, false));
        }

        public void close() {
            if (closed.compareAndSet(false, true)) {
                directory.destroy();
                registry.destroy();
            }
        }
    }

    private static Set<String> resourceNames(int port) {
        String cluster = "outbound|" + port + "||echo.test.svc.cluster.local";
        return new HashSet<>(Arrays.asList(
                XdsResourceType.LDS.getTypeUrl() + ":echo.test.svc.cluster.local:" + port,
                XdsResourceType.CDS.getTypeUrl() + ":" + cluster,
                XdsResourceType.EDS.getTypeUrl() + ":" + cluster));
    }

    private static long successful(XdsServiceDiscovery discovery) {
        return discovery.inspectLoadStats().stream()
                .mapToLong(XdsLoadStats.Snapshot::getSuccessful)
                .sum();
    }

    private static XdsMetricsCollector metrics(ApplicationModel application) {
        MetricsConfig config = new MetricsConfig(application);
        config.setEnableRegistry(true);
        application.getApplicationConfigManager().setMetrics(config);
        application.getModelEnvironment().setAppConfigMap(Collections.singletonMap("dubbo.metrics.enabled", "true"));
        MetricsCollector<?> collector =
                application.getExtensionLoader(MetricsCollector.class).getExtension("xds");
        return assertInstanceOf(XdsMetricsCollector.class, collector);
    }

    private static long metric(List<MetricSample> samples, String suffix) {
        return samples.stream()
                .filter(sample -> sample.getName().equals("dubbo.xds." + suffix))
                .map(sample -> ((GaugeMetricSample<?>) sample).applyAsLong())
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing metric: " + suffix));
    }

    private static long resourcesMetric(List<MetricSample> samples) {
        return samples.stream()
                .filter(sample -> sample.getName().equals("dubbo.xds.resources"))
                .mapToLong(sample -> ((GaugeMetricSample<?>) sample).applyAsLong())
                .sum();
    }

    private static void assertMetricLabels(List<MetricSample> samples, ApplicationModel application) {
        for (MetricSample sample : samples) {
            assertEquals(application.getInternalId(), sample.getTags().get(TAG_APPLICATION_MODULE), sample.getName());
        }
        for (MetricSample sample : samples) {
            assertEquals("xds-shared-name", sample.getTags().get(TAG_APPLICATION_NAME), sample.getName());
        }
    }

    @Test
    void metadataAndBusinessCallsUseRealTripleThroughTheNativeRegistryAndDirectory() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-test"));
        Protocol protocol = application.getExtensionLoader(Protocol.class).getExtension("tri");
        try (Ads ads = new Ads()) {
            ads.workloadPort = NetUtils.getAvailablePort();
            ads.clusters = Arrays.asList(
                    "outbound|7070|blue|echo.test.svc.cluster.local",
                    "outbound|7070|green|echo.test.svc.cluster.local");
            MetadataInfo metadata = new MetadataInfo("provider-app");
            MetadataInfo.ServiceInfo service = new MetadataInfo.ServiceInfo(
                    Business.class.getName(),
                    null,
                    null,
                    "tri",
                    ads.workloadPort,
                    Business.class.getName(),
                    Collections.emptyMap());
            metadata.getServices().put(service.getMatchKey(), service);
            MetadataService metadataService = mock(MetadataService.class);
            when(metadataService.getMetadataInfos()).thenReturn(Collections.singletonList(metadata));
            URL url = URL.valueOf("tri://127.0.0.1:" + ads.workloadPort + "/" + MetadataService.class.getName()
                            + "?group=provider-app&version=1.0.0&filter=-default")
                    .setScopeModel(application.getInternalModule());
            ServiceDescriptor descriptor =
                    application.getInternalModule().getServiceRepository().registerService(MetadataService.class);
            ProviderModel provider = new ProviderModel(
                    url.getServiceKey(),
                    metadataService,
                    descriptor,
                    new ServiceMetadata(),
                    ClassUtils.getClassLoader(MetadataService.class));
            application.getInternalModule().getServiceRepository().registerProvider(provider);
            url = url.setServiceModel(provider);
            ProxyFactory proxy =
                    application.getExtensionLoader(ProxyFactory.class).getAdaptiveExtension();
            Exporter<MetadataService> exporter =
                    protocol.export(proxy.getInvoker(metadataService, MetadataService.class, url));
            Business business = value -> "hello " + value;
            URL businessUrl = URL.valueOf("tri://127.0.0.1:" + ads.workloadPort + "/" + Business.class.getName())
                    .setScopeModel(application.getInternalModule());
            ServiceDescriptor businessDescriptor =
                    application.getInternalModule().getServiceRepository().registerService(Business.class);
            ProviderModel businessProvider = new ProviderModel(
                    businessUrl.getServiceKey(),
                    business,
                    businessDescriptor,
                    new ServiceMetadata(),
                    ClassUtils.getClassLoader(Business.class));
            application.getInternalModule().getServiceRepository().registerProvider(businessProvider);
            businessUrl = businessUrl.setServiceModel(businessProvider);
            Exporter<Business> businessExporter =
                    protocol.export(proxy.getInvoker(business, Business.class, businessUrl));
            XdsRegistry registry = new XdsRegistry(ads.registry(application), application);
            URL consumer = reference(application, Business.class.getName())
                    .addParameter("interface", Business.class.getName())
                    .addParameter("retries", "0")
                    .setScopeModel(application.getInternalModule());
            consumer = consumer.setServiceModel(application
                    .getInternalModule()
                    .registerInternalConsumer(Business.class, consumer, businessDescriptor));
            URL directoryUrl = ads.registry(application)
                    .setPath(Business.class.getName())
                    .setScopeModel(application.getInternalModule())
                    .setServiceModel(consumer.getServiceModel())
                    .addParameterAndEncoded("refer", consumer.toParameterString());
            ServiceDiscoveryRegistryDirectory<Business> directory =
                    new ServiceDiscoveryRegistryDirectory<>(Business.class, directoryUrl);
            directory.setRegistry(registry);
            directory.setProtocol(protocol);
            directory.buildRouterChain(consumer);
            try {
                directory.subscribe(consumer);
                ads.endpoints("127.0.0.1");
                await(() -> directory.getAllInvokers().size() == 2);
                assertEquals(
                        directory.getAllInvokers().get(0).getUrl().getAddress(),
                        directory.getAllInvokers().get(1).getUrl().getAddress());
                assertNotEquals(
                        ((InstanceAddressURL) directory.getAllInvokers().get(0).getUrl())
                                .getInstance()
                                .getAddressIdentity(),
                        ((InstanceAddressURL) directory.getAllInvokers().get(1).getUrl())
                                .getInstance()
                                .getAddressIdentity());
                Business remote = proxy.getProxy(application
                        .getExtensionLoader(org.apache.dubbo.rpc.cluster.Cluster.class)
                        .getAdaptiveExtension()
                        .join(directory, false));
                assertEquals("hello xds", remote.hello("xds"));
                XdsServiceDiscovery discovery = (XdsServiceDiscovery) registry.getServiceDiscovery();
                assertFalse(discovery.inspectLoadStats().isEmpty());
                assertTrue(discovery.inspectLoadStats().stream().anyMatch(load -> load.getSuccessful() > 0));
                assertSame(
                        discovery.getLoadStatsIdentity(),
                        org.apache.dubbo.xds.security.NativeTlsAdapter.endpoint(
                                        directory.getAllInvokers().get(0).getUrl())
                                .getSnapshot()
                                .getLoadStats());
                assertEquals(
                        ads.workloadPort,
                        directory.getAllInvokers().get(0).getUrl().getPort());
                String target = new DiscoveryTarget("echo.test.svc.cluster.local", 7070, "tri").toString();
                long active = status(discovery, target).getRouteGeneration();
                String replacement = "outbound|7070|next|echo.test.svc.cluster.local";
                ads.routeOverride = route(replacement);
                ads.send(XdsResourceType.LDS.getTypeUrl());
                await(() -> "CDS".equals(status(discovery, target).getWaitingFor()));
                assertEquals(active, status(discovery, target).getRouteGeneration());
                assertTrue(status(discovery, target).getCandidateGeneration() > active);
                assertEquals(2, directory.getAllInvokers().size());
                assertEquals("hello waiting-cds", remote.hello("waiting-cds"));
                ads.delayedAssignments.add(replacement);
                ads.clusters = Arrays.asList(ads.clusters.get(0), ads.clusters.get(1), replacement);
                ads.send(XdsResourceType.CDS.getTypeUrl());
                await(() -> "EDS".equals(status(discovery, target).getWaitingFor()));
                assertEquals(active, status(discovery, target).getRouteGeneration());
                assertEquals("hello waiting-eds", remote.hello("waiting-eds"));
                // The alternate IPv6 address belongs to the same endpoint. Only the primary TCP
                // address is dialed by the current Triple transport.
                ClusterLoadAssignment.Builder dualStack =
                        ads.endpoints.toBuilder().setClusterName(replacement);
                dualStack
                        .getEndpointsBuilder(0)
                        .getLbEndpointsBuilder(0)
                        .getEndpointBuilder()
                        .addAdditionalAddressesBuilder()
                        .getAddressBuilder()
                        .getSocketAddressBuilder()
                        .setAddress("2001:db8::1")
                        .setPortValue(1);
                ads.clusterAssignments.put(replacement, dualStack.build());
                ads.delayedAssignments.remove(replacement);
                ads.send(XdsResourceType.EDS.getTypeUrl());
                await(() -> status(discovery, target).getRouteGeneration() > active
                        && directory.getAllInvokers().size() == 1);
                assertNull(status(discovery, target).getWaitingFor());
                assertEquals("hello replaced", remote.hello("replaced"));
                ads.clusterAssignments.remove(replacement);
                ads.endpoints();
                await(() -> directory.getAllInvokers().isEmpty());
            } finally {
                directory.destroy();
                registry.destroy();
                businessExporter.unexport();
                exporter.unexport();
            }

        } finally {
            protocol.destroy();
            framework.destroy();
        }
    }

    @Test
    void eachInstanceSuppliesItsOwnMetadataWithoutRevisionsAndEmptyRemovesAddresses() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-test"));
        try (Ads ads = new Ads()) {
            AtomicInteger reads = new AtomicInteger();
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application, ads.registry(application), (endpoint, metadataEndpoint, options) -> {
                        reads.incrementAndGet();
                        assertEquals("provider-app", options.application);
                        MetadataInfo info = metadata(endpoint.getHost().endsWith("1") ? "First" : "Second");
                        info.getServices()
                                .put(
                                        "wrongProtocol",
                                        new MetadataInfo.ServiceInfo(
                                                "Wrong", null, null, "dubbo", 17070, "Wrong", Collections.emptyMap()));
                        info.getServices()
                                .put(
                                        "wrongPort",
                                        new MetadataInfo.ServiceInfo(
                                                "WrongPort",
                                                null,
                                                null,
                                                "tri",
                                                18080,
                                                "WrongPort",
                                                Collections.emptyMap()));
                        return info;
                    });
            try {
                URL reference = reference(application, "First");
                URL binding = discovery.bindReference(reference);
                assertEquals("tri://echo.test.svc.cluster.local:7070", binding.getParameter("provided-by"));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> discovery.bindReference(reference.addParameter("xds.metadata.application", "other")));
                ServiceInstancesChangedListener listener =
                        discovery.createListener(Collections.singleton(binding.getParameter("provided-by")));
                BlockingQueue<List<URL>> notifications = new LinkedBlockingQueue<>();
                listener.addListenerAndNotify(reference, notifyListener(reference, notifications));
                discovery.addServiceInstancesChangedListener(listener);
                ads.endpoints("127.0.0.1", "127.0.0.2");
                await(() -> discovery
                                .getInstances(binding.getParameter("provided-by"))
                                .size()
                        == 2);
                assertEquals(2, reads.get());
                List<URL> addresses = takeMatching(notifications, false);
                assertEquals(1, addresses.size());
                assertEquals("127.0.0.1", addresses.get(0).getHost());
                assertEquals(17070, addresses.get(0).getPort());
                assertEquals("tri", addresses.get(0).getProtocol());
                assertNotNull(addresses.get(0).getAttribute(XdsEndpoint.ATTRIBUTE));
                assertNull(((InstanceAddressURL) addresses.get(0))
                        .getInstance()
                        .getMetadata()
                        .get("dubbo.metadata.revision"));
                discovery.bindReference(reference.setPath("Second"));
                assertEquals(2, reads.get());
                ads.endpoints();
                await(() -> discovery
                        .getInstances(binding.getParameter("provided-by"))
                        .isEmpty());
                assertEquals("empty", takeMatching(notifications, true).get(0).getProtocol());
                listener.destroy();
                await(() -> discovery.getServices().isEmpty());
            } finally {
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void stalledDiscoveryDoesNotAccumulateAnAdsBurstOnItsStateQueue() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-flow"));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Ads ads = new Ads()) {
            ads.endpoints("127.0.0.1");
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application, ads.registry(application), (endpoint, metadataEndpoint, options) -> metadata("First"));
            try {
                String target =
                        discovery.bindReference(reference(application, "First")).getParameter("provided-by");
                await(() -> !discovery.getInstances(target).isEmpty());
                await(() -> discovery.inspectAdsFlowControl().get("pendingResponses") == 0);
                ScheduledThreadPoolExecutor state = (ScheduledThreadPoolExecutor) field(discovery, "state");
                state.execute(() -> {
                    entered.countDown();
                    awaitIgnoringInterrupts(release);
                });
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                long before = discovery.inspectAdsFlowControl().get("receivedResponses");
                for (int i = 2; i <= 33; i++) ads.endpoints("127.0.0." + i);
                ads.endpoints();
                await(() -> discovery.inspectAdsFlowControl().get("pendingDiscoveryUpdates") == 1);
                assertFalse(ads.emptyAccepted.await(250, TimeUnit.MILLISECONDS));
                Map<String, Long> blocked = discovery.inspectAdsFlowControl();
                assertEquals(before + 1, blocked.get("receivedResponses"));
                assertEquals(1L, blocked.get("pendingDiscoveryUpdates"));
                assertEquals(1L, blocked.get("pendingResponses"));
                release.countDown();
                assertTrue(ads.emptyAccepted.await(5, TimeUnit.SECONDS));
                await(() -> status(discovery, target).getDiscoveredEndpoints() == 0);
                await(() -> discovery.inspectAdsFlowControl().get("pendingResponses") == 0);
                Map<String, Long> drained = discovery.inspectAdsFlowControl();
                assertEquals(before + 33, drained.get("receivedResponses"));
                assertEquals(0L, drained.get("pendingDiscoveryUpdates"));
                assertEquals(0L, drained.get("pendingResponseBytes"));
                assertTrue(drained.get("maxProcessingMillis") >= 200);
            } finally {
                release.countDown();
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void metadataCompletingAfterRemovalCannotResurrectAnEndpoint() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-test"));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application, ads.registry(application), (endpoint, metadataEndpoint, options) -> {
                        started.countDown();
                        while (true) {
                            try {
                                finish.await();
                                break;
                            } catch (InterruptedException ignored) {
                                /* Simulate a transport completing after cancellation. */
                            }
                        }
                        completed.countDown();
                        return metadata("First");
                    });
            try {
                URL bound = discovery.bindReference(reference(application, "First"));
                ads.endpoints("127.0.0.1");
                assertTrue(started.await(5, TimeUnit.SECONDS));
                ads.endpoints();
                assertTrue(ads.emptyAccepted.await(5, TimeUnit.SECONDS));
                await(() -> status(discovery, bound.getParameter("provided-by")).getDiscoveredEndpoints() == 0);
                finish.countDown();
                assertTrue(completed.await(5, TimeUnit.SECONDS));
                await(() -> discovery.getDiscardedMetadataResults() == 1);
                assertTrue(discovery
                        .getInstances(bound.getParameter("provided-by"))
                        .isEmpty());
            } finally {
                finish.countDown();
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void aFailedRefreshKeepsOnlyUnexpiredSameInstanceMetadata() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-test"));
        try (Ads ads = new Ads()) {
            AtomicInteger reads = new AtomicInteger();
            URL registry = ads.registry(application)
                    .addParameter("xds.metadata.ttl", "1500")
                    .addParameter("xds.metadata.refresh", "500");
            XdsServiceDiscovery discovery =
                    new XdsServiceDiscovery(application, registry, (endpoint, metadataEndpoint, options) -> {
                        if (reads.incrementAndGet() > 1) {
                            throw new IllegalStateException("metadata unavailable");
                        }
                        return metadata("First");
                    });
            try {
                URL bound = discovery.bindReference(reference(application, "First"));
                String target = bound.getParameter("provided-by");
                ads.endpoints("127.0.0.1");
                await(() -> discovery.getInstances(target).size() == 1);
                await(() -> reads.get() >= 2);
                assertEquals(1, discovery.getInstances(target).size());
                await(() -> discovery.getInstances(target).isEmpty());
                assertEquals(1, status(discovery, target).getDiscoveredEndpoints());
                assertNotNull(status(discovery, target).getLastError());
            } finally {
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void targetIncludesProtocolPortAndCanonicalKubernetesHostname() {
        assertEquals(
                new DiscoveryTarget("echo.test.svc.cluster.local", 7070, "tri"),
                DiscoveryTarget.kubernetes("echo.test", "unused", "cluster.local", 7070, "tri"));
        assertNotEquals(
                new DiscoveryTarget("echo.test.svc.cluster.local", 7070, "tri"),
                new DiscoveryTarget("echo.test.svc.cluster.local", 20880, "dubbo"));
        assertNotEquals(
                new DiscoveryTarget("echo.test.svc.cluster.local", 7070, "tri"),
                new DiscoveryTarget("echo.test.svc.cluster.local", 7070, "dubbo"));
        assertNotEquals(
                new DiscoveryTarget("echo.test.svc.cluster.local", 7070, "tri"),
                new DiscoveryTarget("echo.test.svc.cluster.local", 7071, "tri"));
        assertThrows(
                IllegalArgumentException.class,
                () -> DiscoveryTarget.kubernetes("echo", "", "cluster.local", 7070, "tri"));
    }

    public interface Business {
        String hello(String value);
    }

    private static Struct membership(String target, String revision, String first, String second) {
        Struct.Builder members = Struct.newBuilder();
        if (first != null) members.putFields(XdsEndpoint.endpointKey("127.0.0.1", 17070), string(first));
        if (second != null) members.putFields(XdsEndpoint.endpointKey("127.0.0.2", 17070), string(second));
        Struct hints = Struct.newBuilder()
                .putFields("authority", string(revision + revision))
                .putFields(
                        "generation", string((first == null ? revision : first) + (second == null ? revision : second)))
                .putFields("members", Value.newBuilder().setStructValue(members).build())
                .putFields("application", string("provider-app"))
                .putFields(
                        "revisions",
                        Value.newBuilder()
                                .setListValue(ListValue.newBuilder().addValues(string(revision)))
                                .build())
                .build();
        Struct binding = Struct.newBuilder()
                .putFields("application", string("provider-app"))
                .putFields("target", string(target))
                .putFields(
                        "contract",
                        Value.newBuilder()
                                .setStructValue(Struct.newBuilder()
                                        .putFields("interface", string("First"))
                                        .putFields("protocol", string("tri")))
                                .build())
                .build();
        return Struct.newBuilder()
                .putFields(
                        "bindings",
                        Value.newBuilder()
                                .setListValue(ListValue.newBuilder()
                                        .addValues(Value.newBuilder().setStructValue(binding)))
                                .build())
                .putFields(
                        "revisionSupport", Value.newBuilder().setBoolValue(true).build())
                .putFields(
                        "metadataRevisions",
                        Value.newBuilder()
                                .setStructValue(Struct.newBuilder()
                                        .putFields(
                                                target,
                                                Value.newBuilder()
                                                        .setStructValue(hints)
                                                        .build()))
                                .build())
                .build();
    }

    private static Value string(String s) {
        return Value.newBuilder().setStringValue(s).build();
    }

    @Test
    void scaleRollAndReuseReconfirmOnlyChangedReplicasEvenWithoutAdsUpdates() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel app = framework.newApplication();
        app.getApplicationConfigManager().setApplication(new ApplicationConfig(app, "order"));
        String target = "tri://echo.test.svc.cluster.local:7070";
        MetadataInfo info = metadata("First");
        String rev = info.calAndGetRevision();
        String a = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String b = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        AtomicReference<Struct> response = new AtomicReference<>(membership(target, rev, a, null));
        TestWorkloadAgent.install(app, "unused", ignored -> response.get());
        new ManagedDeployment().onInitialize(app);
        ManagedWorkload workload = ManagedWorkload.get(app);
        URL reference = reference(app, "First");
        AtomicInteger first = new AtomicInteger(), second = new AtomicInteger();
        AtomicBoolean denied = new AtomicBoolean();
        try (Ads ads = new Ads()) {
            workload.watch(reference, ignored -> {});
            await(() -> workload.revisions(DiscoveryTarget.parse(target)) != null);
            XdsServiceDiscovery discovery =
                    new XdsServiceDiscovery(app, ads.registry(app), (endpoint, metadataEndpoint, options) -> {
                        if (endpoint.getHost().endsWith("1")) {
                            first.incrementAndGet();
                            if (denied.get()) throw new SecurityException();
                        } else second.incrementAndGet();
                        return info;
                    });
            try {
                discovery.bindReference(reference);
                ads.endpoints("127.0.0.1");
                await(() -> status(discovery, target).getAvailableInstances() == 1);
                response.set(membership(target, rev, a, b));
                workload.watch(reference, ignored -> {});
                await(() -> workload.revisions(DiscoveryTarget.parse(target))
                        .sameMember(
                                workload.revisions(DiscoveryTarget.parse(target)),
                                XdsEndpoint.endpointKey("127.0.0.2", 17070)));
                ads.endpoints("127.0.0.1", "127.0.0.2");
                await(() -> status(discovery, target).getAvailableInstances() == 2);
                assertEquals(1, first.get());
                denied.set(true);
                response.set(membership(target, rev, b, b));
                workload.watch(reference, ignored -> {});
                await(() -> status(discovery, target).getAvailableInstances() == 1 && first.get() >= 2);
                assertEquals("127.0.0.2", discovery.getInstances(target).get(0).getHost());
                assertEquals(1, second.get());
                denied.set(false);
                response.set(membership(target, rev, a, b));
                workload.watch(reference, ignored -> {});
                await(() -> status(discovery, target).getAvailableInstances() == 2);
                ads.endpoints("127.0.0.2");
                await(() -> status(discovery, target).getAvailableInstances() == 1);
                assertEquals(1, second.get());
            } finally {
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void oneInstanceSuccessCannotEraseAnotherInstancesMetadataDenial() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-diagnostics"));
        AtomicBoolean denied = new AtomicBoolean(true);
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application, ads.registry(application), (endpoint, metadataEndpoint, options) -> {
                        if (endpoint.getHost().endsWith("1") && denied.get())
                            throw TriRpcStatus.fromCode(TriRpcStatus.Code.PERMISSION_DENIED)
                                    .asException();
                        return metadata("First");
                    });
            try {
                URL reference = reference(application, "First");
                discovery.bindReference(reference);
                String target = discovery.getServices().iterator().next();
                ads.endpoints("127.0.0.1", "127.0.0.2");
                await(() -> status(discovery, target).getMetadataFailures() > 0
                        && status(discovery, target).getMetadataSuccesses() > 0);
                XdsServiceDiscovery.TargetStatus failed = status(discovery, target);
                assertEquals(1, failed.getAvailableInstances());
                assertEquals(1, failed.getMetadataFailureStatuses().size());
                assertTrue(failed.getMetadataFailureStatuses().containsValue("PERMISSION_DENIED"));
                assertThrows(UnsupportedOperationException.class, () -> failed.getMetadataFailureStatuses()
                        .clear());
                denied.set(false);
                await(() -> status(discovery, target).getAvailableInstances() == 2);
                assertTrue(
                        status(discovery, target).getMetadataFailureStatuses().isEmpty());
                assertTrue(status(discovery, target).getMetadataFailureCauses().isEmpty());
                assertTrue(status(discovery, target).getMetadataFailures() >= failed.getMetadataFailures());
                assertTrue(status(discovery, target).getMetadataSuccesses() > failed.getMetadataSuccesses());
            } finally {
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void metadataTlsCausesAreSafeIsolatedImmutableAndClearedAfterRecovery() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-diagnostics"));
        AtomicBoolean failed = new AtomicBoolean(true);
        SSLHandshakeException tls = new SSLHandshakeException("credential-secret");
        tls.initCause(new KeyStoreException("private-key-secret"));
        RuntimeException wrapped = new RuntimeException("metadata-payload-secret", tls);
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application, ads.registry(application), (endpoint, metadataEndpoint, options) -> {
                        if (endpoint.getHost().endsWith("1") && failed.get()) throw wrapped;
                        return metadata("First");
                    });
            try {
                discovery.bindReference(reference(application, "First"));
                String target = discovery.getServices().iterator().next();
                ads.endpoints("127.0.0.1", "127.0.0.2");
                await(() -> status(discovery, target).getMetadataFailures() > 0
                        && status(discovery, target).getMetadataSuccesses() > 0);
                XdsServiceDiscovery.TargetStatus before = status(discovery, target);
                assertEquals(1, before.getAvailableInstances());
                assertEquals(1, before.getMetadataFailureCauses().size());
                String identity =
                        before.getMetadataFailureStatuses().keySet().iterator().next();
                List<String> causes = before.getMetadataFailureCauses().get(identity);
                assertEquals(
                        Arrays.asList(
                                RuntimeException.class.getName(),
                                SSLHandshakeException.class.getName(),
                                KeyStoreException.class.getName()),
                        causes);
                assertFalse(before.getMetadataFailureCauses().toString().contains("secret"));
                assertThrows(UnsupportedOperationException.class, () -> before.getMetadataFailureCauses()
                        .clear());
                assertThrows(UnsupportedOperationException.class, causes::clear);
                failed.set(false);
                await(() -> status(discovery, target).getAvailableInstances() == 2);
                XdsServiceDiscovery.TargetStatus recovered = status(discovery, target);
                assertTrue(recovered.getMetadataFailureStatuses().isEmpty());
                assertTrue(recovered.getMetadataFailureCauses().isEmpty());
                assertEquals(before.getMetadataFailures(), recovered.getMetadataFailures());
                assertTrue(recovered.getMetadataSuccesses() > before.getMetadataSuccesses());
                assertEquals(3, causes.size());
                ads.endpoints();
                await(() -> status(discovery, target).getDiscoveredEndpoints() == 0);
                failed.set(true);
                ads.endpoints("127.0.0.1");
                await(() ->
                        !status(discovery, target).getMetadataFailureCauses().isEmpty());
                ads.endpoints();
                await(() -> status(discovery, target).getDiscoveredEndpoints() == 0);
                assertTrue(status(discovery, target).getMetadataFailureCauses().isEmpty());
            } finally {
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void metadataCauseDiagnosticsBoundDeepChainsAndStopCycles() {
        Throwable deep = new KeyStoreException("private-key-secret");
        for (int i = 0; i < 20; i++) deep = new RuntimeException("credential-secret", deep);
        assertEquals(8, XdsServiceDiscovery.failureCauses(deep).size());
        RuntimeException first = new RuntimeException("metadata-payload-secret");
        RuntimeException second = new RuntimeException("credential-secret");
        first.initCause(second);
        second.initCause(first);
        assertEquals(
                Arrays.asList(RuntimeException.class.getName(), RuntimeException.class.getName()),
                XdsServiceDiscovery.failureCauses(first));
        assertTrue(XdsServiceDiscovery.failureCauses(null).isEmpty());
    }

    @Test
    void jitterIsBoundedAndRefreshIsStrictlyBeforeTtlIncludingEqualIntervals() {
        for (double sample : new double[] {0, 0.5, 1}) {
            for (long ttl : new long[] {1, 2, 10, 1000, 60_000}) {
                long delay = XdsServiceDiscovery.refreshDelay(ttl, ttl, sample);
                assertTrue(delay >= 0 && delay < ttl);
            }
            assertTrue(XdsServiceDiscovery.refreshDelay(60_000, 30_000, sample) >= 24_000);
            assertTrue(XdsServiceDiscovery.refreshDelay(60_000, 30_000, sample) <= 30_000);
            for (int failures = 1; failures <= 5; failures++) {
                long base = 1000L << (failures - 1);
                long delay = XdsServiceDiscovery.retryDelay(failures, sample);
                assertTrue(delay >= base * 0.8 && delay <= base * 1.2 && delay <= 30_000);
            }
        }
        assertNotEquals(XdsServiceDiscovery.retryDelay(2, 0), XdsServiceDiscovery.retryDelay(2, 1));
        assertNotEquals(
                XdsServiceDiscovery.refreshDelay(1000, 1000, 0), XdsServiceDiscovery.refreshDelay(1000, 1000, 1));
    }

    @Test
    void equalRefreshAndTtlRefreshesSuccessfullyBeforeExpiry() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-refresh"));
        AtomicInteger reads = new AtomicInteger();
        AtomicBoolean expiredBeforeRefresh = new AtomicBoolean();
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery[] holder = new XdsServiceDiscovery[1];
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application,
                    ads.registry(application)
                            .addParameter("xds.metadata.ttl", "1000")
                            .addParameter("xds.metadata.refresh", "1000"),
                    (endpoint, metadataEndpoint, options) -> {
                        if (reads.incrementAndGet() > 1
                                && holder[0]
                                        .getInstances(endpoint.getTarget().toString())
                                        .isEmpty()) expiredBeforeRefresh.set(true);
                        return metadata("First");
                    });
            holder[0] = discovery;
            try {
                discovery.bindReference(reference(application, "First"));
                ads.endpoints("127.0.0.1");
                await(() -> reads.get() >= 3);
                assertFalse(expiredBeforeRefresh.get());
                assertEquals(
                        1,
                        discovery
                                .getInstances(discovery.getServices().iterator().next())
                                .size());
            } finally {
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void largeSlowAndFailingTargetsCannotQueueThousandsOrStarveANormalTarget() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-fairness"));
        Semaphore largePermits = new Semaphore(0);
        BlockingQueue<String> attempts = new LinkedBlockingQueue<>();
        AtomicInteger normalReads = new AtomicInteger();
        try (Ads ads = new Ads()) {
            String largeCluster = "outbound|7070||echo.test.svc.cluster.local";
            String normalCluster = "outbound|7071||echo.test.svc.cluster.local";
            String failedCluster = "outbound|7072||echo.test.svc.cluster.local";
            ads.clusters = Arrays.asList(largeCluster, normalCluster, failedCluster);
            ads.listenerRoutes.put("echo.test.svc.cluster.local:7070", route(largeCluster));
            ads.listenerRoutes.put("echo.test.svc.cluster.local:7071", route(normalCluster));
            ads.listenerRoutes.put("echo.test.svc.cluster.local:7072", route(failedCluster));
            ads.clusterAssignments.put(normalCluster, assignment(normalCluster, "127.1.0.1"));
            ads.clusterAssignments.put(failedCluster, assignment(failedCluster, "127.2.0.1"));
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application,
                    ads.registry(application)
                            .addParameter("xds.metadata.concurrency", "1")
                            .addParameter("xds.metadata.ttl", "3000")
                            .addParameter("xds.metadata.refresh", "200"),
                    (endpoint, metadataEndpoint, options) -> {
                        int port = endpoint.getTarget().getServicePort();
                        if (port == 7070) {
                            attempts.add("large");
                            largePermits.acquire();
                        } else if (port == 7071) {
                            normalReads.incrementAndGet();
                            attempts.add("normal");
                        } else {
                            attempts.add("failed");
                            throw new IllegalStateException("unavailable");
                        }
                        return metadata("First");
                    });
            try {
                String large =
                        discovery.bindReference(reference(application, "First")).getParameter("provided-by");
                String[] hosts = new String[2048];
                for (int i = 0; i < hosts.length; i++) hosts[i] = "10.0." + (i / 256) + "." + (i % 256);
                ads.endpoints(hosts);
                assertEquals("large", attempts.poll(5, TimeUnit.SECONDS));
                XdsServiceDiscovery.MetadataSchedulerStatus before = scheduler(discovery);
                assertEquals(2047, before.getPendingEndpoints());
                assertEquals(1, before.getSubmittedTasks());
                assertEquals(0, before.getQueuedTasks());
                assertEquals(0, before.getRejectedTasks());
                assertEquals(2047, before.getPendingEndpointsByTarget().get(large));
                assertThrows(UnsupportedOperationException.class, () -> before.getPendingEndpointsByTarget()
                        .clear());
                String normal = discovery
                        .bindReference(reference(application, "First").addParameter("provider-port", "7071"))
                        .getParameter("provided-by");
                String failed = discovery
                        .bindReference(reference(application, "First").addParameter("provider-port", "7072"))
                        .getParameter("provided-by");
                await(() -> status(discovery, normal).getDiscoveredEndpoints() == 1
                        && status(discovery, failed).getDiscoveredEndpoints() == 1);
                // At worst one existing-target turn precedes a newly bound target.
                largePermits.release();
                assertEquals("large", attempts.poll(5, TimeUnit.SECONDS));
                largePermits.release();
                assertEquals("normal", attempts.poll(5, TimeUnit.SECONDS));
                assertEquals("failed", attempts.poll(5, TimeUnit.SECONDS));
                assertEquals("large", attempts.poll(5, TimeUnit.SECONDS));
                await(() -> discovery.getInstances(normal).size() == 1);
                assertEquals(1, status(discovery, failed).getMetadataFailures());
                assertEquals(2047, before.getPendingEndpointsByTarget().get(large));
                // Keep the large target continuously pending while normal refreshes are due.
                for (int refresh = 0; refresh < 3; refresh++) {
                    makeDue(discovery, normal);
                    makeDue(discovery, failed);
                    int previous = normalReads.get();
                    largePermits.release();
                    String attempt;
                    do {
                        attempt = attempts.poll(5, TimeUnit.SECONDS);
                        assertNotNull(attempt);
                    } while (!"large".equals(attempt));
                    assertTrue(normalReads.get() > previous);
                    XdsServiceDiscovery.MetadataSchedulerStatus current = scheduler(discovery);
                    assertTrue(current.getSubmittedTasks() <= 1);
                    assertEquals(0, current.getQueuedTasks());
                    assertEquals(0, current.getRejectedTasks());
                    assertEquals(1, discovery.getInstances(normal).size());
                }
                assertEquals(1, ((ThreadPoolExecutor) field(discovery, "workers")).getLargestPoolSize());
            } finally {
                largePermits.release(4096);
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void removalPhysicallyDrainsCancelledQueuedTasksAndSnapshotsDoNotChange() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-cancellation"));
        CountDownLatch workerGate = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application,
                    ads.registry(application).addParameter("xds.metadata.concurrency", "2"),
                    (endpoint, metadataEndpoint, options) -> {
                        reads.incrementAndGet();
                        return metadata("First");
                    });
            ThreadPoolExecutor workers = (ThreadPoolExecutor) field(discovery, "workers");
            workers.setThreadFactory(task -> {
                Thread thread = new Thread(() -> {
                    try {
                        workerGate.await();
                    } catch (InterruptedException ignored) {
                        return;
                    }
                    task.run();
                });
                thread.setDaemon(true);
                return thread;
            });
            workers.prestartAllCoreThreads();
            try {
                String target =
                        discovery.bindReference(reference(application, "First")).getParameter("provided-by");
                ads.endpoints("127.0.0.1", "127.0.0.2", "127.0.0.3");
                await(() -> scheduler(discovery).getQueuedTasks() == 2);
                XdsServiceDiscovery.MetadataSchedulerStatus before = scheduler(discovery);
                assertEquals(2, before.getSubmittedTasks());
                assertEquals(0, reads.get());
                assertEquals(1, before.getPendingEndpoints());
                ads.endpoints();
                await(() -> status(discovery, target).getDiscoveredEndpoints() == 0);
                XdsServiceDiscovery.MetadataSchedulerStatus removed = scheduler(discovery);
                assertEquals(0, removed.getQueuedTasks());
                assertEquals(0, removed.getSubmittedTasks());
                assertEquals(0, removed.getPendingEndpoints());
                assertEquals(2, removed.getCancelledTasks());
                assertEquals(2, before.getQueuedTasks());
                assertEquals(0, before.getCancelledTasks());
                workerGate.countDown();
                ads.endpoints("127.0.0.1");
                await(() -> discovery.getInstances(target).size() == 1);
                assertEquals(1, reads.get());
                assertEquals(0, discovery.getDiscardedMetadataResults());
                assertEquals(2, workers.getCorePoolSize());
                assertEquals(2, workers.getMaximumPoolSize());
                assertTrue(workers.getLargestPoolSize() <= 2);
            } finally {
                workerGate.countDown();
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void securityContextReplacementDiscardsLateOldMetadataAndRetainsCapacityUntilExit() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-security-context"));
        CountDownLatch oldStarted = new CountDownLatch(1);
        CountDownLatch oldFinish = new CountDownLatch(1);
        CountDownLatch replacementStarted = new CountDownLatch(1);
        CountDownLatch replacementFinish = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application,
                    ads.registry(application).addParameter("xds.metadata.concurrency", "1"),
                    (endpoint, metadataEndpoint, options) -> {
                        if (reads.incrementAndGet() == 1) {
                            oldStarted.countDown();
                            awaitIgnoringInterrupts(oldFinish);
                            return metadata("Old");
                        }
                        replacementStarted.countDown();
                        replacementFinish.await();
                        return metadata("New");
                    });
            try {
                String target =
                        discovery.bindReference(reference(application, "First")).getParameter("provided-by");
                ads.endpoints("127.0.0.1");
                assertTrue(oldStarted.await(5, TimeUnit.SECONDS));
                Object binding = ((Map<?, ?>) field(discovery, "bindings")).get(target);
                Snapshot original = (Snapshot) field(binding, "snapshot");
                Cluster cluster = original.getClusters().values().iterator().next();
                // Direct snapshot injection isolates discovery's context-generation check from
                // graph/TLS validation owned by another lane; the fetcher never loads credentials.
                Cluster changed = cluster.toBuilder()
                        .setTransportSocket(TransportSocket.newBuilder().setName("new-security-context"))
                        .build();
                Snapshot replacement = snapshot(
                        original.getTarget(),
                        changed,
                        original.getEndpoints().values().iterator().next());
                update(discovery, binding, replacement);
                XdsServiceDiscovery.MetadataSchedulerStatus cancelled = scheduler(discovery);
                assertEquals(1, cancelled.getCancelledTasks());
                assertEquals(1, cancelled.getSubmittedTasks());
                assertEquals(1, cancelled.getActiveTasks());
                assertEquals(1, cancelled.getPendingEndpoints());
                assertEquals(1, reads.get());
                oldFinish.countDown();
                assertTrue(replacementStarted.await(5, TimeUnit.SECONDS));
                await(() -> discovery.getDiscardedMetadataResults() == 1);
                assertTrue(discovery.getInstances(target).isEmpty());
                replacementFinish.countDown();
                await(() -> discovery.getInstances(target).size() == 1);
                assertEquals(1, status(discovery, target).getMetadataSuccesses());
                assertEquals(2, reads.get());
            } finally {
                oldFinish.countDown();
                replacementFinish.countDown();
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void aQueuedDiagnosticSnapshotCompletesWhenDiscoveryIsDestroyed() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-snapshot-shutdown"));
        CountDownLatch stateBlocked = new CountDownLatch(1);
        CountDownLatch releaseState = new CountDownLatch(1);
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application, ads.registry(application), (endpoint, metadataEndpoint, options) -> metadata("First"));
            try {
                ((ScheduledThreadPoolExecutor) field(discovery, "state")).execute(() -> {
                    stateBlocked.countDown();
                    try {
                        releaseState.await();
                    } catch (InterruptedException ignored) {
                        // shutdownNow discards the queued diagnostic runnable, not its public future.
                    }
                });
                assertTrue(stateBlocked.await(5, TimeUnit.SECONDS));
                java.util.concurrent.CompletableFuture<XdsServiceDiscovery.MetadataSchedulerStatus> pending =
                        discovery.inspectMetadataScheduler();
                discovery.destroy();
                assertEquals(0, pending.get(5, TimeUnit.SECONDS).getPendingEndpoints());
                assertTrue(discovery
                        .inspectMetadataScheduler()
                        .get(5, TimeUnit.SECONDS)
                        .getPendingEndpointsByTarget()
                        .isEmpty());
            } finally {
                releaseState.countDown();
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void diagnosticAdmissionAndCancellationBoundTheStateQueue() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-diagnostic-admission"));
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application, ads.registry(application), (endpoint, metadataEndpoint, options) -> metadata("First"));
            java.util.List<java.util.concurrent.CompletableFuture<?>> pending = new java.util.ArrayList<>();
            try {
                ScheduledThreadPoolExecutor state = (ScheduledThreadPoolExecutor) field(discovery, "state");
                state.execute(() -> {
                    blocked.countDown();
                    awaitIgnoringInterrupts(release);
                });
                assertTrue(blocked.await(5, TimeUnit.SECONDS));
                int baseline = state.getQueue().size();
                for (int i = 0; i < 32; i++) {
                    pending.add(i % 2 == 0 ? discovery.inspectTargets() : discovery.inspectMetadataScheduler());
                }
                assertEquals(baseline + 32, state.getQueue().size());
                java.util.concurrent.ExecutionException rejected = assertThrows(
                        java.util.concurrent.ExecutionException.class,
                        () -> discovery.inspectTargets().get(5, TimeUnit.SECONDS));
                assertInstanceOf(java.util.concurrent.RejectedExecutionException.class, rejected.getCause());
                assertEquals(baseline + 32, state.getQueue().size());
                pending.forEach(query -> assertTrue(query.cancel(false)));
                assertEquals(baseline, state.getQueue().size());
                java.util.concurrent.CompletableFuture<?> admitted = discovery.inspectTargets();
                assertFalse(admitted.isDone());
                assertTrue(admitted.cancel(false));
                assertEquals(baseline, state.getQueue().size());
            } finally {
                pending.forEach(query -> query.cancel(false));
                release.countDown();
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void diagnosticCompletionCancellationAndShutdownRaceWithHandleInstallation() throws Exception {
        List<FrameworkModel> frameworks = new ArrayList<>();
        ExecutorService callers = Executors.newFixedThreadPool(32);
        ExecutorService racers = Executors.newFixedThreadPool(4);
        try (Ads ads = new Ads()) {
            for (int round = 0; round < 12; round++) {
                // Discovery destruction also terminates its framework's metadata cache executor.
                FrameworkModel framework = new FrameworkModel();
                frameworks.add(framework);
                ApplicationModel application = framework.newApplication();
                application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-diagnostic-races"));
                int mode = round % 3;
                HandleInstallationScheduler state = new HandleInstallationScheduler(mode == 0 ? 32 : 8);
                XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                        application,
                        ads.registry(application),
                        (endpoint, metadataEndpoint, options) -> metadata("First"));
                List<Future<CompletableFuture<?>>> calls = new ArrayList<>();
                try {
                    ScheduledThreadPoolExecutor original = (ScheduledThreadPoolExecutor) field(discovery, "state");
                    original.shutdownNow();
                    assertTrue(original.awaitTermination(5, TimeUnit.SECONDS));
                    Field stateField = XdsServiceDiscovery.class.getDeclaredField("state");
                    stateField.setAccessible(true);
                    stateField.set(discovery, state);
                    state.blockState();
                    for (int i = 0; i < 32; i++) {
                        boolean targets = i % 2 == 0;
                        calls.add(callers.submit(
                                () -> targets ? discovery.inspectTargets() : discovery.inspectMetadataScheduler()));
                    }
                    assertTrue(state.scheduled.await(5, TimeUnit.SECONDS), "round " + round);
                    Semaphore slots = (Semaphore) field(discovery, "inspectionSlots");
                    Map<?, ?> closers = (Map<?, ?>) field(discovery, "inspectionClosers");
                    assertEquals(0, slots.availablePermits());
                    assertEquals(32, closers.size());
                    assertEquals(32, state.getQueue().size());
                    Map<CompletableFuture<?>, AtomicInteger> completions = new LinkedHashMap<>();
                    for (Object key : closers.keySet()) {
                        CompletableFuture<?> query = (CompletableFuture<?>) key;
                        AtomicInteger count = new AtomicInteger();
                        completions.put(query, count);
                        query.whenComplete((value, error) -> count.incrementAndGet());
                    }
                    assertEquals(32, completions.size());
                    if (mode != 1) {
                        state.releaseState.countDown();
                        assertTrue(state.completed.await(5, TimeUnit.SECONDS));
                        assertEquals(
                                mode == 0 ? 32 : 8,
                                completions.keySet().stream()
                                        .filter(CompletableFuture::isDone)
                                        .count());
                    }
                    if (mode == 1) {
                        List<Future<?>> cancellations = new ArrayList<>();
                        for (CompletableFuture<?> query : completions.keySet()) {
                            cancellations.add(racers.submit(() -> assertTrue(query.cancel(false))));
                        }
                        for (Future<?> cancellation : cancellations) cancellation.get(5, TimeUnit.SECONDS);
                        assertEquals(32, slots.availablePermits());
                        assertTrue(closers.isEmpty());
                        // The real handles are queued but have not yet been installed in inspection().
                        assertEquals(32, state.getQueue().size());
                    } else if (mode == 2) {
                        int cancelled = 0;
                        for (CompletableFuture<?> query : completions.keySet()) {
                            if (!query.isDone() && cancelled < 8) {
                                assertTrue(query.cancel(false));
                                cancelled++;
                            }
                        }
                        assertEquals(8, cancelled);
                        assertEquals(16, slots.availablePermits());
                        assertEquals(16, closers.size());
                    } else {
                        assertEquals(32, slots.availablePermits());
                        assertTrue(closers.isEmpty());
                    }
                    CountDownLatch ready = new CountDownLatch(4);
                    CountDownLatch race = new CountDownLatch(1);
                    List<Future<?>> racing = new ArrayList<>();
                    for (Runnable action : Arrays.<Runnable>asList(
                            () -> completions.keySet().forEach(query -> query.cancel(false)),
                            () -> {
                                try {
                                    discovery.destroy();
                                } catch (Exception error) {
                                    throw new AssertionError(error);
                                }
                            },
                            state.installHandles::countDown,
                            () -> {
                                state.releaseState.countDown();
                                state.releaseCompletion.countDown();
                            })) {
                        racing.add(racers.submit(() -> {
                            ready.countDown();
                            awaitIgnoringInterrupts(race);
                            action.run();
                        }));
                    }
                    try {
                        assertTrue(ready.await(5, TimeUnit.SECONDS));
                    } finally {
                        race.countDown();
                    }
                    for (Future<?> racer : racing) racer.get(5, TimeUnit.SECONDS);
                    for (Future<CompletableFuture<?>> call : calls) {
                        CompletableFuture<?> query = call.get(5, TimeUnit.SECONDS);
                        assertTrue(completions.containsKey(query));
                        assertTrue(query.isDone());
                        if (!query.isCancelled()) assertNotNull(query.get(5, TimeUnit.SECONDS));
                    }
                    assertTrue(state.awaitTermination(5, TimeUnit.SECONDS));
                    assertTrue(state.getQueue().isEmpty());
                    assertTrue(closers.isEmpty());
                    assertEquals(32, state.handles.size());
                    for (ScheduledFuture<?> handle : state.handles) assertTrue(handle.isDone());
                    for (AtomicInteger count : completions.values()) assertEquals(1, count.get());
                    assertEquals(32, slots.availablePermits());
                    assertTrue(slots.tryAcquire(32));
                    assertFalse(slots.tryAcquire(), "No duplicate permit release after racing terminal paths");
                    slots.release(32);
                    completions.keySet().forEach(query -> query.cancel(false));
                    discovery.destroy();
                    assertEquals(32, slots.availablePermits());
                    assertTrue(closers.isEmpty());
                    assertTrue(
                            discovery.inspectTargets().get(5, TimeUnit.SECONDS).isEmpty());
                    assertEquals(
                            0,
                            discovery
                                    .inspectMetadataScheduler()
                                    .get(5, TimeUnit.SECONDS)
                                    .getPendingEndpoints());
                    assertEquals(32, slots.availablePermits());
                } finally {
                    state.installHandles.countDown();
                    state.releaseState.countDown();
                    state.releaseCompletion.countDown();
                    discovery.destroy();
                    state.shutdownNow();
                    assertTrue(state.awaitTermination(5, TimeUnit.SECONDS));
                }
            }
        } finally {
            callers.shutdownNow();
            racers.shutdownNow();
            assertTrue(callers.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(racers.awaitTermination(5, TimeUnit.SECONDS));
            frameworks.forEach(FrameworkModel::destroy);
        }
    }

    private static final class HandleInstallationScheduler extends ScheduledThreadPoolExecutor {
        final CountDownLatch scheduled = new CountDownLatch(32);
        final CountDownLatch installHandles = new CountDownLatch(1);
        final CountDownLatch releaseState = new CountDownLatch(1);
        final CountDownLatch releaseCompletion = new CountDownLatch(1);
        final CountDownLatch completed;
        final BlockingQueue<ScheduledFuture<?>> handles = new LinkedBlockingQueue<>();
        private final AtomicInteger executed = new AtomicInteger();
        private final int completionLimit;

        HandleInstallationScheduler(int completionLimit) {
            super(1, task -> {
                Thread thread = new Thread(task, "xds-test-handle-installation");
                thread.setDaemon(true);
                return thread;
            });
            this.completionLimit = completionLimit;
            completed = new CountDownLatch(completionLimit);
            setRemoveOnCancelPolicy(true);
        }

        void blockState() throws Exception {
            CountDownLatch blocked = new CountDownLatch(1);
            super.schedule(
                    () -> {
                        blocked.countDown();
                        awaitIgnoringInterrupts(releaseState);
                    },
                    0,
                    TimeUnit.NANOSECONDS);
            assertTrue(blocked.await(5, TimeUnit.SECONDS));
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            ScheduledFuture<?> handle = super.schedule(
                    () -> {
                        command.run();
                        int count = executed.incrementAndGet();
                        completed.countDown();
                        if (count == completionLimit) awaitIgnoringInterrupts(releaseCompletion);
                    },
                    delay,
                    unit);
            handles.add(handle);
            scheduled.countDown();
            awaitIgnoringInterrupts(installHandles);
            return handle;
        }
    }

    @Test
    void workerBoundsAndRejectionDiagnosticsRemainExplicit() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-admission"));
        try (Ads ads = new Ads()) {
            for (int invalid : new int[] {0, 65}) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new XdsServiceDiscovery(
                                application,
                                ads.registry(application).addParameter("xds.metadata.concurrency", invalid),
                                (endpoint, metadataEndpoint, options) -> metadata("First")));
            }
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application,
                    ads.registry(application).addParameter("xds.metadata.concurrency", "64"),
                    (endpoint, metadataEndpoint, options) -> metadata("First"));
            try {
                ThreadPoolExecutor workers = (ThreadPoolExecutor) field(discovery, "workers");
                assertEquals(64, workers.getCorePoolSize());
                assertEquals(64, workers.getMaximumPoolSize());
                assertEquals(64, scheduler(discovery).getConcurrencyLimit());
                // Force a real executor rejection rather than calling admission deferral a rejection.
                workers.shutdown();
                String target =
                        discovery.bindReference(reference(application, "First")).getParameter("provided-by");
                ads.endpoints("127.0.0.1");
                await(() -> scheduler(discovery).getRejectedTasks() > 0);
                XdsServiceDiscovery.MetadataSchedulerStatus rejected = scheduler(discovery);
                assertTrue(rejected.getRejectedTasks() > 0);
                assertEquals(0, rejected.getSubmittedTasks());
                assertEquals(0, rejected.getQueuedTasks());
                assertEquals(0, rejected.getCancelledTasks());
                assertEquals("MetadataQueueFull", status(discovery, target).getLastError());
                assertTrue(discovery.getInstances(target).isEmpty());
            } finally {
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void tripleRoundRobinAndLeastRequestIgnoreZeroEndpointWeightButBinaryAndRingDoNot() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-weight-discovery"));
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application, ads.registry(application), (endpoint, metadataEndpoint, options) -> metadata("First"));
            try {
                String name = "outbound|7070||echo.test.svc.cluster.local";
                ClusterLoadAssignment.Builder assignment = assignment(name, "127.0.0.1").toBuilder();
                LocalityLbEndpoints.Builder locality = assignment.getEndpoints(0).toBuilder();
                locality.setLbEndpoints(
                        0, locality.getLbEndpoints(0).toBuilder().setLoadBalancingWeight(UInt32Value.of(0)));
                assignment.setEndpoints(0, locality);
                for (String protocol : Arrays.asList("tri", "dubbo")) {
                    URL consumer = reference(application, "First").addParameter("protocol", protocol);
                    String target = discovery.bindReference(consumer).getParameter("provided-by");
                    Object binding = ((Map<?, ?>) field(discovery, "bindings")).get(target);
                    Method addresses = XdsServiceDiscovery.class.getDeclaredMethod(
                            "addresses", Snapshot.class, Supplier.class, binding.getClass());
                    addresses.setAccessible(true);
                    for (Cluster.LbPolicy policy : Arrays.asList(
                            Cluster.LbPolicy.ROUND_ROBIN, Cluster.LbPolicy.LEAST_REQUEST, Cluster.LbPolicy.RING_HASH)) {
                        Cluster cluster = Cluster.newBuilder()
                                .setName(name)
                                .setLbPolicy(policy)
                                .build();
                        Snapshot snapshot = snapshot(
                                new DiscoveryTarget("echo.test.svc.cluster.local", 7070, protocol),
                                cluster,
                                assignment.build());
                        Map<?, ?> found = (Map<?, ?>)
                                addresses.invoke(discovery, snapshot, (Supplier<Snapshot>) () -> snapshot, binding);
                        assertEquals(
                                "tri".equals(protocol) && policy != Cluster.LbPolicy.RING_HASH ? 1 : 0,
                                found.size(),
                                protocol + "/" + policy);
                    }
                }
            } finally {
                discovery.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void doDestroyContinuesWithRemainingClosersAfterFailure() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-destroy-closer-failure"));
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application, ads.registry(application), (endpoint, metadataEndpoint, options) -> metadata("First"));
            IllegalStateException failure = new IllegalStateException("closer failed");
            AtomicInteger invocations = new AtomicInteger();
            Runnable failingCloser = () -> {
                invocations.incrementAndGet();
                throw failure;
            };
            Map<CompletableFuture<?>, Runnable> closers =
                    (Map<CompletableFuture<?>, Runnable>) field(discovery, "inspectionClosers");
            closers.put(new CompletableFuture<>(), failingCloser);
            closers.put(new CompletableFuture<>(), failingCloser);

            IllegalStateException thrown = assertThrows(IllegalStateException.class, discovery::destroy);

            assertSame(failure, thrown);
            assertEquals(2, invocations.get());
            assertTrue(((ScheduledThreadPoolExecutor) field(discovery, "state")).isShutdown());
            assertTrue(((ThreadPoolExecutor) field(discovery, "workers")).isShutdown());
        } finally {
            framework.destroy();
        }
    }

    @Test
    void doDestroyClosesRemainingBindingsAfterOneFails() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-destroy-binding-failure"));
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application, ads.registry(application), (endpoint, metadataEndpoint, options) -> metadata("First"));
            Class<?> bindingClass = Class.forName("org.apache.dubbo.xds.registry.XdsServiceDiscovery$Binding");
            Constructor<?> constructor =
                    bindingClass.getDeclaredConstructor(DiscoveryTarget.class, MetadataEntryConfig.class);
            constructor.setAccessible(true);
            Object failingBinding =
                    constructor.newInstance(new DiscoveryTarget("first.test.svc.cluster.local", 7070, "tri"), null);
            Object healthyBinding =
                    constructor.newInstance(new DiscoveryTarget("second.test.svc.cluster.local", 7070, "tri"), null);
            Field graphField = bindingClass.getDeclaredField("graph");
            graphField.setAccessible(true);
            XdsResourceGraph failingGraph = mock(XdsResourceGraph.class);
            XdsResourceGraph healthyGraph = mock(XdsResourceGraph.class);
            IllegalStateException failure = new IllegalStateException("graph close failed");
            doThrow(failure).when(failingGraph).close();
            graphField.set(failingBinding, failingGraph);
            graphField.set(healthyBinding, healthyGraph);
            Map<String, Object> bindings = (Map<String, Object>) field(discovery, "bindings");
            bindings.put("first", failingBinding);
            bindings.put("second", healthyBinding);

            IllegalStateException thrown = assertThrows(IllegalStateException.class, discovery::destroy);

            assertSame(failure, thrown);
            verify(healthyGraph).close();
            assertTrue(bindings.isEmpty());
            assertTrue(((ScheduledThreadPoolExecutor) field(discovery, "state")).isShutdown());
            assertTrue(((ThreadPoolExecutor) field(discovery, "workers")).isShutdown());
        } finally {
            framework.destroy();
        }
    }

    @Test
    void doDestroyRestoresInterruptFlagWhenAwaitTerminationIsInterrupted() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-destroy-interrupt"));
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application, ads.registry(application), (endpoint, metadataEndpoint, options) -> metadata("First"));
            InterruptedException interrupted = new InterruptedException("interrupted");
            ScheduledThreadPoolExecutor interruptingState = new ScheduledThreadPoolExecutor(1) {
                @Override
                public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
                    throw interrupted;
                }
            };
            ScheduledThreadPoolExecutor originalState = (ScheduledThreadPoolExecutor) field(discovery, "state");
            Field stateField = XdsServiceDiscovery.class.getDeclaredField("state");
            stateField.setAccessible(true);
            stateField.set(discovery, interruptingState);
            try {
                InterruptedException thrown = assertThrows(InterruptedException.class, discovery::destroy);

                assertSame(interrupted, thrown);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
                originalState.shutdownNow();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void doDestroyKeepsInterruptWhenEarlierFailurePresent() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("xds-destroy-interrupt-mixed"));
        try (Ads ads = new Ads()) {
            XdsServiceDiscovery discovery = new XdsServiceDiscovery(
                    application, ads.registry(application), (endpoint, metadataEndpoint, options) -> metadata("First"));
            IllegalStateException earlierFailure = new IllegalStateException("shutdown failed");
            InterruptedException interrupted = new InterruptedException("interrupted");
            ScheduledThreadPoolExecutor interruptingState = new ScheduledThreadPoolExecutor(1) {
                @Override
                public List<Runnable> shutdownNow() {
                    throw earlierFailure;
                }

                @Override
                public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
                    throw interrupted;
                }
            };
            ScheduledThreadPoolExecutor originalState = (ScheduledThreadPoolExecutor) field(discovery, "state");
            Field stateField = XdsServiceDiscovery.class.getDeclaredField("state");
            stateField.setAccessible(true);
            stateField.set(discovery, interruptingState);
            try {
                IllegalStateException thrown = assertThrows(IllegalStateException.class, discovery::destroy);

                assertSame(earlierFailure, thrown);
                assertArrayEquals(new Throwable[] {interrupted}, thrown.getSuppressed());
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
                originalState.shutdownNow();
            }
        } finally {
            framework.destroy();
        }
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        while (true) {
            try {
                latch.await();
                return;
            } catch (InterruptedException ignored) {
                // Deliberately non-cooperative transport, to check actual rather than Future completion.
            }
        }
    }

    private static Object field(Object object, String name) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    private static void update(XdsServiceDiscovery discovery, Object binding, Snapshot snapshot) throws Exception {
        Method update = XdsServiceDiscovery.class.getDeclaredMethod("update", binding.getClass(), Snapshot.class);
        update.setAccessible(true);
        ((ScheduledThreadPoolExecutor) field(discovery, "state"))
                .submit(() -> {
                    update.invoke(discovery, binding, snapshot);
                    return null;
                })
                .get(5, TimeUnit.SECONDS);
    }

    private static void makeDue(XdsServiceDiscovery discovery, String target) throws Exception {
        ((ScheduledThreadPoolExecutor) field(discovery, "state"))
                .submit(() -> {
                    Object binding = ((Map<?, ?>) field(discovery, "bindings")).get(target);
                    for (Object entry : ((Map<?, ?>) field(binding, "entries")).values()) {
                        Field nextAttempt = entry.getClass().getDeclaredField("nextAttempt");
                        nextAttempt.setAccessible(true);
                        nextAttempt.setLong(entry, 0);
                    }
                    return null;
                })
                .get(5, TimeUnit.SECONDS);
    }

    private static Snapshot snapshot(DiscoveryTarget target, Cluster cluster, ClusterLoadAssignment assignment) {
        Snapshot snapshot = mock(Snapshot.class);
        when(snapshot.getTarget()).thenReturn(target);
        when(snapshot.getClusters()).thenReturn(Collections.singletonMap(cluster.getName(), cluster));
        when(snapshot.getEndpoints()).thenReturn(Collections.singletonMap(cluster.getName(), assignment));
        return snapshot;
    }

    private static ClusterLoadAssignment assignment(String name, String... hosts) {
        LocalityLbEndpoints.Builder locality = LocalityLbEndpoints.newBuilder();
        for (String host : hosts)
            locality.addLbEndpoints(LbEndpoint.newBuilder()
                    .setEndpoint(Endpoint.newBuilder()
                            .setAddress(Address.newBuilder()
                                    .setSocketAddress(SocketAddress.newBuilder()
                                            .setAddress(host)
                                            .setPortValue(17070)))));
        return ClusterLoadAssignment.newBuilder()
                .setClusterName(name)
                .addEndpoints(locality)
                .build();
    }

    private static RouteConfiguration route(String cluster) {
        return RouteConfiguration.newBuilder()
                .setName(cluster + "-routes")
                .addVirtualHosts(VirtualHost.newBuilder()
                        .setName("service")
                        .addDomains("*")
                        .addRoutes(Route.newBuilder()
                                .setMatch(RouteMatch.newBuilder().setPrefix("/"))
                                .setRoute(RouteAction.newBuilder().setCluster(cluster))))
                .build();
    }

    private static XdsServiceDiscovery.MetadataSchedulerStatus scheduler(XdsServiceDiscovery discovery) {
        try {
            return discovery.inspectMetadataScheduler().get(5, TimeUnit.SECONDS);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }

    private static MetadataInfo metadata(String name) {
        MetadataInfo info = new MetadataInfo("provider-app");
        MetadataInfo.ServiceInfo service =
                new MetadataInfo.ServiceInfo(name, null, null, "tri", 17070, name, Collections.emptyMap());
        info.getServices().put(service.getMatchKey(), service);
        info.init();
        return info;
    }

    private static URL reference(ApplicationModel app, String name) {
        return URL.valueOf(
                        "consumer://localhost/" + name
                                + "?provided-by=echo&provider-port=7070&provider-namespace=test&protocol=tri&xds.metadata.application=provider-app")
                .setScopeModel(app);
    }

    private static NotifyListener notifyListener(URL consumer, BlockingQueue<List<URL>> queue) {
        return new NotifyListener() {
            public void notify(List<URL> urls) {
                queue.add(urls);
            }

            public URL getConsumerUrl() {
                return consumer;
            }
        };
    }

    private static List<URL> takeMatching(BlockingQueue<List<URL>> queue, boolean empty) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            List<URL> urls = queue.poll(100, TimeUnit.MILLISECONDS);
            if (urls != null
                    && !urls.isEmpty()
                    && empty == "empty".equals(urls.get(0).getProtocol())) {
                return urls;
            }
        }
        throw new AssertionError("No matching address notification");
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean());
    }

    private static XdsServiceDiscovery.TargetStatus status(XdsServiceDiscovery discovery, String target) {
        try {
            return discovery.inspectTargets().get(5, TimeUnit.SECONDS).get(target);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }

    static class Ads extends AggregatedDiscoveryServiceGrpc.AggregatedDiscoveryServiceImplBase
            implements AutoCloseable {
        final Server server;
        final Map<String, List<String>> names = new ConcurrentHashMap<>();
        final AtomicInteger version = new AtomicInteger();
        final AtomicInteger rejected = new AtomicInteger();
        volatile String lastRejection;
        final CountDownLatch emptyAccepted = new CountDownLatch(1);
        volatile StreamObserver<DiscoveryResponse> response;
        volatile ClusterLoadAssignment endpoints;
        int workloadPort = 17070;
        volatile RouteConfiguration routeOverride;
        volatile Duration listenerTimeout;
        final Map<String, Integer> clusterPorts = new ConcurrentHashMap<>();
        final Map<String, RouteConfiguration> listenerRoutes = new ConcurrentHashMap<>();
        final Map<String, RouteConfiguration> routeResources = new ConcurrentHashMap<>();
        final Map<String, Listener> listenerOverrides = new ConcurrentHashMap<>();
        final Map<String, Cluster> clusterOverrides = new ConcurrentHashMap<>();
        final Map<String, ClusterLoadAssignment> clusterAssignments = new ConcurrentHashMap<>();
        final Set<String> emptyClusters = ConcurrentHashMap.newKeySet();
        final Set<String> delayedAssignments = ConcurrentHashMap.newKeySet();
        List<String> clusters = Collections.singletonList("outbound|7070||echo.test.svc.cluster.local");

        Ads(BindableService... additional) throws Exception {
            NettyServerBuilder builder = NettyServerBuilder.forPort(0).addService(this);
            for (BindableService service : additional) builder.addService(service);
            server = builder.build().start();
        }

        URL registry(ApplicationModel application) {
            String bootstrap = "{\"xds_servers\":[{\"server_uri\":\"localhost:" + server.getPort()
                    + "\",\"channel_creds\":[{\"type\":\"insecure\"}],\"server_features\":[\"xds_v3\"]}],\"node\":{\"id\":\"test\"}}";
            return URL.valueOf("xds://localhost?file-cache=false")
                    .addParameter("xds.bootstrap.config", bootstrap)
                    .setScopeModel(application);
        }

        @Override
        public StreamObserver<DiscoveryRequest> streamAggregatedResources(StreamObserver<DiscoveryResponse> observer) {
            response = observer;
            return new StreamObserver<DiscoveryRequest>() {
                public void onNext(DiscoveryRequest request) {
                    if (request.hasErrorDetail()) {
                        rejected.incrementAndGet();
                        lastRejection = request.getErrorDetail().getMessage();
                    }
                    if ("empty".equals(request.getResponseNonce()) && !request.hasErrorDetail()) {
                        emptyAccepted.countDown();
                    }
                    List<String> old = names.put(request.getTypeUrl(), new ArrayList<>(request.getResourceNamesList()));
                    if (old == null || !old.equals(request.getResourceNamesList())) {
                        send(request.getTypeUrl());
                    }
                }

                public void onError(Throwable error) {
                    released(observer);
                }

                public void onCompleted() {
                    released(observer);
                    observer.onCompleted();
                }
            };
        }

        private synchronized void released(StreamObserver<DiscoveryResponse> observer) {
            if (response == observer) {
                // Stream cancellation releases every subscription even if its final request was not delivered.
                names.replaceAll((type, subscriptions) -> Collections.emptyList());
                response = null;
            }
        }

        synchronized void endpoints(String... hosts) {
            LocalityLbEndpoints.Builder locality = LocalityLbEndpoints.newBuilder();
            for (String host : hosts) {
                locality.addLbEndpoints(LbEndpoint.newBuilder()
                        .setEndpoint(Endpoint.newBuilder()
                                .setAddress(Address.newBuilder()
                                        .setSocketAddress(SocketAddress.newBuilder()
                                                .setAddress(host)
                                                .setPortValue(workloadPort)))));
            }
            endpoints = ClusterLoadAssignment.newBuilder()
                    .setClusterName("outbound|7070||echo.test.svc.cluster.local")
                    .addEndpoints(locality)
                    .build();
            send(XdsResourceType.EDS.getTypeUrl());
        }

        synchronized void send(String type) {
            if (response == null || names.get(type) == null || names.get(type).isEmpty()) {
                return;
            }
            DiscoveryResponse.Builder update = DiscoveryResponse.newBuilder()
                    .setTypeUrl(type)
                    .setVersionInfo(Integer.toString(version.incrementAndGet()))
                    .setNonce(type);
            String clusterName = clusters.get(0);
            RouteAction.Builder action = RouteAction.newBuilder();
            if (clusters.size() == 1) {
                action.setCluster(clusterName);
            } else {
                WeightedCluster.Builder weights = WeightedCluster.newBuilder();
                for (String name : clusters) {
                    weights.addClusters(WeightedCluster.ClusterWeight.newBuilder()
                            .setName(name)
                            .setWeight(UInt32Value.of(1)));
                }
                action.setWeightedClusters(weights);
            }
            if (type.equals(XdsResourceType.LDS.getTypeUrl())) {
                RouteConfiguration route = RouteConfiguration.newBuilder()
                        .setName("routes")
                        .addVirtualHosts(VirtualHost.newBuilder()
                                .setName("service")
                                .addDomains("*")
                                .addRoutes(Route.newBuilder()
                                        .setMatch(RouteMatch.newBuilder().setPrefix("/"))
                                        .setRoute(action)))
                        .build();
                if (routeOverride != null) {
                    route = routeOverride;
                }
                for (String name : names.get(type)) {
                    if (listenerOverrides.containsKey(name)) {
                        update.addResources(Any.pack(listenerOverrides.get(name)));
                        continue;
                    }
                    RouteConfiguration selected = listenerRoutes.get(name);
                    if (selected == null && name.equals("echo.test.svc.cluster.local:7070")) {
                        selected = route;
                    }
                    if (selected == null) {
                        continue;
                    }
                    HttpConnectionManager.Builder hcm = HttpConnectionManager.newBuilder()
                            .setRouteConfig(selected)
                            .addHttpFilters(HttpFilter.newBuilder()
                                    .setName("envoy.filters.http.router")
                                    .setTypedConfig(Any.pack(Router.getDefaultInstance())));
                    if (listenerTimeout != null) {
                        hcm.setCommonHttpProtocolOptions(
                                HttpProtocolOptions.newBuilder().setMaxStreamDuration(listenerTimeout));
                    }
                    update.addResources(Any.pack(Listener.newBuilder()
                            .setName(name)
                            .setApiListener(ApiListener.newBuilder().setApiListener(Any.pack(hcm.build())))
                            .build()));
                }
            } else if (type.equals(XdsResourceType.RDS.getTypeUrl())) {
                for (String name : names.get(type)) {
                    RouteConfiguration configured = routeResources.get(name);
                    if (configured != null) update.addResources(Any.pack(configured));
                }
            } else if (type.equals(XdsResourceType.CDS.getTypeUrl())) {
                for (String name : clusters) {
                    if (clusterOverrides.containsKey(name)) {
                        update.addResources(Any.pack(clusterOverrides.get(name)));
                        continue;
                    }
                    update.addResources(Any.pack(Cluster.newBuilder()
                            .setName(name)
                            .setType(Cluster.DiscoveryType.EDS)
                            .setEdsClusterConfig(Cluster.EdsClusterConfig.newBuilder()
                                    .setEdsConfig(ConfigSource.newBuilder()
                                            .setAds(AggregatedConfigSource.getDefaultInstance())
                                            .setResourceApiVersion(ApiVersion.V3)))
                            .build()));
                }
            } else if (type.equals(XdsResourceType.EDS.getTypeUrl()) && endpoints != null) {
                for (String name : clusters) {
                    if (delayedAssignments.contains(name)) continue;
                    ClusterLoadAssignment.Builder assignment =
                            clusterAssignments.getOrDefault(name, endpoints).toBuilder()
                                    .setClusterName(name);
                    if (clusterPorts.containsKey(name)) {
                        LocalityLbEndpoints.Builder locality = assignment.getEndpoints(0).toBuilder();
                        for (int i = 0; i < locality.getLbEndpointsCount(); i++) {
                            LbEndpoint original = locality.getLbEndpoints(i);
                            SocketAddress socket =
                                    original.getEndpoint().getAddress().getSocketAddress();
                            locality.setLbEndpoints(
                                    i,
                                    original.toBuilder()
                                            .setEndpoint(original.getEndpoint().toBuilder()
                                                    .setAddress(Address.newBuilder()
                                                            .setSocketAddress(socket.toBuilder()
                                                                    .setPortValue(clusterPorts.get(name))))));
                        }
                        assignment.setEndpoints(0, locality);
                    }
                    if (emptyClusters.contains(name)) {
                        assignment.clearEndpoints();
                    }
                    update.addResources(Any.pack(assignment.build()));
                }
                if (endpoints.getEndpoints(0).getLbEndpointsCount() == 0) {
                    update.setNonce("empty");
                }
            } else {
                return;
            }
            response.onNext(update.build());
        }

        public void close() throws Exception {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}

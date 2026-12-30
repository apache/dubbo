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
package org.apache.dubbo.xds.test;

import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.MetricsConfig;
import org.apache.dubbo.metrics.collector.MetricsCollector;
import org.apache.dubbo.metrics.model.MetricsCategory;
import org.apache.dubbo.metrics.model.sample.GaugeMetricSample;
import org.apache.dubbo.metrics.model.sample.MetricSample;
import org.apache.dubbo.qos.api.BaseCommand;
import org.apache.dubbo.registry.support.RegistryManager;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.xds.bootstrap.Bootstrapper;
import org.apache.dubbo.xds.client.XdsClient.ResourceMetadata;
import org.apache.dubbo.xds.client.XdsClient.ResourceStatus;
import org.apache.dubbo.xds.client.XdsRuntimePool;
import org.apache.dubbo.xds.registry.XdsRegistry;
import org.apache.dubbo.xds.registry.XdsServiceDiscovery;
import org.apache.dubbo.xds.registry.XdsServiceDiscovery.MetadataSchedulerStatus;
import org.apache.dubbo.xds.tools.GetXdsConfig;
import org.apache.dubbo.xds.tools.XdsMetricsCollector;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.alibaba.fastjson2.JSON;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.apache.dubbo.common.constants.MetricsConstants.TAG_APPLICATION_MODULE;
import static org.apache.dubbo.common.constants.MetricsConstants.TAG_APPLICATION_NAME;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NativeXdsApplicationDiagnosticsTest {
    private static final String SECRET = "native-diagnostics-secret-token";
    private static final String WHOLE_MESSAGE = "IllegalStateException: wholemessage " + SECRET;
    private static final Set<String> SERIES = new HashSet<>(Arrays.asList(
            "dubbo.xds.registries",
            "dubbo.xds.metadata.concurrency",
            "dubbo.xds.metadata.queued",
            "dubbo.xds.metadata.active",
            "dubbo.xds.metadata.submitted",
            "dubbo.xds.metadata.rejected",
            "dubbo.xds.metadata.cancelled",
            "dubbo.xds.metadata.discarded",
            "dubbo.xds.requests.issued",
            "dubbo.xds.requests.successful",
            "dubbo.xds.requests.errors",
            "dubbo.xds.requests.in_progress",
            "dubbo.xds.requests.circuit_drops",
            "dubbo.xds.requests.eds_drops",
            "dubbo.xds.resources:requested",
            "dubbo.xds.resources:acked",
            "dubbo.xds.resources:absent",
            "dubbo.xds.resources:nacked_with_last_good",
            "dubbo.xds.resources:nacked_without_resource"));

    private final FrameworkModel framework = new FrameworkModel();
    private final ApplicationModel application = framework.newApplication();
    private final RegistryManager manager = RegistryManager.getInstance(application);
    // Only the already-existing discovery view is mocked: models, SPI commands and gauges are real.
    private final XdsServiceDiscovery discovery = mock(XdsServiceDiscovery.class);
    private final MetadataSchedulerStatus scheduler = mock(MetadataSchedulerStatus.class);
    private final XdsRegistry registry = mock(XdsRegistry.class);

    @AfterEach
    void cleanup() {
        framework.destroy();
    }

    private MetricsConfig enable() {
        MetricsConfig config = new MetricsConfig(application);
        config.setEnableRegistry(true);
        application.getApplicationConfigManager().setMetrics(config);
        globalMetrics(true);
        return config;
    }

    private void globalMetrics(boolean enabled) {
        application
                .getModelEnvironment()
                .setAppConfigMap(Collections.singletonMap("dubbo.metrics.enabled", Boolean.toString(enabled)));
    }

    private void register() {
        assertNotNull(manager);
        when(registry.getServiceDiscovery()).thenReturn(discovery);
        manager.putRegistry("local-diagnostic-view", registry);
        when(discovery.inspectConnectionState()).thenReturn("READY");
        when(discovery.inspectResources()).thenReturn(Collections.emptyMap());
        when(discovery.getServices()).thenReturn(Collections.singleton(SECRET));
        when(discovery.inspectLoadStats()).thenReturn(Collections.emptyList());
        when(discovery.getLoadStatsIdentity()).thenReturn(new Object());
        when(discovery.inspectMetadataExecutor()).thenReturn(scheduler);
        when(discovery.inspectMetadataScheduler()).thenReturn(CompletableFuture.completedFuture(scheduler));
        when(scheduler.getConcurrencyLimit()).thenReturn(4);
        when(discovery.getDiscardedMetadataResults()).thenReturn(7L);
    }

    @Test
    void realSpiPullWithNoRegistryIsSuccessfulAndCreatesNothing() {
        assertNotNull(manager);
        assertTrue(manager.getRegistries().isEmpty());
        Map<String, Object> disabled = pull();
        assertEquals(false, disabled.get("xds_metrics_enabled"));
        assertTrue(metrics(disabled).isEmpty());
        assertEquals(200, disabled.get("qos_http_code"));
        Map<?, ?> qos = (Map<?, ?>) disabled.get("qos_xds");
        assertEquals(application.getInternalId(), qos.get("applicationId"));
        assertEquals(0, qos.get("registryCount"));
        assertTrue(((List<?>) qos.get("rows")).isEmpty());
        enable();
        Map<String, Object> enabled = pull();
        assertEquals(true, enabled.get("xds_metrics_enabled"));
        assertTrue(metrics(enabled).isEmpty());
        assertTrue(manager.getRegistries().isEmpty());
        assertInstanceOf(
                GetXdsConfig.class,
                framework.getExtensionLoader(BaseCommand.class).getExtension("getXdsConfig"));
        MetricsCollector<?> collector = collector();
        assertInstanceOf(XdsMetricsCollector.class, collector);
        assertSame(collector, application.getBeanFactory().getBean(XdsMetricsCollector.class));
        verifyNoInteractions(discovery, scheduler, registry);
    }

    @Test
    void helperPreservesJsonShapeAndNineteenFixedGaugeSeriesWithoutPayloads() {
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("native-diagnostics"));
        enable();
        register();
        Map<String, ResourceMetadata> resources = new LinkedHashMap<>();
        for (ResourceStatus status : ResourceStatus.values()) {
            ResourceMetadata metadata = mock(ResourceMetadata.class);
            when(metadata.getStatus()).thenReturn(status);
            when(metadata.getVersion()).thenReturn(SECRET);
            when(metadata.getNonce()).thenReturn(SECRET);
            when(metadata.getRejection()).thenReturn(WHOLE_MESSAGE);
            for (int i = 0; i < 200; i++) resources.put(SECRET + status + i, metadata);
        }
        when(discovery.inspectResources()).thenReturn(resources);
        Map<String, Object> report = pull();
        assertEquals(
                new HashSet<>(Arrays.asList("qos_http_code", "qos_xds", "xds_metrics_enabled", "xds_metrics")),
                report.keySet());
        assertEquals(200, report.get("qos_http_code"));
        Map<?, ?> qos = (Map<?, ?>) report.get("qos_xds");
        assertEquals(1, qos.get("schemaVersion"));
        assertEquals(application.getInternalId(), qos.get("applicationId"));
        assertEquals(1, qos.get("registryCount"));
        assertEquals("summary", qos.get("section"));
        assertEquals("READY", qos.get("connectionState"));
        assertEquals(1000, qos.get("resourceCount"));
        assertEquals(1, qos.get("targetCount"));
        assertEquals(true, report.get("xds_metrics_enabled"));
        Map<?, ?> gauges = metrics(report);
        assertEquals(19, gauges.size());
        assertEquals(SERIES, gauges.keySet());
        assertEquals(1.0, value(gauges, "dubbo.xds.registries"));
        assertEquals(4.0, value(gauges, "dubbo.xds.metadata.concurrency"));
        assertEquals(7.0, value(gauges, "dubbo.xds.metadata.discarded"));
        for (ResourceStatus status : ResourceStatus.values()) {
            assertEquals(
                    200.0, value(gauges, "dubbo.xds.resources:" + status.name().toLowerCase(Locale.ROOT)));
        }
        for (Object entry : gauges.entrySet()) {
            Map.Entry<?, ?> series = (Map.Entry<?, ?>) entry;
            Map<?, ?> gauge = (Map<?, ?>) series.getValue();
            assertEquals(new HashSet<>(Arrays.asList("tags", "value")), gauge.keySet());
            Map<?, ?> tags = (Map<?, ?>) gauge.get("tags");
            assertEquals(application.getInternalId(), tags.get(TAG_APPLICATION_MODULE));
            assertEquals("native-diagnostics", tags.get(TAG_APPLICATION_NAME));
            String key = (String) series.getKey();
            if (key.startsWith("dubbo.xds.resources:")) {
                assertEquals(
                        new HashSet<>(Arrays.asList(TAG_APPLICATION_MODULE, TAG_APPLICATION_NAME, "status")),
                        tags.keySet());
                assertEquals(key.substring(key.indexOf(':') + 1), tags.get("status"));
            } else {
                assertEquals(new HashSet<>(Arrays.asList(TAG_APPLICATION_MODULE, TAG_APPLICATION_NAME)), tags.keySet());
            }
        }
        List<MetricSample> samples = collector().collect();
        assertEquals(19, samples.size());
        for (MetricSample sample : samples) {
            assertInstanceOf(GaugeMetricSample.class, sample);
            assertEquals(MetricSample.Type.GAUGE, sample.getType());
            assertEquals(MetricsCategory.REGISTRY, sample.getCategory());
        }
        for (ResourceMetadata metadata : new HashSet<>(resources.values())) {
            verify(metadata, never()).getVersion();
            verify(metadata, never()).getNonce();
            verify(metadata, never()).getRejection();
        }
        verify(discovery, never()).inspectTargets();
        verify(discovery, never()).inspectCertificateProviders();
        verify(scheduler, never()).getPendingEndpointsByTarget();
        assertSafeSnapshot(report);
    }

    @Test
    void repeatedPullObservesRegistryOptInAndGlobalDisableOnTheSameSpiCollector() {
        MetricsConfig config = enable();
        register();
        assertEquals(19, metrics(pull()).size());
        MetricsCollector<?> collector = collector();
        List<MetricSample> retainedGauges = collector.collect();
        config.setEnableRegistry(false);
        assertDisabled(pull());
        for (MetricSample sample : retainedGauges) assertEquals(0.0, ((GaugeMetricSample<?>) sample).applyAsDouble());
        config.setEnableRegistry(true);
        globalMetrics(false);
        assertDisabled(pull());
        globalMetrics(true);
        Map<String, Object> restored = pull();
        assertEquals(true, restored.get("xds_metrics_enabled"));
        assertEquals(SERIES, metrics(restored).keySet());
        assertSame(collector, collector());
        assertSame(retainedGauges, collector.collect());
        manager.clearRegistryNotDestroy();
        Map<String, Object> absent = pull();
        assertEquals(true, absent.get("xds_metrics_enabled"));
        assertTrue(metrics(absent).isEmpty());
        assertEquals(0, ((Map<?, ?>) absent.get("qos_xds")).get("registryCount"));
    }

    @Test
    void qosFailureHasReasonableHttpCodeAndNeverSerializesWholeExceptionMessage() {
        enable();
        register();
        when(discovery.inspectMetadataScheduler()).thenThrow(new IllegalStateException(WHOLE_MESSAGE));
        Map<String, Object> report = pull();
        assertEquals(503, report.get("qos_http_code"));
        assertEquals("xDS diagnostic snapshot unavailable", report.get("qos_xds_error"));
        assertFalse(report.containsKey("qos_xds"));
        assertEquals(SERIES, metrics(report).keySet());
        assertSafeSnapshot(report);
    }

    @Test
    void frameworkDestroyClearsMeterOwnershipAndRetainedSamplesBecomeZero() throws Exception {
        enable();
        register();
        Map<String, Object> retainedSnapshot = pull();
        MetricsCollector<?> collector = collector();
        List<MetricSample> retainedGauges = collector.collect();
        framework.destroy();
        assertTrue(application.isDestroyed());
        clearInvocations(discovery, scheduler);
        assertFalse(collector.isCollectEnabled());
        assertTrue(collector.collect().isEmpty());
        for (MetricSample sample : retainedGauges) assertEquals(0.0, ((GaugeMetricSample<?>) sample).applyAsDouble());
        // Deterministic lifecycle assertion; no GC timing or test-owned strong reference can hide a leak.
        Field holderField = XdsMetricsCollector.class.getDeclaredField("holder");
        holderField.setAccessible(true);
        Object holder = holderField.get(collector);
        Field applicationField = holder.getClass().getDeclaredField("application");
        applicationField.setAccessible(true);
        assertNull(((WeakReference<?>) applicationField.get(holder)).get());
        assertSafeSnapshot(retainedSnapshot);
        assertEquals(1.0, value(metrics(retainedSnapshot), "dubbo.xds.registries"));
        verifyNoInteractions(discovery, scheduler);
    }

    private MetricsCollector<?> collector() {
        return application.getExtensionLoader(MetricsCollector.class).getExtension("xds");
    }

    private Map<String, Object> pull() {
        int runtimes = XdsRuntimePool.activeRuntimeCount();
        // A regression must fail locally before reading credentials or opening an ADS connection.
        try (MockedStatic<Bootstrapper> bootstrap = mockStatic(Bootstrapper.class, invocation -> {
                    throw new AssertionError("Diagnostics must not load bootstrap");
                });
                MockedStatic<XdsRuntimePool> runtime = mockStatic(XdsRuntimePool.class, invocation -> {
                    if (invocation.getMethod().getName().equals("acquire")) {
                        throw new AssertionError("Diagnostics must not acquire an ADS runtime");
                    }
                    return invocation.callRealMethod();
                })) {
            ThreadMXBean threads = ManagementFactory.getThreadMXBean();
            long started = threads.getTotalStartedThreadCount();
            Map<String, Object> report = NativeXdsApplication.pullDiagnostics(application);
            assertEquals(started, threads.getTotalStartedThreadCount(), "Pull diagnostics must not start threads");
            bootstrap.verifyNoInteractions();
            runtime.verify(() -> XdsRuntimePool.acquire(any()), never());
            assertEquals(runtimes, XdsRuntimePool.activeRuntimeCount());
            assertSafeSnapshot(report);
            return report;
        }
    }

    private static Map<?, ?> metrics(Map<String, Object> report) {
        return (Map<?, ?>) report.get("xds_metrics");
    }

    private static double value(Map<?, ?> gauges, String key) {
        return ((Number) ((Map<?, ?>) gauges.get(key)).get("value")).doubleValue();
    }

    private static void assertDisabled(Map<String, Object> report) {
        assertEquals(200, report.get("qos_http_code"));
        assertEquals(false, report.get("xds_metrics_enabled"));
        assertTrue(metrics(report).isEmpty());
    }

    private static void assertSafeSnapshot(Object value) {
        assertSnapshotLeaves(value);
        String json = JSON.toJSONString(value);
        assertFalse(json.contains(SECRET));
        assertFalse(json.contains("wholemessage"));
        assertFalse(json.contains("BEGIN PRIVATE KEY"));
    }

    private static void assertSnapshotLeaves(Object value) {
        if (value instanceof Map) {
            ((Map<?, ?>) value).forEach((key, item) -> {
                assertInstanceOf(String.class, key);
                assertSnapshotLeaves(item);
            });
        } else if (value instanceof Iterable) {
            for (Object item : (Iterable<?>) value) assertSnapshotLeaves(item);
        } else {
            assertTrue(
                    value == null || value instanceof String || value instanceof Number || value instanceof Boolean,
                    "Snapshot must not retain models, discoveries, samples or other live objects");
        }
    }
}

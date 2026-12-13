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
package org.apache.dubbo.xds.tools;

import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.MetricsConfig;
import org.apache.dubbo.metrics.collector.MetricsCollector;
import org.apache.dubbo.metrics.event.MetricsDispatcher;
import org.apache.dubbo.metrics.event.MetricsEvent;
import org.apache.dubbo.metrics.event.TimeCounterEvent;
import org.apache.dubbo.metrics.model.MetricsCategory;
import org.apache.dubbo.metrics.model.sample.GaugeMetricSample;
import org.apache.dubbo.metrics.model.sample.MetricSample;
import org.apache.dubbo.registry.Registry;
import org.apache.dubbo.registry.client.ServiceDiscovery;
import org.apache.dubbo.registry.client.ServiceDiscoveryRegistry;
import org.apache.dubbo.registry.support.RegistryManager;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.xds.client.XdsClient.ResourceMetadata;
import org.apache.dubbo.xds.client.XdsClient.ResourceStatus;
import org.apache.dubbo.xds.client.XdsRuntimePool;
import org.apache.dubbo.xds.registry.XdsRegistry;
import org.apache.dubbo.xds.registry.XdsServiceDiscovery;
import org.apache.dubbo.xds.registry.XdsServiceDiscovery.MetadataSchedulerStatus;
import org.apache.dubbo.xds.traffic.XdsLoadStats;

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
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.common.constants.MetricsConstants.TAG_APPLICATION_MODULE;
import static org.apache.dubbo.common.constants.MetricsConstants.TAG_APPLICATION_NAME;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class XdsMetricsCollectorTest {
    private final FrameworkModel framework = new FrameworkModel();
    private final ApplicationModel application = framework.newApplication();
    private final XdsServiceDiscovery discovery = mock(XdsServiceDiscovery.class);
    private final XdsMetricsCollector collector = new XdsMetricsCollector(application);

    @AfterEach
    void cleanup() {
        framework.destroy();
    }

    private static MetricsConfig enable(ApplicationModel model) {
        MetricsConfig config = new MetricsConfig(model);
        config.setEnableRegistry(true);
        model.getApplicationConfigManager().setMetrics(config);
        model.getModelEnvironment().setAppConfigMap(Collections.singletonMap("dubbo.metrics.enabled", "true"));
        return config;
    }

    private static void register(ApplicationModel model, String name, XdsServiceDiscovery discovery) {
        XdsRegistry registry = mock(XdsRegistry.class);
        when(registry.getServiceDiscovery()).thenReturn(discovery);
        RegistryManager.getInstance(model).putRegistry(name, registry);
    }

    private static void inspectable(XdsServiceDiscovery discovery) {
        when(discovery.inspectResources()).thenReturn(Collections.emptyMap());
        when(discovery.inspectLoadStats()).thenReturn(Collections.emptyList());
        when(discovery.inspectMetadataExecutor()).thenReturn(mock(MetadataSchedulerStatus.class));
        when(discovery.getLoadStatsIdentity()).thenReturn(new Object());
    }

    private void register() {
        register(application, "xds", discovery);
        inspectable(discovery);
    }

    @Test
    void spiActivationRegistersAnApplicationBeanAndDoesNotAcquireAnAdsRuntime() {
        int runtimes = XdsRuntimePool.activeRuntimeCount();
        MetricsCollector<?> extension =
                application.getExtensionLoader(MetricsCollector.class).getExtension("xds");
        assertInstanceOf(XdsMetricsCollector.class, extension);
        new MetricsDispatcher(application);
        assertSame(extension, application.getBeanFactory().getBean(XdsMetricsCollector.class));
        assertFalse(extension.isCollectEnabled());
        assertTrue(extension.collect().isEmpty());
        assertFalse(extension.isSupport(mock(MetricsEvent.class)));
        assertEquals(runtimes, XdsRuntimePool.activeRuntimeCount());
        assertTrue(RegistryManager.getInstance(application).getRegistries().isEmpty());
        verifyNoInteractions(discovery);
    }

    @Test
    void registryMetricsAreOptInAndGlobalDisableTakesPrecedence() {
        register();
        clearInvocations(discovery);
        assertFalse(collector.isCollectEnabled());
        assertFalse(collector.calSamplesChanged());
        assertTrue(collector.collect().isEmpty());
        MetricsConfig config = new MetricsConfig(application);
        application.getApplicationConfigManager().setMetrics(config);
        assertFalse(collector.isCollectEnabled());
        config.setEnableRegistry(false);
        assertTrue(collector.collect().isEmpty());
        config.setEnableRegistry(true);
        application.getModelEnvironment().setAppConfigMap(Collections.singletonMap("dubbo.metrics.enabled", "false"));
        assertFalse(collector.isCollectEnabled());
        assertTrue(collector.collect().isEmpty());
        verifyNoInteractions(discovery);
        application.getModelEnvironment().setAppConfigMap(Collections.singletonMap("dubbo.metrics.enabled", "true"));
        assertTrue(collector.isCollectEnabled());
        assertEquals(19, collector.collect().size());
    }

    @Test
    void applicationLabelsUseConfigurationAtFirstExposureAndRemainBoundedAndStable() {
        assertTrue(collector.collect().isEmpty());
        assertFalse(application.getApplicationConfigManager().getApplication().isPresent());
        String name = String.join("", Collections.nCopies(300, "x"));
        ApplicationConfig config = new ApplicationConfig(name);
        application.getApplicationConfigManager().setApplication(config);
        enable(application);
        register();
        List<MetricSample> samples = collector.collect();
        for (MetricSample sample : samples) {
            assertEquals(name.substring(0, 256), sample.getTags().get(TAG_APPLICATION_NAME));
            assertEquals(application.getInternalId(), sample.getTags().get(TAG_APPLICATION_MODULE));
        }
        config.setName("renamed-after-registration");
        assertSame(samples, collector.collect());
        for (MetricSample sample : samples) {
            assertEquals(name.substring(0, 256), sample.getTags().get(TAG_APPLICATION_NAME));
        }
    }

    @Test
    void absentAndNonXdsRegistriesProduceNoSamplesAndCreateNothing() {
        enable(application);
        int runtimes = XdsRuntimePool.activeRuntimeCount();
        RegistryManager manager = RegistryManager.getInstance(application);
        int registryCount = manager.getRegistries().size();
        assertTrue(collector.collect().isEmpty());
        assertFalse(collector.calSamplesChanged());
        assertEquals(registryCount, manager.getRegistries().size());
        Registry legacy = mock(Registry.class);
        manager.putRegistry("legacy", legacy);
        ServiceDiscoveryRegistry otherRegistry = mock(ServiceDiscoveryRegistry.class);
        ServiceDiscovery otherDiscovery = mock(ServiceDiscovery.class);
        when(otherRegistry.getServiceDiscovery()).thenReturn(otherDiscovery);
        manager.putRegistry("other", otherRegistry);
        assertTrue(collector.collect().isEmpty());
        assertFalse(collector.calSamplesChanged());
        assertEquals(2, manager.getRegistries().size());
        assertEquals(runtimes, XdsRuntimePool.activeRuntimeCount());
        verifyNoInteractions(legacy, otherDiscovery, discovery);
    }

    @Test
    void aThousandResourcesStillExportOnlyFiveFixedStatusSeries() {
        enable(application);
        register();
        Map<String, ResourceMetadata> resources = new LinkedHashMap<>();
        ResourceStatus[] statuses = ResourceStatus.values();
        ResourceMetadata[] metadata = new ResourceMetadata[statuses.length];
        for (int i = 0; i < statuses.length; i++) {
            metadata[i] = mock(ResourceMetadata.class);
            when(metadata[i].getStatus()).thenReturn(statuses[i]);
        }
        for (int i = 0; i < 1000; i++) resources.put("CDS:private-cluster-" + i, metadata[i % statuses.length]);
        when(discovery.inspectResources()).thenReturn(resources);
        List<MetricSample> samples = collector.collect();
        assertEquals(19, samples.size());
        assertEquals(19, new HashSet<>(samples).size());
        Set<String> names = samples.stream().map(MetricSample::getName).collect(Collectors.toSet());
        assertEquals(
                new HashSet<>(Arrays.asList(
                        "dubbo.xds.registries",
                        "dubbo.xds.resources",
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
                        "dubbo.xds.requests.eds_drops")),
                names);
        for (MetricSample sample : samples) {
            assertEquals(MetricsCategory.REGISTRY, sample.getCategory());
            assertEquals(MetricSample.Type.GAUGE, sample.getType());
            assertEquals(application.getInternalId(), sample.getTags().get(TAG_APPLICATION_MODULE));
            assertEquals("unknown", sample.getTags().get(TAG_APPLICATION_NAME));
            if (sample.getName().equals("dubbo.xds.resources")) {
                assertEquals(3, sample.getTags().size());
                assertEquals(200, gauge(sample).applyAsLong());
            } else {
                assertEquals(
                        new HashSet<>(Arrays.asList(TAG_APPLICATION_MODULE, TAG_APPLICATION_NAME)),
                        sample.getTags().keySet());
            }
            assertFalse(sample.toString().contains("private-cluster"));
        }
        for (ResourceMetadata value : metadata) {
            verify(value, never()).getVersion();
            verify(value, never()).getRejectedVersion();
            verify(value, never()).getNonce();
            verify(value, never()).getRejection();
        }
        verify(discovery, never()).inspectTargets();
        verify(discovery, never()).inspectMetadataScheduler();
    }

    @Test
    void executorGaugesUseOnlyTheSynchronousContractAndNeverPendingEndpointState() {
        enable(application);
        register();
        MetadataSchedulerStatus scheduler = mock(MetadataSchedulerStatus.class);
        when(scheduler.getConcurrencyLimit()).thenReturn(8);
        when(scheduler.getQueuedTasks()).thenReturn(2);
        when(scheduler.getActiveTasks()).thenReturn(3);
        when(scheduler.getSubmittedTasks()).thenReturn(5);
        when(scheduler.getRejectedTasks()).thenReturn(11L);
        when(scheduler.getCancelledTasks()).thenReturn(7L);
        when(discovery.inspectMetadataExecutor()).thenReturn(scheduler);
        when(discovery.getDiscardedMetadataResults()).thenReturn(13L);
        List<MetricSample> samples = collector.collect();
        assertEquals(8, value(samples, "metadata.concurrency"));
        assertEquals(2, value(samples, "metadata.queued"));
        assertEquals(3, value(samples, "metadata.active"));
        assertEquals(5, value(samples, "metadata.submitted"));
        assertEquals(11, value(samples, "metadata.rejected"));
        assertEquals(7, value(samples, "metadata.cancelled"));
        assertEquals(13, value(samples, "metadata.discarded"));
        verify(scheduler, never()).getPendingEndpoints();
        verify(scheduler, never()).getPendingEndpointsByTarget();
        verify(discovery, never()).inspectMetadataScheduler();
        verify(discovery, never()).inspectTargets();
    }

    @Test
    void sharedAccountingViewsAreCountedOnceButDistinctDiscoveryExecutorsAreSummed() {
        enable(application);
        register();
        register(application, "same-discovery", discovery);
        XdsServiceDiscovery second = mock(XdsServiceDiscovery.class);
        inspectable(second);
        register(application, "shared-ads", second);
        Object identity = new Object();
        when(discovery.getLoadStatsIdentity()).thenReturn(identity);
        when(second.getLoadStatsIdentity()).thenReturn(identity);
        XdsLoadStats.Snapshot load = mock(XdsLoadStats.Snapshot.class);
        when(load.getIssued()).thenReturn(20L);
        when(load.getSuccessful()).thenReturn(12L);
        when(load.getErrors()).thenReturn(3L);
        when(load.getInProgress()).thenReturn(5L);
        when(load.getCircuitDrops()).thenReturn(4L);
        when(load.getEdsDrops()).thenReturn(6L);
        when(discovery.inspectLoadStats()).thenReturn(Collections.singletonList(load));
        when(second.inspectLoadStats()).thenReturn(Collections.singletonList(load));
        ResourceMetadata metadata = mock(ResourceMetadata.class);
        when(metadata.getStatus()).thenReturn(ResourceStatus.ACKED);
        when(discovery.inspectResources()).thenReturn(Collections.singletonMap("private-name", metadata));
        when(second.inspectResources()).thenReturn(Collections.singletonMap("private-name", metadata));
        when(discovery.getDiscardedMetadataResults()).thenReturn(7L);
        when(second.getDiscardedMetadataResults()).thenReturn(9L);
        List<MetricSample> samples = collector.collect();
        assertEquals(2, value(samples, "registries"));
        assertEquals(20, value(samples, "requests.issued"));
        assertEquals(12, value(samples, "requests.successful"));
        assertEquals(3, value(samples, "requests.errors"));
        assertEquals(5, value(samples, "requests.in_progress"));
        assertEquals(4, value(samples, "requests.circuit_drops"));
        assertEquals(6, value(samples, "requests.eds_drops"));
        assertEquals(16, value(samples, "metadata.discarded"));
        assertEquals(1, resourceValue(samples, ResourceStatus.ACKED));
        verify(load, never()).getCluster();
        verify(load, never()).getService();
    }

    @Test
    void sharedAccountingUnionsDistinctDiscoveryResourceScopesWithoutDoubleCounting() {
        enable(application);
        register();
        XdsServiceDiscovery second = mock(XdsServiceDiscovery.class);
        inspectable(second);
        register(application, "second-scope", second);
        Object identity = new Object();
        when(discovery.getLoadStatsIdentity()).thenReturn(identity);
        when(second.getLoadStatsIdentity()).thenReturn(identity);
        ResourceMetadata metadata = mock(ResourceMetadata.class);
        when(metadata.getStatus()).thenReturn(ResourceStatus.ACKED);
        Map<String, ResourceMetadata> first = new LinkedHashMap<>();
        first.put("shared", metadata);
        first.put("first-only", metadata);
        Map<String, ResourceMetadata> other = new LinkedHashMap<>();
        other.put("shared", metadata);
        other.put("second-only", metadata);
        when(discovery.inspectResources()).thenReturn(first);
        when(second.inspectResources()).thenReturn(other);
        List<MetricSample> samples = collector.collect();
        assertEquals(3, resourceValue(samples, ResourceStatus.ACKED));
        assertEquals(2, value(samples, "registries"));
        assertEquals(19, samples.size());
    }

    @Test
    void reporterRegistrationChangesOnlyWithAvailabilityAndHoldersRemainLive() {
        MetricsConfig config = enable(application);
        assertFalse(collector.calSamplesChanged());
        register();
        assertTrue(collector.calSamplesChanged());
        assertFalse(collector.calSamplesChanged());
        List<MetricSample> initial = collector.collect();
        assertSame(initial, collector.collect());
        when(discovery.getDiscardedMetadataResults()).thenReturn(21L);
        assertFalse(collector.calSamplesChanged());
        assertEquals(21, value(initial, "metadata.discarded"));
        config.setEnableRegistry(false);
        assertTrue(collector.calSamplesChanged());
        assertFalse(collector.calSamplesChanged());
        assertTrue(collector.collect().isEmpty());
        assertEquals(0, value(initial, "metadata.discarded"));
        config.setEnableRegistry(true);
        assertTrue(collector.calSamplesChanged());
        assertSame(initial, collector.collect());
        assertEquals(21, value(initial, "metadata.discarded"));
        RegistryManager.getInstance(application).clearRegistryNotDestroy();
        assertTrue(collector.calSamplesChanged());
        assertFalse(collector.calSamplesChanged());
        assertTrue(collector.collect().isEmpty());
        assertEquals(0, value(initial, "metadata.discarded"));
        register(application, "replacement-registry", discovery);
        assertTrue(collector.calSamplesChanged());
        assertSame(initial, collector.collect());
    }

    @Test
    void twoApplicationCollectorsAndTheirStandardModuleTagsAreIsolated() {
        enable(application);
        register();
        ApplicationModel other = framework.newApplication();
        enable(other);
        XdsServiceDiscovery otherDiscovery = mock(XdsServiceDiscovery.class);
        inspectable(otherDiscovery);
        register(other, "xds", otherDiscovery);
        new MetricsDispatcher(application);
        new MetricsDispatcher(other);
        XdsMetricsCollector first = application.getBeanFactory().getBean(XdsMetricsCollector.class);
        XdsMetricsCollector second = other.getBeanFactory().getBean(XdsMetricsCollector.class);
        assertNotSame(first, second);
        when(discovery.getDiscardedMetadataResults()).thenReturn(31L);
        when(otherDiscovery.getDiscardedMetadataResults()).thenReturn(43L);
        Object sharedAds = new Object();
        when(discovery.getLoadStatsIdentity()).thenReturn(sharedAds);
        when(otherDiscovery.getLoadStatsIdentity()).thenReturn(sharedAds);
        XdsLoadStats.Snapshot firstLoad = mock(XdsLoadStats.Snapshot.class);
        XdsLoadStats.Snapshot secondLoad = mock(XdsLoadStats.Snapshot.class);
        when(firstLoad.getIssued()).thenReturn(17L);
        when(secondLoad.getIssued()).thenReturn(29L);
        when(discovery.inspectLoadStats()).thenReturn(Collections.singletonList(firstLoad));
        when(otherDiscovery.inspectLoadStats()).thenReturn(Collections.singletonList(secondLoad));
        List<MetricSample> firstSamples = first.collect();
        List<MetricSample> secondSamples = second.collect();
        assertEquals(31, value(firstSamples, "metadata.discarded"));
        assertEquals(43, value(secondSamples, "metadata.discarded"));
        assertEquals(17, value(firstSamples, "requests.issued"));
        assertEquals(29, value(secondSamples, "requests.issued"));
        assertNotEquals(firstSamples.get(0).getTags(), secondSamples.get(0).getTags());
        application.getModelEnvironment().setAppConfigMap(Collections.singletonMap("dubbo.metrics.enabled", "false"));
        assertEquals(0, value(firstSamples, "metadata.discarded"));
        assertEquals(43, value(secondSamples, "metadata.discarded"));
        application.destroy();
        assertEquals(0, value(firstSamples, "metadata.discarded"));
        assertEquals(43, value(secondSamples, "metadata.discarded"));
    }

    @Test
    void applicationShutdownClearsMeterOwnershipAndOldGaugesBecomeZero() throws Exception {
        enable(application);
        register();
        List<MetricSample> samples = collector.collect();
        assertEquals(1, value(samples, "registries"));
        application.destroy();
        clearInvocations(discovery);
        assertFalse(collector.isCollectEnabled());
        assertTrue(collector.collect().isEmpty());
        for (MetricSample sample : samples) assertEquals(0, gauge(sample).applyAsLong());
        Field holderField = XdsMetricsCollector.class.getDeclaredField("holder");
        holderField.setAccessible(true);
        Object holder = holderField.get(collector);
        Field applicationField = holder.getClass().getDeclaredField("application");
        applicationField.setAccessible(true);
        assertNull(((WeakReference<?>) applicationField.get(holder)).get());
        verifyNoInteractions(discovery);
    }

    @Test
    void manualDestroyIsIdempotentAndClosedDiscoveriesAreNotInspected() {
        enable(application);
        register();
        List<MetricSample> samples = collector.collect();
        assertTrue(collector.calSamplesChanged());
        when(discovery.isDestroy()).thenReturn(true);
        clearInvocations(discovery);
        assertTrue(collector.collect().isEmpty());
        assertTrue(collector.calSamplesChanged());
        assertFalse(collector.calSamplesChanged());
        assertEquals(0, value(samples, "registries"));
        verify(discovery, never()).inspectResources();
        verify(discovery, never()).inspectLoadStats();
        verify(discovery, never()).inspectMetadataExecutor();
        collector.destroy();
        collector.destroy();
        assertFalse(collector.isCollectEnabled());
        assertEquals(0, value(samples, "registries"));
    }

    @Test
    void aDiscoveryClosingDuringInspectionDoesNotEscapeIntoTheReporter() {
        enable(application);
        register();
        List<MetricSample> samples = collector.collect();
        when(discovery.isDestroy()).thenReturn(false, true);
        when(discovery.getLoadStatsIdentity()).thenThrow(new IllegalStateException("closed ADS lease"));
        assertEquals(0, value(samples, "registries"));
        verify(discovery, never()).inspectLoadStats();
    }

    @Test
    void eventCallbacksAreNoOps() {
        TimeCounterEvent event = mock(TimeCounterEvent.class);
        assertFalse(collector.isSupport(event));
        collector.onEvent(event);
        collector.onEventFinish(event);
        collector.onEventError(event);
        collector.initMetrics(event);
        verifyNoInteractions(event, discovery);
    }

    private static GaugeMetricSample<?> gauge(MetricSample sample) {
        return (GaugeMetricSample<?>) sample;
    }

    private static long value(List<MetricSample> samples, String suffix) {
        return samples.stream()
                .filter(sample -> sample.getName().equals("dubbo.xds." + suffix))
                .map(XdsMetricsCollectorTest::gauge)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing metric: " + suffix))
                .applyAsLong();
    }

    private static long resourceValue(List<MetricSample> samples, ResourceStatus status) {
        return samples.stream()
                .filter(sample -> sample.getName().equals("dubbo.xds.resources"))
                .filter(sample -> status.name()
                        .toLowerCase(Locale.ROOT)
                        .equals(sample.getTags().get("status")))
                .map(XdsMetricsCollectorTest::gauge)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing resource status"))
                .applyAsLong();
    }
}

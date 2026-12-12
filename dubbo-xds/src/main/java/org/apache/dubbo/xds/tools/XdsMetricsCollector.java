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

import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.common.resource.Disposable;
import org.apache.dubbo.config.MetricsConfig;
import org.apache.dubbo.metrics.collector.MetricsCollector;
import org.apache.dubbo.metrics.event.MetricsEvent;
import org.apache.dubbo.metrics.event.TimeCounterEvent;
import org.apache.dubbo.metrics.model.MetricsCategory;
import org.apache.dubbo.metrics.model.sample.GaugeMetricSample;
import org.apache.dubbo.metrics.model.sample.MetricSample;
import org.apache.dubbo.registry.client.ServiceDiscovery;
import org.apache.dubbo.registry.support.RegistryManager;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.xds.client.XdsClient.ResourceStatus;
import org.apache.dubbo.xds.registry.XdsServiceDiscovery;
import org.apache.dubbo.xds.registry.XdsServiceDiscovery.MetadataSchedulerStatus;
import org.apache.dubbo.xds.traffic.XdsLoadStats;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.apache.dubbo.common.constants.MetricsConstants.TAG_APPLICATION_MODULE;
import static org.apache.dubbo.common.constants.MetricsConstants.TAG_APPLICATION_NAME;

/** Application-scoped, pull-only gauges over existing discoveries, with a fixed number of series. */
@Activate
public final class XdsMetricsCollector implements MetricsCollector<TimeCounterEvent>, Disposable {
    private static final int METRIC_COUNT = Metric.values().length;
    private static final int SAMPLE_COUNT = METRIC_COUNT + ResourceStatus.values().length;
    private final MeterHolder holder;
    private List<MetricSample> samples;
    private final AtomicBoolean advertised = new AtomicBoolean();

    public XdsMetricsCollector(ApplicationModel applicationModel) {
        holder = new MeterHolder(applicationModel);
        applicationModel.addDestroyListener(unused -> destroy());
    }

    private List<MetricSample> createSamples(ApplicationModel applicationModel) {
        List<MetricSample> gauges = new ArrayList<>();
        // SPI activation can precede ApplicationConfig. Freeze labels on first exposure,
        // keeping a stable, bounded identity without creating missing configuration.
        Map<String, String> identity = new LinkedHashMap<>();
        identity.put(TAG_APPLICATION_MODULE, applicationModel.getInternalId());
        String name = applicationModel.tryGetApplicationName();
        identity.put(
                TAG_APPLICATION_NAME,
                name == null || name.isEmpty() ? "unknown" : name.substring(0, Math.min(name.length(), 256)));
        Map<String, String> applicationTag = Collections.unmodifiableMap(identity);
        for (Metric metric : Metric.values()) {
            gauges.add(sample(metric.name, metric.description, applicationTag, metric.ordinal()));
        }
        for (ResourceStatus status : ResourceStatus.values()) {
            Map<String, String> tags = new LinkedHashMap<>(applicationTag);
            tags.put("status", status.name().toLowerCase(Locale.ROOT));
            gauges.add(sample(
                    "dubbo.xds.resources",
                    "Subscribed xDS resources by effective status",
                    Collections.unmodifiableMap(tags),
                    METRIC_COUNT + status.ordinal()));
        }
        return Collections.unmodifiableList(gauges);
    }

    private MetricSample sample(String name, String description, Map<String, String> tags, int slot) {
        return new GaugeMetricSample<>(
                name, description, tags, MetricsCategory.REGISTRY, new MeterValue(holder, slot), MeterValue::read);
    }

    @Override
    public boolean isCollectEnabled() {
        return enabled(holder.application.get());
    }

    private static boolean enabled(ApplicationModel application) {
        if (application == null || application.isDestroyed()) return false;
        MetricsConfig config =
                application.getApplicationConfigManager().getMetrics().orElse(null);
        return config != null
                && Boolean.TRUE.equals(config.getEnableRegistry())
                && application.getModelEnvironment().getConfiguration().getBoolean("dubbo.metrics.enabled", true);
    }

    @Override
    public synchronized List<MetricSample> collect() {
        if (!available()) return Collections.emptyList();
        if (samples == null) {
            ApplicationModel application = holder.application.get();
            if (!enabled(application)) return Collections.emptyList();
            samples = createSamples(application);
        }
        return samples;
    }

    @Override
    public boolean calSamplesChanged() {
        // Values are pulled by stable holders; only availability changes require meter registration.
        boolean available = available();
        return advertised.getAndSet(available) != available;
    }

    private boolean available() {
        ApplicationModel application = holder.application.get();
        if (!enabled(application)) return false;
        RegistryManager manager = application.getBeanFactory().getBean(RegistryManager.class);
        if (manager == null) return false;
        for (ServiceDiscovery discovery : manager.getServiceDiscoveries()) {
            if (discovery instanceof XdsServiceDiscovery && !discovery.isDestroy()) return true;
        }
        return false;
    }

    @Override
    public boolean isSupport(MetricsEvent event) {
        return false;
    }

    @Override
    public void onEvent(TimeCounterEvent event) {
        // Inspection gauges do not subscribe to RPC or registry events.
    }

    @Override
    public void destroy() {
        holder.application.clear();
    }

    private enum Metric {
        REGISTRIES("registries", "Existing live xDS discoveries"),
        CONCURRENCY("metadata.concurrency", "Metadata executor concurrency limit"),
        QUEUED("metadata.queued", "Metadata tasks queued in the executor"),
        ACTIVE("metadata.active", "Metadata workers currently active"),
        SUBMITTED("metadata.submitted", "Metadata tasks admitted and awaiting completion"),
        REJECTED("metadata.rejected", "Cumulative metadata executor rejections"),
        CANCELLED("metadata.cancelled", "Cumulative metadata task cancellations"),
        DISCARDED("metadata.discarded", "Cumulative discarded metadata results"),
        ISSUED("requests.issued", "Cumulative issued transport attempts"),
        SUCCESSFUL("requests.successful", "Cumulative successful transport attempts"),
        ERRORS("requests.errors", "Cumulative failed transport attempts"),
        IN_PROGRESS("requests.in_progress", "Transport attempts currently in progress"),
        CIRCUIT_DROPS("requests.circuit_drops", "Cumulative circuit breaker drops"),
        EDS_DROPS("requests.eds_drops", "Cumulative endpoint policy drops");

        private final String name;
        private final String description;

        Metric(String suffix, String description) {
            this.name = "dubbo.xds." + suffix;
            this.description = description;
        }
    }

    /** A registered meter never strongly owns an ApplicationModel, discovery, or ADS lease. */
    private static final class MeterHolder {
        private final WeakReference<ApplicationModel> application;

        private MeterHolder(ApplicationModel application) {
            this.application = new WeakReference<>(application);
        }

        private double read(int slot) {
            ApplicationModel model = application.get();
            if (!enabled(model)) return 0;
            long[] totals = totals(model);
            return application.get() == null || model.isDestroyed() ? 0 : totals[slot];
        }
    }

    private static final class MeterValue {
        private final MeterHolder holder;
        private final int slot;

        private MeterValue(MeterHolder holder, int slot) {
            this.holder = holder;
            this.slot = slot;
        }

        private double read() {
            return holder.read(slot);
        }
    }

    private static long[] totals(ApplicationModel application) {
        long[] totals = new long[SAMPLE_COUNT];
        RegistryManager manager = application.getBeanFactory().getBean(RegistryManager.class);
        if (manager == null) return totals;
        Set<XdsServiceDiscovery> discoveries = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Object> accountingViews = Collections.newSetFromMap(new IdentityHashMap<>());
        Map<Object, Set<String>> resourceNames = new IdentityHashMap<>();
        for (ServiceDiscovery candidate : manager.getServiceDiscoveries()) {
            if (!(candidate instanceof XdsServiceDiscovery) || candidate.isDestroy()) continue;
            XdsServiceDiscovery discovery = (XdsServiceDiscovery) candidate;
            if (!discoveries.add(discovery)) continue;
            // A discovery can close between the lifecycle check and an inspection of its ADS lease.
            try {
                Object identity = discovery.getLoadStatsIdentity();
                Object scope = identity == null ? discovery : identity;
                Set<String> names = resourceNames.computeIfAbsent(scope, ignored -> new HashSet<>());
                discovery.inspectResources().forEach((name, metadata) -> {
                    if (names.add(name))
                        totals[METRIC_COUNT + metadata.getStatus().ordinal()]++;
                });
                if (accountingViews.add(scope)) {
                    for (XdsLoadStats.Snapshot load : discovery.inspectLoadStats()) {
                        totals[Metric.ISSUED.ordinal()] += load.getIssued();
                        totals[Metric.SUCCESSFUL.ordinal()] += load.getSuccessful();
                        totals[Metric.ERRORS.ordinal()] += load.getErrors();
                        totals[Metric.IN_PROGRESS.ordinal()] += load.getInProgress();
                        totals[Metric.CIRCUIT_DROPS.ordinal()] += load.getCircuitDrops();
                        totals[Metric.EDS_DROPS.ordinal()] += load.getEdsDrops();
                    }
                }
                MetadataSchedulerStatus scheduler = discovery.inspectMetadataExecutor();
                totals[Metric.CONCURRENCY.ordinal()] += scheduler.getConcurrencyLimit();
                totals[Metric.QUEUED.ordinal()] += scheduler.getQueuedTasks();
                totals[Metric.ACTIVE.ordinal()] += scheduler.getActiveTasks();
                totals[Metric.SUBMITTED.ordinal()] += scheduler.getSubmittedTasks();
                totals[Metric.REJECTED.ordinal()] += scheduler.getRejectedTasks();
                totals[Metric.CANCELLED.ordinal()] += scheduler.getCancelledTasks();
                totals[Metric.DISCARDED.ordinal()] += discovery.getDiscardedMetadataResults();
                totals[Metric.REGISTRIES.ordinal()]++;
            } catch (IllegalStateException closed) {
                if (!discovery.isDestroy()) throw closed;
            }
        }
        return totals;
    }
}

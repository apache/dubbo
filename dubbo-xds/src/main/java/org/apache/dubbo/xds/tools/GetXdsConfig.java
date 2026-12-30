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

import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.qos.api.BaseCommand;
import org.apache.dubbo.qos.api.Cmd;
import org.apache.dubbo.qos.api.CommandContext;
import org.apache.dubbo.qos.api.PermissionLevel;
import org.apache.dubbo.registry.client.ServiceDiscovery;
import org.apache.dubbo.registry.support.RegistryManager;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.xds.client.XdsClient.ResourceMetadata;
import org.apache.dubbo.xds.registry.XdsServiceDiscovery;
import org.apache.dubbo.xds.registry.XdsServiceDiscovery.MetadataSchedulerStatus;
import org.apache.dubbo.xds.registry.XdsServiceDiscovery.TargetStatus;
import org.apache.dubbo.xds.security.CertificateFiles;
import org.apache.dubbo.xds.security.XdsServerBindings;
import org.apache.dubbo.xds.security.XdsServerBindings.ServingStatus;
import org.apache.dubbo.xds.traffic.XdsLoadStats;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** A read-only projection: never serialize bootstrap, protobuf resources or exception messages. */
@Cmd(
        name = "getXdsConfig",
        summary = "Query bounded xDS resource, discovery, certificate and attempt diagnostics.",
        example = {
            "getXdsConfig",
            "getXdsConfig --app 1.1 0 resources 0 16",
            "getXdsConfig --app 1.1 0 targets",
            "getXdsConfig --app 1.1 0 load",
            "getXdsConfig --app 1.1 0 certificates",
            "getXdsConfig --app 1.1 0 serving"
        },
        requiredPermissionLevel = PermissionLevel.PRIVATE)
public final class GetXdsConfig implements BaseCommand {
    private static final String USAGE =
            "Usage: getXdsConfig [--app applicationId] [registryIndex [summary|resources|targets|load|certificates|serving [offset [limit]]]]";
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;
    private final FrameworkModel framework;

    public GetXdsConfig(FrameworkModel framework) {
        this.framework = framework;
    }

    @Override
    public boolean logResult() {
        return false;
    }

    @Override
    public String execute(CommandContext context, String[] arguments) {
        try {
            String[] args = arguments == null ? new String[0] : arguments;
            String applicationId = null;
            int first = 0;
            if (args.length > 0 && "--app".equals(args[0])) {
                if (args.length < 2) throw new InvalidArgumentsException(USAGE);
                applicationId = args[1];
                first = 2;
            }
            if (args.length - first > 4) throw new InvalidArgumentsException(USAGE);
            int registryIndex = number(args, first, 0);
            String section = args.length > first + 1 ? args[first + 1] : "summary";
            int offset = number(args, first + 2, 0);
            int limit = number(args, first + 3, 16);
            if (limit < 1 || limit > 64) throw new InvalidArgumentsException("Page limit must be from 1 to 64");
            if (!section.equals("summary")
                    && !section.equals("resources")
                    && !section.equals("targets")
                    && !section.equals("load")
                    && !section.equals("certificates")
                    && !section.equals("serving")) {
                throw new InvalidArgumentsException(USAGE);
            }
            ApplicationModel application = select(applicationId);
            if (application == null) {
                context.setHttpCode(404);
                return "Application not found";
            }
            RegistryManager manager = application.getBeanFactory().getBean(RegistryManager.class);
            List<XdsServiceDiscovery> discoveries = new ArrayList<>();
            if (manager != null) {
                for (ServiceDiscovery discovery : manager.getServiceDiscoveries()) {
                    if (discovery instanceof XdsServiceDiscovery && !discoveries.contains(discovery)) {
                        discoveries.add((XdsServiceDiscovery) discovery);
                    }
                }
            }
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("schemaVersion", 1);
            report.put("applicationId", application.getInternalId());
            report.put("registryCount", discoveries.size());
            report.put("consistency", "paginated-live");
            if (section.equals("summary") || section.equals("serving")) {
                Map<String, ServingStatus> ports = new LinkedHashMap<>();
                XdsServerBindings.inspect(application)
                        .forEach((port, status) -> ports.put(Integer.toString(port), status));
                report.put("servingPortCount", ports.size());
                report.put("servingReady", ports.values().stream().allMatch(ServingStatus::isServing));
                if (section.equals("serving")) {
                    if (registryIndex != 0) {
                        context.setHttpCode(404);
                        return "Serving diagnostics use application scope and registry index 0";
                    }
                    report.put("section", "serving");
                    page(report, ports, offset, limit, GetXdsConfig::serving);
                } else {
                    Map<String, Object> inbound = new LinkedHashMap<>();
                    page(inbound, ports, offset, limit, GetXdsConfig::serving);
                    report.put("serving", inbound);
                }
            }
            if (section.equals("serving")) {
                // Inbound ownership exists independently of an outbound registry or discovery lease.
            } else if (discoveries.isEmpty() && registryIndex == 0) {
                report.put("rows", Collections.emptyList());
            } else {
                if (registryIndex >= discoveries.size()) {
                    context.setHttpCode(404);
                    return "xDS registry index not found";
                }
                XdsServiceDiscovery discovery = discoveries.get(registryIndex);
                report.put("registryIndex", registryIndex);
                report.put("connectionState", discovery.inspectConnectionState());
                report.put("section", section);
                if (section.equals("summary")) {
                    report.put("adsFlowControl", discovery.inspectAdsFlowControl());
                    report.put("resourceCount", discovery.inspectResources().size());
                    report.put("targetCount", discovery.getServices().size());
                    report.put("discardedMetadataResults", discovery.getDiscardedMetadataResults());
                    MetadataSchedulerStatus scheduler = await(discovery.inspectMetadataScheduler());
                    Map<String, Object> scheduling = new LinkedHashMap<>();
                    scheduling.put("concurrencyLimit", scheduler.getConcurrencyLimit());
                    scheduling.put("queuedTasks", scheduler.getQueuedTasks());
                    scheduling.put("activeTasks", scheduler.getActiveTasks());
                    scheduling.put("submittedTasks", scheduler.getSubmittedTasks());
                    scheduling.put("pendingEndpoints", scheduler.getPendingEndpoints());
                    scheduling.put("rejectedTasks", scheduler.getRejectedTasks());
                    scheduling.put("cancelledTasks", scheduler.getCancelledTasks());
                    report.put("metadataScheduler", scheduling);
                } else if (section.equals("resources")) {
                    page(report, discovery.inspectResources(), offset, limit, GetXdsConfig::resource);
                } else if (section.equals("targets")) {
                    page(report, await(discovery.inspectTargets()), offset, limit, GetXdsConfig::target);
                } else if (section.equals("certificates")) {
                    page(report, discovery.inspectCertificateProviders(), offset, limit, GetXdsConfig::certificate);
                } else {
                    List<XdsLoadStats.Snapshot> loads = discovery.inspectLoadStats();
                    Map<String, XdsLoadStats.Snapshot> rows = new LinkedHashMap<>();
                    for (int i = 0; i < loads.size(); i++) rows.put(Integer.toString(i), loads.get(i));
                    page(report, rows, offset, limit, GetXdsConfig::load);
                    // LRS states are bounded by bootstrap server count and contain indexes, not server URIs.
                    report.put("loadReporting", discovery.inspectLoadReporting());
                    report.put("loadReportBacklog", discovery.inspectLoadReportBacklog());
                }
            }
            String json = JsonUtils.toJson(report);
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_RESPONSE_BYTES) {
                context.setHttpCode(413);
                return "xDS diagnostic page exceeds 512 KiB; use a smaller limit";
            }
            return json;
        } catch (InvalidArgumentsException error) {
            context.setHttpCode(400);
            return error.getMessage();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            context.setHttpCode(503);
            return "xDS diagnostic snapshot interrupted";
        } catch (TimeoutException | ExecutionException | RuntimeException error) {
            context.setHttpCode(503);
            return "xDS diagnostic snapshot unavailable";
        }
    }

    /** Only command-owned, fixed messages may reach the argument error response. */
    private static final class InvalidArgumentsException extends IllegalArgumentException {
        private InvalidArgumentsException(String message) {
            super(message);
        }
    }

    private static <T> T await(CompletableFuture<T> query)
            throws InterruptedException, ExecutionException, TimeoutException {
        try {
            return query.get(250, TimeUnit.MILLISECONDS);
        } finally {
            if (!query.isDone()) query.cancel(false);
        }
    }

    private ApplicationModel select(String id) {
        for (ApplicationModel application : framework.getApplicationModels()) {
            if (!application.isInternal()
                    && !application.isDestroyed()
                    && (id == null || id.equals(application.getInternalId()))) return application;
        }
        return null;
    }

    private interface Projection<T> {
        Map<String, Object> apply(T value);
    }

    private static <T> void page(
            Map<String, Object> report, Map<String, T> values, int offset, int limit, Projection<T> projection) {
        List<Map<String, Object>> rows = new ArrayList<>();
        int index = 0;
        for (Map.Entry<String, T> entry : values.entrySet()) {
            if (index++ < offset) continue;
            if (rows.size() == limit) break;
            Map<String, Object> row = projection.apply(entry.getValue());
            row.put("id", bounded(entry.getKey()));
            rows.add(row);
        }
        long next = Math.min((long) offset + rows.size(), values.size());
        report.put("rows", rows);
        report.put("total", values.size());
        report.put("nextOffset", next);
        report.put("hasMore", next < values.size());
    }

    private static Map<String, Object> resource(ResourceMetadata value) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("status", value.getStatus().name());
        row.put("effectiveVersion", bounded(value.getVersion()));
        row.put("rejectedVersion", bounded(value.getRejectedVersion()));
        row.put("acceptedAtMillis", value.getAcceptedAt());
        row.put("rejectionType", reasonType(value.getRejection()));
        return row;
    }

    private static Map<String, Object> target(TargetStatus value) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("graphReady", value.isGraphReady());
        row.put("candidateGeneration", value.getCandidateGeneration());
        row.put("routeGeneration", value.getRouteGeneration());
        if (value.getWaitingFor() != null) row.put("waitingFor", value.getWaitingFor());
        row.put("discoveredEndpoints", value.getDiscoveredEndpoints());
        row.put("availableInstances", value.getAvailableInstances());
        row.put("metadataSuccesses", value.getMetadataSuccesses());
        row.put("metadataFailures", value.getMetadataFailures());
        row.put("lastErrorType", reasonType(value.getLastError()));
        // Do not copy per-endpoint maps: both payload size and metric cardinality would grow with topology.
        Map<String, Integer> failureStatuses = new LinkedHashMap<>();
        for (String status : value.getMetadataFailureStatuses().values()) {
            String type = reasonType(status);
            failureStatuses.merge(type, 1, Integer::sum);
        }
        row.put("failureStatuses", failureStatuses);
        return row;
    }

    private static Map<String, Object> serving(ServingStatus value) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("port", value.getPort());
        row.put("listener", bounded(value.getListenerName()));
        row.put("state", value.getState().name());
        row.put("serving", value.isServing());
        row.put("references", value.getReferences());
        row.put("exportedReferences", value.getExportedReferences());
        row.put("tls", value.isTls());
        row.put("securityEpoch", value.getSecurityEpoch());
        row.put("lastErrorType", reasonType(value.getLastError()));
        return row;
    }

    private static Map<String, Object> certificate(CertificateFiles.Status value) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("state", value.getState().name());
        row.put("notAfterMillis", value.getIdentityNotAfterMillis());
        row.put("lastSuccessfulRefreshMillis", value.getLastSuccessfulRefreshMillis());
        row.put("lastRefreshErrorType", reasonType(value.getLastRefreshError()));
        return row;
    }

    private static Map<String, Object> load(XdsLoadStats.Snapshot value) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cluster", bounded(value.getCluster()));
        row.put("edsService", bounded(value.getService()));
        row.put("subscribed", value.isSubscribed());
        row.put("issuedAttempts", value.getIssued());
        row.put("inProgressAttempts", value.getInProgress());
        row.put("successfulAttempts", value.getSuccessful());
        row.put("errorAttempts", value.getErrors());
        row.put("circuitDrops", value.getCircuitDrops());
        row.put("edsDrops", value.getEdsDrops());
        return row;
    }

    private static String reasonType(String reason) {
        if (reason == null) return null;
        int end = reason.indexOf(':');
        String type = end < 0 ? reason : reason.substring(0, end);
        return type.length() <= 128 && type.matches("[A-Za-z_][A-Za-z0-9_.$]*") ? type : "INVALID_RESOURCE";
    }

    private static String bounded(String value) {
        return value == null || value.length() <= 1024 ? value : value.substring(0, 1024);
    }

    private static int number(String[] args, int index, int defaultValue) {
        if (args.length <= index) return defaultValue;
        try {
            int value = Integer.parseInt(args[index]);
            if (value >= 0) return value;
        } catch (NumberFormatException ignored) {
            // Report the command contract, not user-controlled input.
        }
        throw new InvalidArgumentsException(USAGE);
    }
}

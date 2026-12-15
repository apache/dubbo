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
package org.apache.dubbo.xds.client;

import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.qos.api.BaseCommand;
import org.apache.dubbo.qos.api.Cmd;
import org.apache.dubbo.qos.api.CommandContext;
import org.apache.dubbo.qos.api.PermissionLevel;
import org.apache.dubbo.registry.support.RegistryManager;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.xds.client.XdsClient.ResourceMetadata;
import org.apache.dubbo.xds.registry.XdsRegistry;
import org.apache.dubbo.xds.registry.XdsServiceDiscovery;
import org.apache.dubbo.xds.tools.GetXdsConfig;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GetXdsConfigTest {
    private final FrameworkModel framework = new FrameworkModel();
    private final ApplicationModel application = framework.newApplication();
    private final XdsServiceDiscovery discovery = mock(XdsServiceDiscovery.class);
    private final GetXdsConfig command = new GetXdsConfig(framework);

    private void register() {
        XdsRegistry registry = mock(XdsRegistry.class);
        when(registry.getServiceDiscovery()).thenReturn(discovery);
        RegistryManager.getInstance(application).putRegistry("xds", registry);
        when(discovery.inspectConnectionState()).thenReturn("READY");
        when(discovery.inspectResources()).thenReturn(Collections.emptyMap());
        when(discovery.getServices()).thenReturn(Collections.emptySet());
    }

    @AfterEach
    void cleanup() {
        framework.destroy();
    }

    @Test
    void spiIsPrivateAndDoesNotLogResult() {
        BaseCommand extension = framework.getExtensionLoader(BaseCommand.class).getExtension("getXdsConfig");
        assertInstanceOf(GetXdsConfig.class, extension);
        assertEquals(
                PermissionLevel.PRIVATE,
                GetXdsConfig.class.getAnnotation(Cmd.class).requiredPermissionLevel());
        assertFalse(extension.logResult());
    }

    @Test
    void noRegistryDoesNotCreateAnXdsRuntime() {
        Map<?, ?> output = output(command.execute(new CommandContext("getXdsConfig"), new String[0]));
        assertEquals(0, output.get("registryCount"));
        assertTrue(((List<?>) output.get("rows")).isEmpty());
        verifyNoInteractions(discovery);
    }

    @Test
    void resourcesKeepEffectiveAndRejectedVersionsAndDoNotExposePayloadOrErrorMessages() {
        register();
        Map<String, ResourceMetadata> resources = new LinkedHashMap<>();
        resources.put("CDS:good", new ResourceMetadata("2", "nonce", true, false, 1, null, null));
        resources.put(
                "CDS:bad",
                new ResourceMetadata(
                        "1",
                        "nonce-with-token",
                        true,
                        false,
                        1,
                        "UnsupportedPolicyException: MAGLEV token=private-payload",
                        "2"));
        when(discovery.inspectResources()).thenReturn(resources);
        String json = command.execute(new CommandContext("getXdsConfig"), new String[] {"0", "resources", "1", "1"});
        Map<?, ?> page = output(json);
        Map<?, ?> resource = (Map<?, ?>) ((List<?>) page.get("rows")).get(0);
        assertEquals("NACKED_WITH_LAST_GOOD", resource.get("status"));
        assertEquals("1", resource.get("effectiveVersion"));
        assertEquals("2", resource.get("rejectedVersion"));
        assertEquals("UnsupportedPolicyException", resource.get("rejectionType"));
        assertEquals(2, page.get("nextOffset"));
        assertEquals(false, page.get("hasMore"));
        assertFalse(json.contains("private-payload"));
        assertFalse(json.contains("nonce-with-token"));
        verify(discovery, never()).inspectTargets();
        verify(discovery, never()).inspectCertificateProviders();
    }

    @Test
    void paginationAndApplicationSelectionRemainIsolated() {
        register();
        Map<String, ResourceMetadata> resources = new LinkedHashMap<>();
        for (int i = 0; i < 100; i++)
            resources.put("CDS:" + i, new ResourceMetadata("1", "", true, false, 1, null, null));
        when(discovery.inspectResources()).thenReturn(resources);
        Map<?, ?> page = output(command.execute(
                new CommandContext("getXdsConfig"),
                new String[] {"--app", application.getInternalId(), "0", "resources", "0", "16"}));
        assertEquals(16, ((List<?>) page.get("rows")).size());
        assertEquals(true, page.get("hasMore"));
        CommandContext absent = new CommandContext("getXdsConfig");
        command.execute(absent, new String[] {"--app", "does-not-exist"});
        assertEquals(404, absent.getHttpCode());
        verify(discovery, times(1)).inspectResources();
    }

    @Test
    void invalidLimitsAndRegistryIndexesAreRejected() {
        register();
        for (String limit : new String[] {"0", "65", "-1", "2147483648"}) {
            CommandContext context = new CommandContext("getXdsConfig");
            command.execute(context, new String[] {"0", "resources", "0", limit});
            assertEquals(400, context.getHttpCode());
        }
        CommandContext context = new CommandContext("getXdsConfig");
        command.execute(context, new String[] {"1"});
        assertEquals(404, context.getHttpCode());
    }

    @Test
    void loadReportsIncludeRuntimeBacklogGauges() {
        register();
        when(discovery.inspectLoadReportBacklog()).thenReturn(Collections.singletonMap("evictedWindows", 3L));
        Map<?, ?> report = output(command.execute(new CommandContext("getXdsConfig"), new String[] {"0", "load"}));
        assertEquals(3, ((Map<?, ?>) report.get("loadReportBacklog")).get("evictedWindows"));
    }

    @Test
    void summaryExposesBoundedSchedulerGaugesWithoutEndpointPayloads() {
        register();
        XdsServiceDiscovery.MetadataSchedulerStatus status = mock(XdsServiceDiscovery.MetadataSchedulerStatus.class);
        when(status.getConcurrencyLimit()).thenReturn(4);
        when(status.getSubmittedTasks()).thenReturn(3);
        when(status.getPendingEndpoints()).thenReturn(2048);
        when(discovery.inspectAdsFlowControl()).thenReturn(Collections.singletonMap("pendingResponseBytes", 8192L));
        when(discovery.inspectMetadataScheduler()).thenReturn(CompletableFuture.completedFuture(status));
        Map<?, ?> report = output(command.execute(new CommandContext("getXdsConfig"), new String[] {"0", "summary"}));
        Map<?, ?> scheduler = (Map<?, ?>) report.get("metadataScheduler");
        assertEquals(8192, ((Map<?, ?>) report.get("adsFlowControl")).get("pendingResponseBytes"));
        assertEquals(4, scheduler.get("concurrencyLimit"));
        assertEquals(3, scheduler.get("submittedTasks"));
        assertEquals(2048, scheduler.get("pendingEndpoints"));
        verify(status, never()).getPendingEndpointsByTarget();
        verify(discovery, never()).inspectTargets();
    }

    @Test
    void schedulerQueryHasABoundedWait() {
        register();
        CompletableFuture<XdsServiceDiscovery.MetadataSchedulerStatus> pending = new CompletableFuture<>();
        when(discovery.inspectMetadataScheduler()).thenReturn(pending);
        CommandContext context = new CommandContext("getXdsConfig");
        assertEquals("xDS diagnostic snapshot unavailable", command.execute(context, new String[] {"0", "summary"}));
        assertEquals(503, context.getHttpCode());
        assertTrue(pending.isCancelled());
    }

    @Test
    void targetQueryHasABoundedWaitInsteadOfBlockingTheQosThreadIndefinitely() {
        register();
        CompletableFuture<Map<String, XdsServiceDiscovery.TargetStatus>> pending = new CompletableFuture<>();
        when(discovery.inspectTargets()).thenReturn(pending);
        CommandContext context = new CommandContext("getXdsConfig");
        String response = command.execute(context, new String[] {"0", "targets"});
        assertEquals(503, context.getHttpCode());
        assertEquals("xDS diagnostic snapshot unavailable", response);
        assertTrue(pending.isCancelled());
    }

    @Test
    void inspectionFailuresNeverEscapeOrEchoSensitiveExceptionMessages() {
        register();
        StringBuilder secret = new StringBuilder("token=private-payload ");
        for (int i = 0; i < 600_000; i++) secret.append('x');
        for (RuntimeException failure : new RuntimeException[] {
            new IllegalArgumentException(secret.toString()), new IllegalStateException(secret.toString())
        }) {
            doThrow(failure).when(discovery).inspectResources();
            CommandContext context = new CommandContext("getXdsConfig");
            assertEquals(
                    "xDS diagnostic snapshot unavailable", command.execute(context, new String[] {"0", "resources"}));
            assertEquals(503, context.getHttpCode());
        }
    }

    @Test
    void interruptedSnapshotRestoresInterruptAndCancelsItsQuery() {
        register();
        CompletableFuture<XdsServiceDiscovery.MetadataSchedulerStatus> pending = new CompletableFuture<>();
        when(discovery.inspectMetadataScheduler()).thenReturn(pending);
        CommandContext context = new CommandContext("getXdsConfig");
        Thread.currentThread().interrupt();
        try {
            assertEquals("xDS diagnostic snapshot interrupted", command.execute(context, new String[] {"0"}));
            assertEquals(503, context.getHttpCode());
            assertTrue(Thread.currentThread().isInterrupted());
            assertTrue(pending.isCancelled());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void exceptionallyCompletedSnapshotNeverEchoesItsCause() {
        register();
        CompletableFuture<XdsServiceDiscovery.MetadataSchedulerStatus> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("token=private-payload"));
        when(discovery.inspectMetadataScheduler()).thenReturn(failed);
        CommandContext context = new CommandContext("getXdsConfig");
        assertEquals("xDS diagnostic snapshot unavailable", command.execute(context, new String[] {"0"}));
        assertEquals(503, context.getHttpCode());
    }

    @Test
    void responseLimitCountsUtf8BytesRatherThanCharacters() {
        register();
        char[] characters = new char[1024];
        java.util.Arrays.fill(characters, '\u6c49');
        String version = new String(characters);
        Map<String, ResourceMetadata> resources = new LinkedHashMap<>();
        for (int i = 0; i < 64; i++) {
            resources.put(version + i, new ResourceMetadata(version, "", true, false, 1, "Rejected", version));
        }
        when(discovery.inspectResources()).thenReturn(resources);
        CommandContext context = new CommandContext("getXdsConfig");
        assertEquals(
                "xDS diagnostic page exceeds 512 KiB; use a smaller limit",
                command.execute(context, new String[] {"0", "resources", "0", "64"}));
        assertEquals(413, context.getHttpCode());
    }

    @Test
    void servingQueryDoesNotRequireAnOutboundRegistryAndUsesSelectedApplication() {
        ApplicationModel other = framework.newApplication();
        org.apache.dubbo.xds.security.XdsServerBindings.ServingStatus status =
                mock(org.apache.dubbo.xds.security.XdsServerBindings.ServingStatus.class);
        when(status.getPort()).thenReturn(17070);
        when(status.getState()).thenReturn(org.apache.dubbo.xds.security.XdsServerBindings.ServingStatus.State.SERVING);
        when(status.isServing()).thenReturn(true);
        when(status.getListenerName()).thenReturn("inbound-listener");
        when(status.getLastError()).thenReturn("Rejected: token=private-payload");
        try (org.mockito.MockedStatic<org.apache.dubbo.xds.security.XdsServerBindings> bindings =
                mockStatic(org.apache.dubbo.xds.security.XdsServerBindings.class)) {
            bindings.when(() -> org.apache.dubbo.xds.security.XdsServerBindings.inspect(application))
                    .thenReturn(Collections.singletonMap(17070, status));
            bindings.when(() -> org.apache.dubbo.xds.security.XdsServerBindings.inspect(other))
                    .thenReturn(Collections.emptyMap());
            String json = command.execute(
                    new CommandContext("getXdsConfig"),
                    new String[] {"--app", application.getInternalId(), "0", "serving"});
            Map<?, ?> own = output(json);
            assertEquals(0, own.get("registryCount"));
            assertEquals(1, own.get("servingPortCount"));
            assertEquals(true, own.get("servingReady"));
            assertFalse(json.contains("private-payload"));
            Map<?, ?> isolated = output(command.execute(
                    new CommandContext("getXdsConfig"), new String[] {"--app", other.getInternalId(), "0", "serving"}));
            assertEquals(0, isolated.get("servingPortCount"));
            assertTrue(((List<?>) isolated.get("rows")).isEmpty());
            verifyNoInteractions(discovery);
        }
    }

    private static Map<?, ?> output(String json) {
        return JsonUtils.toJavaObject(json, Map.class);
    }
}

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
package org.apache.dubbo.qos.command.impl;

import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;
import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.qos.api.BaseCommand;
import org.apache.dubbo.qos.api.Cmd;
import org.apache.dubbo.qos.api.CommandContext;
import org.apache.dubbo.qos.api.PermissionLevel;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiagnosticsCommandTest {
    private final FrameworkModel framework = new FrameworkModel();
    private final ApplicationModel application = framework.newApplication();

    @AfterEach
    void cleanup() {
        framework.destroy();
    }

    @Test
    void noArgumentsReturnDefaultApplicationStatesAndEvents() {
        DiagnosticRecorder recorder = DiagnosticRecorder.get(application);
        recorder.updateState(
                "directory", "discovery", "applied", "success", "", Collections.singletonMap("service", "Demo"));
        recorder.record("call-1", "rpc", "complete", "failure", "TIMEOUT", Collections.singletonMap("service", "Demo"));
        ApplicationModel other = framework.newApplication();
        DiagnosticRecorder.get(other)
                .record("other", "rpc", "complete", "failure", "TIMEOUT", Collections.singletonMap("service", "Demo"));
        Map<String, Object> page = GetDiagnostics.collect(framework, new String[0]);
        Map<?, ?> diagnostics = diagnostics(page);
        assertEquals(1, ((List<?>) diagnostics.get("states")).size());
        List<?> events = (List<?>) diagnostics.get("events");
        assertEquals(1, events.size());
        assertEquals("call-1", ((Map<?, ?>) events.get(0)).get("objectId"));
        assertEquals(
                application.getInternalId(),
                ((Map<?, ?>) ((List<?>) page.get("applications")).get(0)).get("applicationId"));
    }

    @Test
    void allApplicationsSummaryDoesNotEnumeratePrivateEventsOrCurrentAddresses() {
        DiagnosticRecorder.get(application)
                .record("call-1", "rpc", "complete", "failure", "TIMEOUT", Collections.singletonMap("service", "Demo"));
        Map<String, Object> summary = GetDiagnostics.collect(framework, new String[] {"--all"});
        List<?> applications = (List<?>) summary.get("applications");
        assertEquals(1, applications.size());
        Map<?, ?> diagnostics = (Map<?, ?>) ((Map<?, ?>) applications.get(0)).get("diagnostics");
        assertTrue(((List<?>) diagnostics.get("events")).isEmpty());
        assertTrue(((List<?>) diagnostics.get("states")).isEmpty());
    }

    @Test
    void defaultApplicationQuerySupportsServiceObjectAndIndependentCursors() {
        DiagnosticRecorder recorder = DiagnosticRecorder.get(application);
        recorder.updateState("call-1", "rpc", "current", "success", "", Collections.singletonMap("service", "Demo"));
        recorder.record("call-1", "rpc", "first", "failure", "TIMEOUT", Collections.singletonMap("service", "Demo"));
        recorder.record("call-1", "rpc", "second", "failure", "TIMEOUT", Collections.singletonMap("service", "Demo"));
        recorder.record(
                "unrelated", "rpc", "first", "failure", "TIMEOUT", Collections.singletonMap("service", "Other"));
        Map<?, ?> first =
                diagnostics(GetDiagnostics.collect(framework, new String[] {"Demo", "call-1", "0", "0", "1"}));
        assertEquals(1, ((List<?>) first.get("states")).size());
        assertEquals(true, first.get("hasMoreEvents"));
        Map<?, ?> next = diagnostics(GetDiagnostics.collect(framework, new String[] {
            "Demo",
            "call-1",
            String.valueOf(first.get("nextSequence")),
            String.valueOf(first.get("nextStateSequence")),
            "1"
        }));
        assertEquals(1, ((List<?>) next.get("events")).size());
        assertTrue(((List<?>) next.get("states")).isEmpty());
        assertEquals(false, next.get("hasMoreEvents"));
    }

    @Test
    void explicitApplicationSelectionAndDefaultAliasRemainWithinTheFramework() {
        ApplicationModel other = framework.newApplication();
        DiagnosticRecorder.get(other)
                .record("other", "rpc", "complete", "failure", "TIMEOUT", Collections.singletonMap("service", "Demo"));
        Map<?, ?> selected =
                diagnostics(GetDiagnostics.collect(framework, new String[] {"--app", other.getInternalId(), "Demo"}));
        assertEquals("other", ((Map<?, ?>) ((List<?>) selected.get("events")).get(0)).get("objectId"));
        assertTrue(((List<?>) diagnostics(GetDiagnostics.collect(framework, new String[] {"--app", "default", "Demo"}))
                        .get("events"))
                .isEmpty());
        FrameworkModel empty = new FrameworkModel();
        try {
            assertThrows(IllegalArgumentException.class, () -> GetDiagnostics.collect(empty, new String[0]));
            assertTrue(empty.getApplicationModels().isEmpty());
            assertTrue(((List<?>) GetDiagnostics.collect(empty, new String[] {"--all"})
                            .get("applications"))
                    .isEmpty());
        } finally {
            empty.destroy();
        }
    }

    @Test
    void exactServiceAndApplicationFilteringWithIndependentCursors() {
        DiagnosticRecorder recorder = DiagnosticRecorder.get(application);
        recorder.updateState(
                "directory", "discovery", "applied", "success", "", Collections.singletonMap("service", "Demo"));
        recorder.record("call-1", "rpc", "complete", "failure", "TIMEOUT", Collections.singletonMap("service", "Demo"));
        recorder.record("call-2", "rpc", "complete", "failure", "TIMEOUT", Collections.singletonMap("service", "Demo"));
        ApplicationModel other = framework.newApplication();
        DiagnosticRecorder.get(other)
                .record("other", "rpc", "complete", "failure", "TIMEOUT", Collections.singletonMap("service", "Demo"));
        Map<String, Object> page = GetDiagnostics.collect(
                framework, new String[] {application.getInternalId(), "Demo", "-", "0", "0", "1"});
        Map<?, ?> diagnostics = diagnostics(page);
        assertEquals(1, ((List<?>) diagnostics.get("events")).size());
        assertEquals(1, ((List<?>) diagnostics.get("states")).size());
        assertEquals(true, diagnostics.get("hasMoreEvents"));
        Map<?, ?> next = diagnostics(GetDiagnostics.collect(framework, new String[] {
            application.getInternalId(),
            "Demo",
            "-",
            String.valueOf(diagnostics.get("nextSequence")),
            String.valueOf(diagnostics.get("nextStateSequence")),
            "1"
        }));
        assertEquals(1, ((List<?>) next.get("events")).size());
        assertTrue(((List<?>) next.get("states")).isEmpty());
    }

    @Test
    void queryRejectsOversizedPagesAndInvalidCursors() {
        CommandContext context = new CommandContext("getDiagnostics");
        new GetDiagnostics(framework)
                .execute(context, new String[] {application.getInternalId(), "-", "-", "0", "0", "65"});
        assertEquals(400, context.getHttpCode());
        context = new CommandContext("getDiagnostics");
        new GetDiagnostics(framework).execute(context, new String[] {application.getInternalId(), "-", "-", "-1"});
        assertEquals(400, context.getHttpCode());
    }

    @Test
    void jsonQueryCanBeParsedByHttpClients() {
        String json = new GetDiagnostics(framework)
                .execute(new CommandContext("getDiagnostics"), new String[] {application.getInternalId()});
        Map<?, ?> result = JsonUtils.toJavaObject(json, Map.class);
        assertEquals(1, result.get("schemaVersion"));
        assertEquals(1, ((List<?>) result.get("applications")).size());
    }

    @Test
    void detailCaptureIsRestrictedToTheSelectedApplicationAndMethod() {
        ApplicationModel other = framework.newApplication();
        CommandContext context = new CommandContext("enableDiagnostics");
        String response = new EnableDiagnostics(framework)
                .execute(context, new String[] {application.getInternalId(), "Demo", "60", "sayHello"});
        assertTrue(response.startsWith("OK"));
        assertTrue(DiagnosticRecorder.get(application).isDetailed("Demo", "sayHello"));
        assertFalse(DiagnosticRecorder.get(application).isDetailed("Demo", "otherMethod"));
        assertFalse(DiagnosticRecorder.get(other).isDetailed("Demo", "sayHello"));
    }

    @Test
    void defaultApplicationCaptureAndExplicitCaptureSelectTheRequestedApplication() {
        ApplicationModel other = framework.newApplication();
        EnableDiagnostics command = new EnableDiagnostics(framework);
        String response =
                command.execute(new CommandContext("enableDiagnostics"), new String[] {"Demo", "60", "sayHello"});
        assertTrue(response.startsWith("OK"));
        assertTrue(DiagnosticRecorder.get(application).isDetailed("Demo", "sayHello"));
        assertFalse(DiagnosticRecorder.get(application).isDetailed("Demo", "otherMethod"));
        assertFalse(DiagnosticRecorder.get(other).isDetailed("Demo", "sayHello"));
        response = command.execute(
                new CommandContext("enableDiagnostics"), new String[] {"--app", other.getInternalId(), "Demo", "60"});
        assertTrue(response.startsWith("OK"));
        assertTrue(DiagnosticRecorder.get(other).isDetailed("Demo", "anyMethod"));
    }

    @Test
    void malformedOrUnknownApplicationSelectorsNeverFallBackToDefaultCapture() {
        for (String[] args : new String[][] {{"--app"}, {"--app", "--all"}, {"--unknown", "Demo"}}) {
            CommandContext context = new CommandContext("getDiagnostics");
            new GetDiagnostics(framework).execute(context, args);
            assertEquals(400, context.getHttpCode());
        }
        CommandContext context = new CommandContext("enableDiagnostics");
        new EnableDiagnostics(framework).execute(context, new String[] {"--app", "missing", "Demo", "60"});
        assertEquals(404, context.getHttpCode());
        assertFalse(DiagnosticRecorder.get(application).isDetailed("Demo", "sayHello"));
    }

    @Test
    void captureRejectsInvalidLifetimeAndDisabledApplications() {
        CommandContext context = new CommandContext("enableDiagnostics");
        new EnableDiagnostics(framework).execute(context, new String[] {application.getInternalId(), "Demo", "3601"});
        assertEquals(400, context.getHttpCode());
        DiagnosticRecorder.get(application).configure(key -> key.equals("dubbo.diagnostics.enabled") ? "false" : null);
        context = new CommandContext("enableDiagnostics");
        new EnableDiagnostics(framework).execute(context, new String[] {"Demo", "60"});
        assertEquals(409, context.getHttpCode());
    }

    @Test
    void commandExtensionsKeepPrivatePermissionRequirement() {
        assertEquals(
                PermissionLevel.PRIVATE,
                GetDiagnostics.class.getAnnotation(Cmd.class).requiredPermissionLevel());
        assertEquals(
                PermissionLevel.PRIVATE,
                EnableDiagnostics.class.getAnnotation(Cmd.class).requiredPermissionLevel());
        assertNotNull(framework.getExtensionLoader(BaseCommand.class).getExtension("getDiagnostics"));
        assertNotNull(framework.getExtensionLoader(BaseCommand.class).getExtension("enableDiagnostics"));
    }

    private Map<?, ?> diagnostics(Map<String, Object> page) {
        List<?> applications = (List<?>) page.get("applications");
        assertEquals(1, applications.size());
        return (Map<?, ?>) ((Map<?, ?>) applications.get(0)).get("diagnostics");
    }
}

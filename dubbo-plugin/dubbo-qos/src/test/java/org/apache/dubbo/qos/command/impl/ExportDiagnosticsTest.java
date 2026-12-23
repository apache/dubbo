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

import org.apache.dubbo.common.diagnostics.DiagnosticPaths;
import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;
import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.qos.api.Cmd;
import org.apache.dubbo.qos.api.CommandContext;
import org.apache.dubbo.qos.api.PermissionLevel;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExportDiagnosticsTest {
    @TempDir
    Path directory;

    private final FrameworkModel framework = new FrameworkModel();
    private final ApplicationModel application = framework.newApplication();

    @AfterEach
    void cleanup() {
        framework.destroy();
    }

    @Test
    void omittedApplicationExportsDefaultRecordsAndHonorsServiceFilter() throws Exception {
        application
                .modelEnvironment()
                .setAppExternalConfigMap(Collections.singletonMap("dubbo.diagnostics.directory", directory.toString()));
        DiagnosticRecorder recorder = DiagnosticRecorder.get(application);
        recorder.record(
                "default-demo",
                "rpc",
                "call.complete",
                "failure",
                "TIMEOUT",
                Collections.singletonMap("service", "Demo"));
        recorder.record(
                "default-other",
                "rpc",
                "call.complete",
                "failure",
                "TIMEOUT",
                Collections.singletonMap("service", "Other"));
        ApplicationModel other = framework.newApplication();
        DiagnosticRecorder.get(other)
                .record(
                        "other-app",
                        "rpc",
                        "call.complete",
                        "failure",
                        "TIMEOUT",
                        Collections.singletonMap("service", "Demo"));
        ExportDiagnostics command = new ExportDiagnostics(framework, Runnable::run);
        Map<?, ?> complete = JsonUtils.toJavaObject(
                command.execute(new CommandContext("exportDiagnostics"), new String[] {"Demo"}), Map.class);
        assertEquals("COMPLETE", complete.get("status"));
        assertEquals(application.getInternalId(), complete.get("applicationId"));
        String json = new String(Files.readAllBytes(Paths.get((String) complete.get("path"))), StandardCharsets.UTF_8);
        assertTrue(json.contains("default-demo"));
        assertFalse(json.contains("default-other"));
        assertFalse(json.contains("other-app"));

        complete = JsonUtils.toJavaObject(
                command.execute(new CommandContext("exportDiagnostics"), new String[0]), Map.class);
        assertEquals("COMPLETE", complete.get("status"));
        json = new String(Files.readAllBytes(Paths.get((String) complete.get("path"))), StandardCharsets.UTF_8);
        assertTrue(json.contains("default-demo"));
        assertTrue(json.contains("default-other"));
        assertFalse(json.contains("other-app"));
    }

    @Test
    void explicitApplicationExportDoesNotUseDefaultApplication() throws Exception {
        ApplicationModel other = framework.newApplication();
        other.modelEnvironment()
                .setAppExternalConfigMap(Collections.singletonMap("dubbo.diagnostics.directory", directory.toString()));
        DiagnosticRecorder.get(other)
                .record(
                        "selected-app",
                        "rpc",
                        "call.complete",
                        "failure",
                        "TIMEOUT",
                        Collections.singletonMap("service", "Demo"));
        Map<?, ?> complete = JsonUtils.toJavaObject(
                new ExportDiagnostics(framework, Runnable::run)
                        .execute(
                                new CommandContext("exportDiagnostics"),
                                new String[] {"--app", other.getInternalId(), "Demo"}),
                Map.class);
        assertEquals("COMPLETE", complete.get("status"));
        assertEquals(other.getInternalId(), complete.get("applicationId"));
        assertTrue(Paths.get((String) complete.get("path")).startsWith(directory));
    }

    @Test
    void reportIsWrittenOffTheCommandThreadAndCanBeQueriedByJobId() throws Exception {
        application
                .modelEnvironment()
                .setAppExternalConfigMap(Collections.singletonMap("dubbo.diagnostics.directory", directory.toString()));
        DiagnosticRecorder.get(application)
                .record(
                        "call-1",
                        "rpc",
                        "call.complete",
                        "failure",
                        "TIMEOUT",
                        Collections.singletonMap("service", "Demo"));
        List<Runnable> pending = new ArrayList<>();
        ExportDiagnostics command = new ExportDiagnostics(framework, pending::add);
        Map<?, ?> response = JsonUtils.toJavaObject(
                command.execute(
                        new CommandContext("exportDiagnostics"), new String[] {application.getInternalId(), "Demo"}),
                Map.class);
        assertEquals("QUEUED", response.get("status"));
        assertEquals(null, response.get("path"));
        assertFalse(Files.exists(directory.resolve("report.json")));
        pending.remove(0).run();
        Map<?, ?> complete = JsonUtils.toJavaObject(
                command.execute(
                        new CommandContext("exportDiagnostics"),
                        new String[] {"status", (String) response.get("jobId")}),
                Map.class);
        assertEquals("COMPLETE", complete.get("status"));
        Path report = Paths.get((String) complete.get("path"));
        assertTrue(report.startsWith(directory));
        String json = new String(Files.readAllBytes(report), StandardCharsets.UTF_8);
        Map<?, ?> contents = JsonUtils.toJavaObject(json, Map.class);
        assertEquals(false, contents.get("truncated"));
        assertTrue(json.contains("TIMEOUT"));
        assertTrue(Files.size(report) <= 2 * 1024 * 1024);
    }

    @Test
    void reportLimitProducesValidJsonWithVisibleTruncationAndResumeCursors() throws Exception {
        Map<String, String> configuration = new LinkedHashMap<>();
        configuration.put("dubbo.diagnostics.directory", directory.toString());
        configuration.put("dubbo.diagnostics.report.max-bytes", "262144");
        application.modelEnvironment().setAppExternalConfigMap(configuration);
        Map<String, String> details = new LinkedHashMap<>();
        String value = String.join("", Collections.nCopies(1024, "x"));
        for (int index = 0; index < 28; index++) {
            details.put("field" + index, value);
        }
        for (int index = 0; index < 30; index++) {
            DiagnosticRecorder.get(application)
                    .record("call-" + index, "rpc", "call.complete", "failure", "TIMEOUT", details);
        }
        ExportDiagnostics command = new ExportDiagnostics(framework, Runnable::run);
        Map<?, ?> complete = JsonUtils.toJavaObject(
                command.execute(new CommandContext("exportDiagnostics"), new String[] {application.getInternalId()}),
                Map.class);
        assertEquals("COMPLETE", complete.get("status"));
        Path report = Paths.get((String) complete.get("path"));
        assertTrue(Files.size(report) <= 262144);
        Map<?, ?> contents =
                JsonUtils.toJavaObject(new String(Files.readAllBytes(report), StandardCharsets.UTF_8), Map.class);
        assertEquals(true, contents.get("truncated"));
        assertTrue(((Number) contents.get("nextSequence")).longValue() > 0);
    }

    @Test
    void retentionCleansInactiveProcessReportsButProtectsActiveWriters() throws Exception {
        Path old = directory.resolve("process-11-100");
        Path active = directory.resolve("process-12-100");
        Files.createDirectories(old);
        Files.createDirectories(active);
        Files.write(old.resolve(DiagnosticReportRetention.OWNER), new byte[0]);
        Path oldReport = old.resolve("report-export-old.json");
        Path activeReport = active.resolve("report-export-active.json");
        Files.write(oldReport, new byte[1]);
        Files.write(activeReport, new byte[1]);
        FileTime expired = FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(8));
        Files.setLastModifiedTime(oldReport, expired);
        Files.setLastModifiedTime(activeReport, expired);
        Path activeMarker = active.resolve(DiagnosticReportRetention.OWNER);
        application
                .modelEnvironment()
                .setAppExternalConfigMap(Collections.singletonMap("dubbo.diagnostics.directory", directory.toString()));
        try (FileChannel channel = FileChannel.open(activeMarker, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock lease = channel.lock()) {
            Map<?, ?> job = JsonUtils.toJavaObject(
                    new ExportDiagnostics(framework, Runnable::run)
                            .execute(new CommandContext("exportDiagnostics"), new String[] {application.getInternalId()
                            }),
                    Map.class);
            assertEquals("COMPLETE", job.get("status"));
            assertFalse(Files.exists(oldReport));
            assertTrue(Files.exists(activeReport));
            Path report = Paths.get((String) job.get("path"));
            if (report.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(report)));
            }
        }
    }

    @Test
    void permissionAndMissingApplicationChecksApplyBeforeCreatingAFile() {
        assertEquals(
                PermissionLevel.PRIVATE,
                ExportDiagnostics.class.getAnnotation(Cmd.class).requiredPermissionLevel());
        CommandContext context = new CommandContext("exportDiagnostics");
        new ExportDiagnostics(framework, Runnable::run).execute(context, new String[] {"--app", "missing"});
        assertEquals(404, context.getHttpCode());
    }

    @Test
    void currentProcessReportHistoryIsBoundedAndUnrelatedFilesArePreserved() throws Exception {
        Path process = directory.resolve(DiagnosticPaths.processId());
        Files.createDirectories(process);
        Files.write(process.resolve(DiagnosticReportRetention.OWNER), new byte[0]);
        for (int index = 0; index < 50; index++) {
            Files.write(process.resolve("report-export-" + Integer.toString(index, 36) + ".json"), new byte[1]);
        }
        Path unrelated = process.resolve("application-report.json");
        Files.write(unrelated, new byte[1]);
        application
                .modelEnvironment()
                .setAppExternalConfigMap(Collections.singletonMap("dubbo.diagnostics.directory", directory.toString()));
        Map<?, ?> job = JsonUtils.toJavaObject(
                new ExportDiagnostics(framework, Runnable::run)
                        .execute(new CommandContext("exportDiagnostics"), new String[] {application.getInternalId()}),
                Map.class);
        assertEquals("COMPLETE", job.get("status"));
        try (Stream<Path> files = Files.list(process)) {
            assertTrue(files.filter(path -> path.getFileName().toString().startsWith("report-export-"))
                            .count()
                    <= 20);
        }
        assertTrue(Files.exists(unrelated));
        assertTrue(Files.exists(Paths.get((String) job.get("path"))));
    }
}

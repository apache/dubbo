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

import org.apache.dubbo.common.config.Configuration;
import org.apache.dubbo.common.diagnostics.DiagnosticPaths;
import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;
import org.apache.dubbo.common.threadpool.manager.FrameworkExecutorRepository;
import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.qos.api.BaseCommand;
import org.apache.dubbo.qos.api.Cmd;
import org.apache.dubbo.qos.api.CommandContext;
import org.apache.dubbo.qos.api.PermissionLevel;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Cmd(
        name = "exportDiagnostics",
        summary = "Export a bounded diagnostic report asynchronously or query its job status.",
        example = {
            "exportDiagnostics",
            "exportDiagnostics com.example.DemoService",
            "exportDiagnostics --app 1.1 com.example.DemoService",
            "exportDiagnostics status export-1"
        },
        requiredPermissionLevel = PermissionLevel.PRIVATE)
public class ExportDiagnostics implements BaseCommand {
    private static final Semaphore EXPORT_PERMITS = new Semaphore(2);
    private static final Object FILE_RETENTION_LOCK = new Object();
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final FrameworkModel framework;
    private final Executor executor;

    public ExportDiagnostics(FrameworkModel framework) {
        this(
                framework,
                framework
                        .getBeanFactory()
                        .getBean(FrameworkExecutorRepository.class)
                        .getSharedExecutor());
    }

    ExportDiagnostics(FrameworkModel framework, Executor executor) {
        this.framework = framework;
        this.executor = executor;
    }

    @Override
    public String execute(CommandContext context, String[] args) {
        if (args != null && args.length > 0 && args[0].equals("status")) {
            if (args.length != 2) {
                context.setHttpCode(400);
                return "Usage: exportDiagnostics status jobId";
            }
            synchronized (jobs) {
                pruneJobs();
                Job job = jobs.get(args[1]);
                if (job == null) {
                    context.setHttpCode(404);
                    return "Export job not found or expired";
                }
                return JsonUtils.toJson(job.snapshot());
            }
        }
        DiagnosticCommandArguments selection;
        try {
            selection = DiagnosticCommandArguments.parse(args);
            args = selection.values();
            if (args.length > 2) {
                throw new IllegalArgumentException(
                        "Usage: exportDiagnostics [--app applicationId] [service|- [objectId|-]] | exportDiagnostics status jobId");
            }
        } catch (IllegalArgumentException exception) {
            context.setHttpCode(400);
            return exception.getMessage();
        }
        ApplicationModel selected = selection.select(framework);
        if (selected == null) {
            context.setHttpCode(404);
            return selection.notFoundMessage();
        }
        String service = args.length > 0 && !args[0].equals("-") ? args[0] : "";
        String objectId = args.length > 1 && !args[1].equals("-") ? args[1] : "";
        if (service.length() > 1024 || objectId.length() > 1024) {
            context.setHttpCode(400);
            return "Filter values must not exceed 1024 characters";
        }
        if (!EXPORT_PERMITS.tryAcquire()) {
            context.setHttpCode(429);
            return "Two diagnostic exports are already active";
        }
        Job job = null;
        try {
            Configuration configuration = selected.modelEnvironment().getConfiguration();
            Path directory = DiagnosticPaths.resolve(configuration.getString(
                            "dubbo.diagnostics.directory",
                            DiagnosticPaths.defaultRoot().resolve("diagnostics").toString()))
                    .resolve(DiagnosticPaths.processId());
            int maxBytes = reportLimit(configuration);
            job = new Job(selected.getInternalId(), service, objectId, directory, maxBytes);
            synchronized (jobs) {
                pruneJobs();
                if (jobs.size() >= 16) {
                    Iterator<Job> oldest = jobs.values().iterator();
                    while (oldest.hasNext()) {
                        if (oldest.next().finished != 0) {
                            oldest.remove();
                            break;
                        }
                    }
                    if (jobs.size() >= 16) {
                        throw new RejectedExecutionException("Job history is full");
                    }
                }
                jobs.put(job.id, job);
            }
            Job submitted = job;
            executor.execute(() -> {
                try {
                    export(submitted);
                } catch (Exception | LinkageError error) {
                    submitted.error = error.getClass().getName();
                    submitted.status = "FAILED";
                } finally {
                    submitted.finished = System.nanoTime();
                    EXPORT_PERMITS.release();
                }
            });
        } catch (RejectedExecutionException error) {
            if (job != null) {
                job.error = error.getClass().getName();
                job.status = "FAILED";
                job.finished = System.nanoTime();
            }
            EXPORT_PERMITS.release();
            context.setHttpCode(503);
            return "Diagnostic export executor rejected the job";
        } catch (RuntimeException error) {
            EXPORT_PERMITS.release();
            context.setHttpCode(400);
            return "Invalid diagnostic export configuration: "
                    + error.getClass().getSimpleName();
        }
        context.setHttpCode(202);
        return JsonUtils.toJson(job.snapshot());
    }

    private void export(Job job) throws IOException {
        job.status = "RUNNING";
        DiagnosticPaths.createPrivateDirectories(job.directory);
        Path output = job.directory.resolve("report-" + job.id + ".json");
        Path temporary = output.resolveSibling(output.getFileName() + ".part");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(
                "{\"schemaVersion\":1,\"consistency\":\"paginated-live\",\"pages\":[".getBytes(StandardCharsets.UTF_8));
        long events = 0;
        long states = 0;
        int limit = 16;
        boolean truncated = false;
        boolean first = true;
        for (int page = 0; page < 1024; page++) {
            Map<String, Object> snapshot = GetDiagnostics.collect(framework, new String[] {
                job.applicationId,
                job.service.isEmpty() ? "-" : job.service,
                job.objectId.isEmpty() ? "-" : job.objectId,
                String.valueOf(events),
                String.valueOf(states),
                String.valueOf(limit)
            });
            byte[] encoded = JsonUtils.toJson(snapshot).getBytes(StandardCharsets.UTF_8);
            if (bytes.size() + encoded.length + 128 > job.maxBytes) {
                if (limit > 1) {
                    limit = Math.max(1, limit / 2);
                    page--;
                    continue;
                }
                truncated = true;
                break;
            }
            if (!first) {
                bytes.write(',');
            }
            bytes.write(encoded);
            first = false;
            Map<?, ?> application = (Map<?, ?>) ((List<?>) snapshot.get("applications")).get(0);
            Map<?, ?> diagnostics = (Map<?, ?>) application.get("diagnostics");
            events = ((Number) diagnostics.get("nextSequence")).longValue();
            states = ((Number) diagnostics.get("nextStateSequence")).longValue();
            if (!Boolean.TRUE.equals(diagnostics.get("hasMoreEvents"))
                    && !Boolean.TRUE.equals(diagnostics.get("hasMoreStates"))) {
                break;
            }
            if (page == 1023) {
                truncated = true;
            }
        }
        bytes.write(("],\"truncated\":" + truncated + ",\"nextSequence\":" + events + ",\"nextStateSequence\":" + states
                        + "}")
                .getBytes(StandardCharsets.UTF_8));
        synchronized (FILE_RETENTION_LOCK) {
            Path marker = job.directory.resolve(DiagnosticReportRetention.OWNER);
            try (FileChannel owner = FileChannel.open(marker, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock lease = owner.lock()) {
                try {
                    Files.createFile(temporary, DiagnosticPaths.privateFilePermissions(temporary));
                    Files.write(temporary, bytes.toByteArray(), StandardOpenOption.WRITE);
                    try {
                        Files.move(temporary, output, StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException unsupported) {
                        Files.move(temporary, output);
                    }
                } finally {
                    Files.deleteIfExists(temporary);
                }
                job.path = output.toString();
                job.bytes = bytes.size();
                job.truncated = truncated;
                try {
                    DiagnosticReportRetention.cleanup(job.directory, output);
                } catch (IOException error) {
                    job.retentionError = error.getClass().getName();
                }
            }
        }
        job.status = "COMPLETE";
    }

    private int reportLimit(Configuration configuration) {
        try {
            return Math.max(
                    256 * 1024,
                    Math.min(
                            16 * 1024 * 1024,
                            configuration.getInt("dubbo.diagnostics.report.max-bytes", 2 * 1024 * 1024)));
        } catch (NumberFormatException ignored) {
            return 2 * 1024 * 1024;
        }
    }

    private void pruneJobs() {
        long now = System.nanoTime();
        jobs.values().removeIf(job -> job.finished != 0 && now - job.finished > TimeUnit.HOURS.toNanos(1));
    }

    private static final class Job {
        private final String id = DiagnosticRecorder.newId("export");
        private final String applicationId;
        private final String service;
        private final String objectId;
        private final Path directory;
        private final int maxBytes;
        private volatile String status = "QUEUED";
        private volatile String path;
        private volatile String error;
        private volatile String retentionError;
        private volatile int bytes;
        private volatile boolean truncated;
        private volatile long finished;

        private Job(String applicationId, String service, String objectId, Path directory, int maxBytes) {
            this.applicationId = applicationId;
            this.service = service;
            this.objectId = objectId;
            this.directory = directory;
            this.maxBytes = maxBytes;
        }

        private Map<String, Object> snapshot() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("jobId", id);
            result.put("status", status);
            result.put("applicationId", applicationId);
            result.put("path", path);
            result.put("bytes", bytes);
            result.put("truncated", truncated);
            result.put("errorType", error);
            result.put("retentionErrorType", retentionError);
            return result;
        }
    }
}

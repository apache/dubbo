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
package org.apache.dubbo.common.diagnostics;

import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.common.utils.NamedThreadFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/** A process-wide, bounded writer for automatic timeout evidence. */
final class DiagnosticTimeoutArchive {
    private static final int MAX_FILES = 20;
    private static final int MAX_FILE_BYTES = 2 * 1024 * 1024;
    private static final ErrorTypeAwareLogger LOGGER =
            LoggerFactory.getErrorTypeAwareLogger(DiagnosticTimeoutArchive.class);
    private static final ThreadPoolExecutor WRITER = new ThreadPoolExecutor(
            0,
            1,
            30,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16),
            new NamedThreadFactory("dubbo-diagnostic-archive", true));
    private final Path directory;
    private final LongAdder completed = new LongAdder();
    private final LongAdder dropped = new LongAdder();
    private final LongAdder failed = new LongAdder();

    DiagnosticTimeoutArchive(Path directory) {
        this.directory = directory.resolve(DiagnosticPaths.processId());
    }

    void enqueue(String callId, Map<String, Object> evidence) {
        try {
            WRITER.execute(() -> {
                try {
                    write(callId, evidence);
                    completed.increment();
                } catch (IOException | RuntimeException error) {
                    failed.increment();
                    if (LOGGER.isDebugEnabled()) {
                        LOGGER.debug("Could not write a timeout diagnostic archive", error);
                    }
                }
            });
        } catch (RejectedExecutionException full) {
            dropped.increment();
        }
    }

    long completed() {
        return completed.sum();
    }

    long dropped() {
        return dropped.sum();
    }

    long failed() {
        return failed.sum();
    }

    private void write(String callId, Map<String, Object> evidence) throws IOException {
        byte[] json = JsonUtils.toJson(evidence).getBytes(StandardCharsets.UTF_8);
        if (json.length > MAX_FILE_BYTES) {
            throw new IOException("Timeout archive exceeds its byte budget");
        }
        DiagnosticPaths.createPrivateDirectories(directory);
        Path target = directory.resolve("timeout-" + callId + ".json");
        Path temporary = target.resolveSibling(target.getFileName() + ".part");
        prune();
        try {
            Files.createFile(temporary, DiagnosticPaths.privateFilePermissions(temporary));
            Files.write(temporary, json, StandardOpenOption.WRITE);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void prune() throws IOException {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory, "timeout-call-*.json")) {
            for (Path entry : entries) {
                if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    files.add(entry);
                }
            }
        }
        files.sort(Comparator.comparingLong(DiagnosticTimeoutArchive::modified));
        long oldest = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7);
        for (int index = 0; index < files.size(); index++) {
            Path file = files.get(index);
            if (index < files.size() - MAX_FILES + 1 || modified(file) < oldest) {
                Files.deleteIfExists(file);
            }
        }
    }

    private static long modified(Path path) {
        try {
            return Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis();
        } catch (IOException ignored) {
            return Long.MAX_VALUE;
        }
    }
}

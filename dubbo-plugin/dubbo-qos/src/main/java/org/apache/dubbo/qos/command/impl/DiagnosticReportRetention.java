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

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Bounds reports across owned process directories. Marker files remain to keep lock identity stable. */
final class DiagnosticReportRetention {
    static final String OWNER = ".dubbo-report-owner";

    private DiagnosticReportRetention() {}

    static void cleanup(Path directory, Path newest) throws IOException {
        List<Path> reports = new ArrayList<>();
        collectReports(directory, reports);
        try (DirectoryStream<Path> directories = Files.newDirectoryStream(directory.getParent())) {
            int visited = 0;
            for (Path process : directories) {
                if (++visited > 1024 || reports.size() >= 1024) {
                    break;
                }
                if (process.equals(directory)
                        || !process.getFileName().toString().matches("process-[a-zA-Z0-9_-]+-[0-9]+")
                        || !Files.isDirectory(process, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(process.resolve(OWNER), LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                collectReports(process, reports);
            }
        }
        reports.sort(Comparator.comparingLong(DiagnosticReportRetention::modified));
        long total = 0;
        for (Path report : reports) {
            total += Files.size(report);
        }
        int count = reports.size();
        long oldest = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7);
        for (Path report : reports) {
            if (report.equals(newest) || count <= 20 && total <= 40L * 1024 * 1024 && modified(report) >= oldest) {
                continue;
            }
            if (report.getParent().equals(directory)) {
                long removed = Files.size(report);
                Files.deleteIfExists(report);
                total -= removed;
                count--;
                continue;
            }
            try (FileChannel owner = FileChannel.open(report.getParent().resolve(OWNER), StandardOpenOption.WRITE)) {
                FileLock lock;
                try {
                    lock = owner.tryLock();
                } catch (OverlappingFileLockException protectedProcess) {
                    continue;
                }
                if (lock == null) {
                    continue;
                }
                try (FileLock held = lock) {
                    if (!Files.isRegularFile(report, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    long removed = Files.size(report);
                    Files.delete(report);
                    total -= removed;
                    count--;
                }
            } catch (IOException ignored) {
                /* Preserve concurrently removed or inaccessible reports. */
            }
        }
    }

    private static void collectReports(Path process, List<Path> reports) throws IOException {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(process)) {
            for (Path report : files) {
                if (report.getFileName().toString().matches("report-export-[a-z0-9-]+\\.json")
                        && Files.isRegularFile(report, LinkOption.NOFOLLOW_LINKS)) {
                    reports.add(report);
                }
                if (reports.size() >= 1024) {
                    break;
                }
            }
        }
    }

    private static long modified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException ignored) {
            return 0;
        }
    }
}

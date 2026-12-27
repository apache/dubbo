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
package org.apache.dubbo.xds.registry;

import org.apache.dubbo.metadata.MetadataInfo;
import org.apache.dubbo.metadata.report.MetadataReport;
import org.apache.dubbo.metadata.report.identifier.SubscriberMetadataIdentifier;

import java.util.Collections;
import java.util.HashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Isolate optional center IO from registration, endpoint probes and agent heartbeats. */
final class ManagedMetadataStore implements AutoCloseable {
    private final MetadataReport report;
    private final ScheduledThreadPoolExecutor io = new ScheduledThreadPoolExecutor(3, r -> {
        Thread thread = new Thread(r, "dubbo-xds-report");
        thread.setDaemon(true);
        return thread;
    });
    private final Semaphore reads = new Semaphore(2);
    private ScheduledFuture<?> pending;
    private long generation;

    ManagedMetadataStore(MetadataReport report) {
        this.report = report;
        io.setRemoveOnCancelPolicy(true);
    }

    MetadataInfo read(String app, String revision, int timeoutMillis) throws InterruptedException {
        // Saturated or slow center: immediately use the already authenticated endpoint.
        if (!reads.tryAcquire()) return null;
        try {
            Future<MetadataInfo> result = io.submit(() ->
                    report.getAppMetadata(new SubscriberMetadataIdentifier(app, revision), Collections.emptyMap()));
            try {
                return result.get(Math.min(1000, timeoutMillis), TimeUnit.MILLISECONDS);
            } catch (ExecutionException | TimeoutException unavailable) {
                return null;
            } finally {
                if (!result.isDone()) result.cancel(true);
            }
        } catch (RejectedExecutionException closed) {
            return null;
        } finally {
            reads.release();
        }
    }

    synchronized void publish(MetadataInfo info) {
        withdraw();
        if (io.isShutdown() || !report.shouldReportMetadata()) return;
        // The live MetadataInfo is mutable and clone() omits the serialized content.
        MetadataInfo snapshot = new MetadataInfo(info.getApp(), null, new HashMap<>(info.getServices()));
        if (!snapshot.calAndGetRevision().equals(info.getRevision())) return;
        long version = generation;
        pending = io.schedule(() -> send(snapshot, version, 1), 0, TimeUnit.SECONDS);
    }

    private void send(MetadataInfo info, long version, int delay) {
        try {
            report.publishAppMetadata(new SubscriberMetadataIdentifier(info.getApp(), info.getRevision()), info);
        } catch (RuntimeException unavailable) {
            synchronized (this) {
                if (generation != version || io.isShutdown()) return;
                pending = io.schedule(() -> send(info, version, Math.min(delay * 2, 30)), delay, TimeUnit.SECONDS);
            }
        }
    }

    synchronized void withdraw() {
        generation++;
        if (pending != null) pending.cancel(false);
        pending = null;
    }

    @Override
    public synchronized void close() {
        withdraw();
        io.shutdownNow();
    }
}

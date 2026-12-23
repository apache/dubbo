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
import org.apache.dubbo.metadata.MetadataService;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.xds.managed.MetadataRevisions;
import org.apache.dubbo.xds.workload.v2.MetadataReads;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** One binding and one membership generation. A hint never replaces an endpoint probe. */
final class RevisionCache {
    private final MetadataRevisions hints;
    private final long lifetimeNanos;
    private final ManagedMetadataStore report;
    private final AtomicLong confirmed = new AtomicLong();
    private final AtomicLong centerReads = new AtomicLong();
    private final AtomicLong directReads = new AtomicLong();
    private final Map<List<?>, Lookup> lookups = new LinkedHashMap<>();

    RevisionCache(MetadataRevisions hints, long lifetimeMillis, ManagedMetadataStore report) {
        this.report = report;
        this.hints = hints;
        this.lifetimeNanos = TimeUnit.MILLISECONDS.toNanos(lifetimeMillis);
    }

    // Only transfer completed, verified payloads under the same Service UID, source
    // and account. Never copy an in-flight RPC or reset the original expiry time.
    RevisionCache advance(MetadataRevisions next) {
        RevisionCache cache = new RevisionCache(next, TimeUnit.NANOSECONDS.toMillis(lifetimeNanos), report);
        if (next.sameAuthority(hints)) {
            synchronized (lookups) {
                long now = System.nanoTime();
                lookups.forEach((key, lookup) -> {
                    if (lookup.verified
                            && lookup.task.isDone()
                            && now - lookup.created < lifetimeNanos
                            && next.matches(lookup.application, lookup.revision)) cache.lookups.put(key, lookup);
                });
            }
        }
        return cache;
    }

    MetadataReads statistics() {
        return MetadataReads.newBuilder()
                .setConfirmed(confirmed.get())
                .setCenter(centerReads.get())
                .setDirect(directReads.get())
                .build();
    }

    MetadataInfo lookup(MetadataService service, MetadataEntryOptions options, XdsEndpoint endpoint) throws Exception {
        String revision;
        try {
            revision = service.getMetadataRevision();
        } catch (RuntimeException error) {
            // EDS can still contain an older endpoint during an upgrade.
            if (TriRpcStatus.getStatus(error).code == TriRpcStatus.Code.UNIMPLEMENTED) return null;
            throw error;
        }
        if (!hints.matches(options.application, revision)) return null;

        confirmed.incrementAndGet();
        List<?> key = Arrays.asList(options, endpoint.metadataScope(), revision);
        Lookup lookup;
        synchronized (lookups) {
            lookup = lookups.get(key);
            if (lookup == null || System.nanoTime() - lookup.created >= lifetimeNanos) {
                lookup = new Lookup(
                        service,
                        options.application,
                        revision,
                        report,
                        options.timeoutMillis,
                        centerReads,
                        directReads);
                lookups.put(key, lookup);
                if (lookups.size() > 256)
                    lookups.remove(lookups.keySet().iterator().next());
            }
        }
        // No nested worker submission: one worker performs the RPC, the others await it.
        lookup.task.run();
        try {
            return lookup.task.get(options.timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (ExecutionException failure) {
            synchronized (lookups) {
                lookups.remove(key, lookup);
            }
            Throwable cause = failure.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw failure;
        }
    }

    static final class InvalidMetadata extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        InvalidMetadata() {
            super("Inconsistent application metadata revision");
        }
    }

    private static final class Lookup {
        final String application;
        final String revision;
        volatile boolean verified;
        final long created = System.nanoTime();
        final FutureTask<MetadataInfo> task;

        Lookup(
                MetadataService service,
                String application,
                String revision,
                ManagedMetadataStore report,
                int timeoutMillis,
                AtomicLong centerReads,
                AtomicLong directReads) {
            this.application = application;
            this.revision = revision;
            task = new FutureTask<>(() -> {
                MetadataInfo info = report == null ? null : report.read(application, revision, timeoutMillis);
                boolean fromCenter = info != null;
                if (!fromCenter) info = service.getMetadataInfo(revision);
                if (info == null
                        || !application.equals(info.getApp())
                        || !revision.equals(info.getRevision())
                        || !revision.equals(info.calRevision())) {
                    throw new InvalidMetadata();
                }
                (fromCenter ? centerReads : directReads).incrementAndGet();
                verified = true;
                return info;
            });
        }
    }
}

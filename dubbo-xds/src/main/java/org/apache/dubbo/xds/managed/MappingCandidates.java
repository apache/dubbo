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
package org.apache.dubbo.xds.managed;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.metadata.MappingChangedEvent;
import org.apache.dubbo.metadata.MappingListener;
import org.apache.dubbo.metadata.report.MetadataReport;
import org.apache.dubbo.xds.workload.v2.ApplicationNames;
import org.apache.dubbo.xds.workload.v2.Binding;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Optional interface-to-application hints. Remote IO never blocks a workload heartbeat. */
final class MappingCandidates implements AutoCloseable {
    private static final Pattern APPLICATION =
            Pattern.compile("[a-z0-9](?:[-a-z0-9]*[a-z0-9])?(?:[.][a-z0-9](?:[-a-z0-9]*[a-z0-9])?)*");
    private final MetadataReport report;
    private final Runnable changed;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "dubbo-xds-mapping");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<Consumer<Binding>, String> owners = new IdentityHashMap<>();
    private final Map<String, Entry> entries = new HashMap<>();

    MappingCandidates(MetadataReport report, Runnable changed) {
        this.report = report;
        this.changed = changed;
    }

    synchronized void watch(Consumer<Binding> owner, URL reference) {
        String name = reference.getServiceInterface();
        if (name.equals(owners.get(owner))) return;
        unwatch(owner);
        owners.put(owner, name);
        if (entries.containsKey(name)) return;
        Entry entry = new Entry(name);
        entries.put(name, entry);
        // Serialize subscribe, periodic repair and unsubscribe; callbacks never wait on remote IO.
        entry.task = worker.scheduleWithFixedDelay(() -> refresh(name, reference, entry), 0, 15, TimeUnit.SECONDS);
    }

    synchronized void unwatch(Consumer<Binding> owner) {
        String name = owners.remove(owner);
        if (name == null || owners.values().stream().anyMatch(name::equals)) return;
        detach(entries.remove(name));
    }

    private void detach(Entry entry) {
        entry.task.cancel(false);
        worker.execute(() -> {
            try {
                report.removeServiceAppMappingListener(entry.name, entry);
            } catch (RuntimeException unavailable) {
                // The entry has already been fenced off locally.
            }
        });
    }

    private void refresh(String name, URL reference, Entry entry) {
        long version;
        synchronized (this) {
            if (entries.get(name) != entry) return;
            version = entry.version;
        }
        Set<String> names = null;
        try {
            names = entry.subscribed
                    ? report.getServiceAppMapping(name, reference)
                    : report.getServiceAppMapping(name, entry, reference);
            entry.subscribed = true;
        } catch (RuntimeException unavailable) {
            // A failed read cannot authorize a stale preference.
        }
        publish(entry, names, version);
    }

    private void publish(Entry entry, Set<String> names, long expected) {
        ApplicationNames next = null;
        try {
            if (names != null && !names.isEmpty() && names.size() <= 64) {
                ApplicationNames.Builder apps = ApplicationNames.newBuilder();
                for (String app : new TreeSet<>(names)) {
                    if (app.length() <= 253 && APPLICATION.matcher(app).matches()) {
                        apps.addNames(app);
                    }
                }
                if (apps.getNamesCount() == names.size()) {
                    next = apps.build();
                }
            }
        } catch (RuntimeException unavailable) {
            // A failed read must not preserve a stale preference for one of several targets.
        }
        boolean notify;
        synchronized (this) {
            if (entries.get(entry.name) != entry || (expected >= 0 && entry.version != expected)) return;
            entry.version++;
            notify = !Objects.equals(entry.value, next);
            entry.value = next;
            entry.expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        }
        if (notify) changed.run();
    }

    synchronized Map<String, ApplicationNames> snapshot() {
        Map<String, ApplicationNames> result = new HashMap<>();
        long now = System.nanoTime();
        entries.forEach((name, entry) -> {
            if (entry.value != null && entry.expires - now > 0) result.put(name, entry.value);
        });
        return result;
    }

    @Override
    public synchronized void close() {
        entries.values().forEach(this::detach);
        entries.clear();
        owners.clear();
        worker.shutdown();
    }

    private final class Entry implements MappingListener {
        final String name;
        long version;
        boolean subscribed;

        Entry(String name) {
            this.name = name;
        }

        @Override
        public void onEvent(MappingChangedEvent event) {
            if (name.equals(event.getServiceKey())) publish(this, event.getApps(), -1);
        }

        @Override
        public void onMappingDeleted(String serviceKey) {
            if (name.equals(serviceKey)) publish(this, null, -1);
        }

        @Override
        public void stop() {
            publish(this, null, -1);
        }

        ScheduledFuture<?> task;
        ApplicationNames value;
        long expires;
    }
}

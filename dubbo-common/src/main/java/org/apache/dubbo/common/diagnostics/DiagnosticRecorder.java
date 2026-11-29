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

import org.apache.dubbo.common.config.Configuration;
import org.apache.dubbo.common.resource.Disposable;
import org.apache.dubbo.rpc.model.ApplicationModel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/** Application-scoped evidence store. Recording is independent of logging levels and tracing sampling. */
public final class DiagnosticRecorder implements Disposable {
    private static final AtomicLong IDS = new AtomicLong();
    private static final String ID_NAMESPACE = DiagnosticPaths.processId().substring("process-".length());
    private static final int MAX_FIELDS = 32;
    private static final int MAX_VALUE_LENGTH = 1024;
    private final Deque<DiagnosticRecord> events = new ArrayDeque<>();
    private final LinkedHashMap<String, DiagnosticRecord> states = new LinkedHashMap<>();
    private final Map<String, Long> detailedServices = new LinkedHashMap<>();
    private final LongSupplier nanoClock;
    private volatile boolean enabled = true;
    private volatile boolean destroyed;
    private volatile boolean detailedConfigured;
    private volatile DiagnosticTimeoutArchive timeoutArchive;
    private volatile String archiveService;
    private int eventCapacity = 1024;
    private int stateCapacity = 256;
    private long byteCapacity = 4 * 1024 * 1024;
    private long retentionNanos = TimeUnit.MINUTES.toNanos(10);
    private long sequence;
    private long retainedBytes;
    private long evicted;
    private long expired;
    private long truncated;
    private final Map<DiagnosticMetric, LongAdder> counters = new EnumMap<>(DiagnosticMetric.class);

    public DiagnosticRecorder() {
        this(System::nanoTime);
    }

    DiagnosticRecorder(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
        for (DiagnosticMetric metric : DiagnosticMetric.values()) {
            counters.put(metric, new LongAdder());
        }
    }

    public void count(DiagnosticMetric metric) {
        if (isEnabled()) {
            counters.get(metric).increment();
        }
    }

    public Number counter(DiagnosticMetric metric) {
        return counters.get(metric);
    }

    public static DiagnosticRecorder get(ApplicationModel application) {
        return application.getBeanFactory().getBean(DiagnosticRecorder.class);
    }

    public static String newId(String kind) {
        return kind + "-" + ID_NAMESPACE + "-" + Long.toUnsignedString(IDS.incrementAndGet(), 36);
    }

    public synchronized void configure(Configuration configuration) {
        if (destroyed) {
            return;
        }
        enabled = configuration.getBoolean("dubbo.diagnostics.enabled", true);
        eventCapacity = Math.max(1, Math.min(65536, number(configuration, "dubbo.diagnostics.events.capacity", 1024)));
        stateCapacity = Math.max(1, Math.min(65536, number(configuration, "dubbo.diagnostics.states.capacity", 256)));
        byteCapacity = Math.max(
                1024,
                Math.min(64 * 1024 * 1024, number(configuration, "dubbo.diagnostics.max-bytes", 4 * 1024 * 1024)));
        retentionNanos = TimeUnit.SECONDS.toNanos(
                Math.max(1, Math.min(86400, number(configuration, "dubbo.diagnostics.retention-seconds", 600))));
        archiveService = configuration.getString("dubbo.diagnostics.archive.service", "");
        timeoutArchive = enabled && configuration.getBoolean("dubbo.diagnostics.archive.timeouts", false)
                ? new DiagnosticTimeoutArchive(DiagnosticPaths.resolve(configuration.getString(
                        "dubbo.diagnostics.archive.directory",
                        DiagnosticPaths.defaultRoot()
                                .resolve("diagnostics/timeouts")
                                .toString())))
                : null;
        if (!enabled) {
            clear();
        } else {
            trim();
        }
    }

    public boolean isEnabled() {
        return enabled && !destroyed;
    }

    public synchronized void record(
            String objectId, String category, String stage, String outcome, String reason, Map<String, ?> details) {
        if (!isEnabled()) {
            return;
        }
        expireEvents();
        DiagnosticRecord record = create(objectId, category, stage, outcome, reason, details);
        countStage(stage, outcome, reason);
        events.addLast(record);
        retainedBytes += record.getEstimatedBytes();
        trim();
    }

    public synchronized void updateState(
            String objectId, String category, String stage, String outcome, String reason, Map<String, ?> details) {
        if (!isEnabled()) {
            return;
        }
        expireEvents();
        DiagnosticRecord record = create(objectId, category, stage, outcome, reason, details);
        DiagnosticRecord old = states.remove(record.getObjectId());
        if (old != null) {
            retainedBytes -= old.getEstimatedBytes();
        }
        states.put(record.getObjectId(), record);
        retainedBytes += record.getEstimatedBytes();
        trim();
    }

    public synchronized void removeState(String objectId) {
        DiagnosticRecord removed = states.remove(objectId);
        if (removed != null) {
            retainedBytes -= removed.getEstimatedBytes();
        }
    }

    /** Enables detailed capture for an exact service key, optionally restricted to an exact method. */
    public synchronized void enableDetailed(String service, String method, int seconds) {
        if (!isEnabled()) {
            return;
        }
        if (service == null
                || service.isEmpty()
                || service.length() > MAX_VALUE_LENGTH
                || method != null && method.length() > MAX_VALUE_LENGTH
                || seconds < 1
                || seconds > 3600) {
            throw new IllegalArgumentException("Specify a service and a duration from 1 to 3600 seconds");
        }
        removeExpiredDetailed();
        if (detailedServices.size() >= 64 && !detailedServices.containsKey(detailKey(service, method))) {
            throw new IllegalStateException("At most 64 detailed capture targets are supported");
        }
        detailedServices.put(detailKey(service, method), nanoClock.getAsLong() + TimeUnit.SECONDS.toNanos(seconds));
        detailedConfigured = true;
    }

    public boolean isDetailed(String service, String method) {
        if (!isEnabled()) {
            return false;
        }
        if (archives(service)) {
            return true;
        }
        if (!detailedConfigured) {
            return false;
        }
        synchronized (this) {
            removeExpiredDetailed();
            return detailedServices.containsKey(detailKey(service, method))
                    || detailedServices.containsKey(detailKey(service, null));
        }
    }

    private boolean archives(String service) {
        String target = archiveService;
        return timeoutArchive != null && (target == null || target.isEmpty() || target.equals(service));
    }

    public synchronized void archiveTimeout(String callId, String service) {
        DiagnosticTimeoutArchive archive = timeoutArchive;
        if (isEnabled() && archive != null && archives(service) && callId.matches("call-[a-zA-Z0-9_-]+")) {
            archive.enqueue(callId, snapshot(null, callId, 0, 64));
        }
    }

    /** A detached, paginated snapshot. Current states do not expire just because addresses did not change. */
    public synchronized Map<String, Object> snapshot(String service, String objectId, long afterSequence, int limit) {
        return snapshot(service, objectId, afterSequence, 0, limit);
    }

    public synchronized Map<String, Object> snapshot(
            String service, String objectId, long afterSequence, long afterStateSequence, int limit) {
        expireEvents();
        removeExpiredDetailed();
        limit = Math.max(1, Math.min(256, limit));
        List<Map<String, Object>> selectedEvents = new ArrayList<>();
        List<Map<String, Object>> selectedStates = new ArrayList<>();
        long nextSequence = afterSequence;
        boolean hasMore = false;
        boolean hasMoreStates = false;
        long nextStateSequence = afterStateSequence;
        for (DiagnosticRecord event : events) {
            if (event.getSequence() <= afterSequence || !matches(event, service, objectId)) {
                continue;
            }
            if (selectedEvents.size() == limit) {
                hasMore = true;
                break;
            }
            selectedEvents.add(event.asMap());
            nextSequence = event.getSequence();
        }
        for (DiagnosticRecord state : states.values()) {
            if (state.getSequence() > afterStateSequence && matches(state, service, objectId)) {
                if (selectedStates.size() == limit) {
                    hasMoreStates = true;
                    break;
                }
                selectedStates.add(state.asMap());
                nextStateSequence = state.getSequence();
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schemaVersion", 1);
        result.put("processId", DiagnosticPaths.processId());
        result.put("snapshotTime", System.currentTimeMillis());
        result.put("enabled", isEnabled());
        DiagnosticTimeoutArchive archive = timeoutArchive;
        if (archive != null) {
            result.put("timeoutArchivesCompleted", archive.completed());
            result.put("timeoutArchivesDropped", archive.dropped());
            result.put("timeoutArchivesFailed", archive.failed());
        }
        result.put("states", selectedStates);
        result.put("events", selectedEvents);
        result.put("nextSequence", nextSequence);
        result.put("hasMoreEvents", hasMore);
        result.put("nextStateSequence", nextStateSequence);
        result.put("hasMoreStates", hasMoreStates);
        result.put("retainedBytes", retainedBytes);
        result.put("byteCapacity", byteCapacity);
        result.put("eventCapacity", eventCapacity);
        result.put("stateCapacity", stateCapacity);
        result.put("evicted", evicted);
        result.put("expired", expired);
        result.put("truncated", truncated);
        result.put("detailedCaptureTargets", detailedServices.size());
        Map<String, Long> metrics = new LinkedHashMap<>();
        counters.forEach((metric, count) -> metrics.put(metric.name(), count.sum()));
        result.put("counters", metrics);
        return result;
    }

    private void countStage(String stage, String outcome, String reason) {
        if (!outcome.equals("failure") && !outcome.equals("rejected")) {
            return;
        }
        switch (stage) {
            case "codec.client.encode":
                count(DiagnosticMetric.CLIENT_ENCODE_FAILURE);
                break;
            case "codec.provider.decode":
                count(DiagnosticMetric.PROVIDER_DECODE_FAILURE);
                break;
            case "codec.provider.encode":
                count(DiagnosticMetric.PROVIDER_ENCODE_FAILURE);
                break;
            case "codec.client.decode":
                if (!reason.equals("LATE_RESPONSE")) {
                    count(DiagnosticMetric.CLIENT_DECODE_FAILURE);
                }
                break;
            case "route":
                count(DiagnosticMetric.ROUTED_TO_ZERO);
                break;
            case "transport.lateResponse":
                count(DiagnosticMetric.LATE_RESPONSE);
                break;
            case "metadata.rejected":
                count(DiagnosticMetric.DISCOVERY_REJECTED);
                break;
            default:
                break;
        }
    }

    private DiagnosticRecord create(
            String objectId, String category, String stage, String outcome, String reason, Map<String, ?> details) {
        Map<String, String> copy = new LinkedHashMap<>();
        if (details != null) {
            for (Map.Entry<String, ?> field : details.entrySet()) {
                if (copy.size() == MAX_FIELDS) {
                    truncated++;
                    break;
                }
                String key = bounded(field.getKey());
                String lower = key.toLowerCase(Locale.ROOT);
                Object value = field.getValue();
                if (lower.contains("password")
                        || lower.contains("secret")
                        || lower.contains("token")
                        || lower.contains("authorization")
                        || lower.contains("credential")) {
                    copy.put(key, "[redacted]");
                } else if (value instanceof Enum) {
                    copy.put(key, bounded(((Enum<?>) value).name()));
                } else if (value instanceof String
                        || value instanceof Integer
                        || value instanceof Long
                        || value instanceof Double
                        || value instanceof Float
                        || value instanceof Short
                        || value instanceof Byte
                        || value instanceof Boolean) {
                    copy.put(key, bounded(String.valueOf(value)));
                } else if (value != null) {
                    // Do not call user-defined toString() or retain payloads, invokers, exceptions, or class loaders.
                    copy.put(key, "[" + bounded(value.getClass().getName()) + "]");
                }
            }
        }
        return new DiagnosticRecord(
                ++sequence,
                System.currentTimeMillis(),
                nanoClock.getAsLong(),
                bounded(objectId),
                bounded(category),
                bounded(stage),
                bounded(outcome),
                bounded(reason),
                copy);
    }

    private String bounded(String value) {
        if (value == null) {
            return "";
        }
        if (value.length() <= MAX_VALUE_LENGTH) {
            return value;
        }
        truncated++;
        return value.substring(0, MAX_VALUE_LENGTH);
    }

    private void expireEvents() {
        long now = nanoClock.getAsLong();
        while (!events.isEmpty() && now - events.peekFirst().getMonotonicTime() >= retentionNanos) {
            retainedBytes -= events.removeFirst().getEstimatedBytes();
            expired++;
        }
    }

    private void trim() {
        while (events.size() > eventCapacity) {
            evictEvent();
        }
        while (states.size() > stateCapacity) {
            evictState();
        }
        while (retainedBytes > byteCapacity && (!events.isEmpty() || !states.isEmpty())) {
            if (states.isEmpty()
                    || !events.isEmpty()
                            && events.peekFirst().getSequence()
                                    < states.values().iterator().next().getSequence()) {
                evictEvent();
            } else {
                evictState();
            }
        }
    }

    private void evictEvent() {
        retainedBytes -= events.removeFirst().getEstimatedBytes();
        evicted++;
    }

    private void evictState() {
        Iterator<DiagnosticRecord> iterator = states.values().iterator();
        retainedBytes -= iterator.next().getEstimatedBytes();
        iterator.remove();
        evicted++;
    }

    private boolean matches(DiagnosticRecord record, String service, String objectId) {
        return (service == null
                        || service.isEmpty()
                        || service.equals(record.getDetails().get("service")))
                && (objectId == null
                        || objectId.isEmpty()
                        || objectId.equals(record.getObjectId())
                        || objectId.equals(record.getDetails().get("diagnosticId"))
                        || objectId.equals(record.getDetails().get("pushId"))
                        || objectId.equals(record.getDetails().get("callId"))
                        || objectId.equals(record.getDetails().get("parentCallId"))
                        || objectId.equals(record.getDetails().get("parentAttemptId")));
    }

    private String detailKey(String service, String method) {
        return service + "\n" + (method == null ? "" : method);
    }

    private int number(Configuration configuration, String key, int fallback) {
        try {
            return Integer.parseInt(configuration.getString(key, String.valueOf(fallback)));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private void removeExpiredDetailed() {
        long now = nanoClock.getAsLong();
        detailedServices.values().removeIf(deadline -> now - deadline >= 0);
        detailedConfigured = !detailedServices.isEmpty();
    }

    private void clear() {
        events.clear();
        states.clear();
        detailedServices.clear();
        detailedConfigured = false;
        retainedBytes = 0;
    }

    @Override
    public synchronized void destroy() {
        destroyed = true;
        timeoutArchive = null;
        clear();
    }
}

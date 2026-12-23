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

import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiagnosticRecorderTest {
    @Test
    void automaticallyArchivesATimeoutForTheConfiguredService(@TempDir Path directory) throws Exception {
        DiagnosticRecorder recorder = new DiagnosticRecorder();
        Map<String, String> config = new HashMap<>();
        config.put("dubbo.diagnostics.archive.timeouts", "true");
        config.put("dubbo.diagnostics.archive.service", "OrderService");
        config.put("dubbo.diagnostics.archive.directory", directory.toString());
        recorder.configure(config::get);
        assertTrue(recorder.isDetailed("OrderService", "call"));
        assertFalse(recorder.isDetailed("AnotherService", "call"));

        String id = DiagnosticRecorder.newId("call");
        recorder.record(
                id, "rpc", "call.complete", "failure", "TIMEOUT", Collections.singletonMap("service", "OrderService"));
        recorder.archiveTimeout(id, "OrderService");

        Path file = directory.resolve(DiagnosticPaths.processId()).resolve("timeout-" + id + ".json");
        await().atMost(5, TimeUnit.SECONDS).until(() -> Files.isRegularFile(file));
        String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        assertTrue(json.contains("TIMEOUT"));
        assertTrue(json.contains(id));
        assertFalse(Files.exists(file.resolveSibling(file.getFileName() + ".part")));
    }

    @Test
    void boundsEventsStatesAndBytesIndependently() {
        DiagnosticRecorder recorder = new DiagnosticRecorder();
        Map<String, String> configuration = new HashMap<>();
        configuration.put("dubbo.diagnostics.events.capacity", "2");
        configuration.put("dubbo.diagnostics.states.capacity", "2");
        configuration.put("dubbo.diagnostics.max-bytes", "2048");
        recorder.configure(configuration::get);
        for (int index = 0; index < 10; index++) {
            recorder.record("event-" + index, "registry", "notify", "success", "", Collections.emptyMap());
            recorder.updateState("directory-" + index, "registry", "applied", "success", "", Collections.emptyMap());
        }
        Map<String, Object> snapshot = recorder.snapshot(null, null, 0, 100);
        assertTrue(records(snapshot, "events").size() <= 2);
        assertTrue(records(snapshot, "states").size() <= 2);
        assertTrue((long) snapshot.get("retainedBytes") <= 2048);
        assertTrue((long) snapshot.get("evicted") > 0);
    }

    @Test
    void expiresHistoryWithoutExpiringUnchangedCurrentState() {
        AtomicLong clock = new AtomicLong();
        DiagnosticRecorder recorder = new DiagnosticRecorder(clock::get);
        recorder.configure(key -> key.equals("dubbo.diagnostics.retention-seconds") ? "1" : null);
        recorder.record("subscription", "registry", "notify", "success", "", Collections.emptyMap());
        recorder.updateState("directory", "registry", "applied", "success", "", Collections.emptyMap());
        clock.set(TimeUnit.SECONDS.toNanos(2));
        Map<String, Object> snapshot = recorder.snapshot(null, null, 0, 100);
        assertTrue(records(snapshot, "events").isEmpty());
        assertEquals(1, records(snapshot, "states").size());
        assertEquals(1L, snapshot.get("expired"));
    }

    @Test
    void copiesAndRedactsDetailsWithoutInvokingUserCode() {
        DiagnosticRecorder recorder = new DiagnosticRecorder();
        Map<String, Object> details = new HashMap<>();
        details.put("service", "OrderService");
        details.put("authorization", "Bearer private");
        details.put("payload", new Object() {
            @Override
            public String toString() {
                throw new AssertionError("User code must not be invoked");
            }
        });
        recorder.record("call", "rpc", "decode", "failure", "CLASS_NOT_FOUND", details);
        details.put("service", "ChangedService");
        Map<String, Object> event = records(recorder.snapshot("OrderService", null, 0, 10), "events")
                .get(0);
        Map<?, ?> copied = (Map<?, ?>) event.get("details");
        assertEquals("OrderService", copied.get("service"));
        assertEquals("[redacted]", copied.get("authorization"));
        assertThrows(UnsupportedOperationException.class, () -> event.put("reason", "changed"));
    }

    @Test
    void paginatesEventsAndStatesWithSeparateCursors() {
        DiagnosticRecorder recorder = new DiagnosticRecorder();
        for (int index = 0; index < 5; index++) {
            recorder.record("call-" + index, "rpc", "complete", "failure", "TIMEOUT", Collections.emptyMap());
            recorder.updateState("directory-" + index, "registry", "applied", "success", "", Collections.emptyMap());
        }
        Map<String, Object> first = recorder.snapshot(null, null, 0, 0, 2);
        assertEquals(2, records(first, "events").size());
        assertEquals(2, records(first, "states").size());
        assertEquals(true, first.get("hasMoreEvents"));
        assertEquals(true, first.get("hasMoreStates"));
        Map<String, Object> second = recorder.snapshot(
                null, null, (long) first.get("nextSequence"), (long) first.get("nextStateSequence"), 2);
        assertTrue((long) records(second, "events").get(0).get("sequence") > (long) first.get("nextSequence"));
        assertTrue((long) records(second, "states").get(0).get("sequence") > (long) first.get("nextStateSequence"));
    }

    @Test
    void detailedCaptureExpiresAndRestrictsMethods() {
        AtomicLong clock = new AtomicLong();
        DiagnosticRecorder recorder = new DiagnosticRecorder(clock::get);
        recorder.enableDetailed("OrderService", "create", 1);
        assertTrue(recorder.isDetailed("OrderService", "create"));
        assertFalse(recorder.isDetailed("OrderService", "cancel"));
        clock.set(TimeUnit.SECONDS.toNanos(2));
        assertFalse(recorder.isDetailed("OrderService", "create"));
        recorder.enableDetailed("OrderService", null, 10);
        assertTrue(recorder.isDetailed("OrderService", "cancel"));
        assertThrows(IllegalArgumentException.class, () -> recorder.enableDetailed("OrderService", null, 3601));
    }

    @Test
    void concurrentWritersKeepOrderedBoundedSnapshots() {
        DiagnosticRecorder recorder = new DiagnosticRecorder();
        List<CompletableFuture<Void>> writers = new ArrayList<>();
        for (int thread = 0; thread < 8; thread++) {
            writers.add(CompletableFuture.runAsync(() -> {
                for (int index = 0; index < 1000; index++) {
                    recorder.record("call", "rpc", "complete", "failure", "TIMEOUT", Collections.emptyMap());
                }
            }));
        }
        CompletableFuture.allOf(writers.toArray(new CompletableFuture[0])).join();
        List<Map<String, Object>> events = records(recorder.snapshot(null, null, 0, 256), "events");
        long previous = 0;
        for (Map<String, Object> event : events) {
            assertTrue((long) event.get("sequence") > previous);
            previous = (long) event.get("sequence");
        }
        assertTrue(events.size() <= 256);
    }

    @Test
    void applicationStoresAreIsolatedAndDestroyedWithTheirOwner() {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel first = framework.newApplication();
        ApplicationModel second = framework.newApplication();
        try {
            DiagnosticRecorder firstRecorder = DiagnosticRecorder.get(first);
            DiagnosticRecorder secondRecorder = DiagnosticRecorder.get(second);
            firstRecorder.record("call", "rpc", "complete", "failure", "TIMEOUT", Collections.emptyMap());
            assertTrue(records(secondRecorder.snapshot(null, null, 0, 10), "events")
                    .isEmpty());
            first.destroy();
            assertFalse(firstRecorder.isEnabled());
            assertTrue(
                    records(firstRecorder.snapshot(null, null, 0, 10), "events").isEmpty());
            assertTrue(secondRecorder.isEnabled());
        } finally {
            framework.destroy();
        }
    }

    @Test
    void disablingClearsEvidenceAndInvalidLimitsUseDefaults() {
        DiagnosticRecorder recorder = new DiagnosticRecorder();
        recorder.configure(key -> key.endsWith("capacity") ? "invalid" : null);
        recorder.record("call", "rpc", "complete", "failure", "TIMEOUT", Collections.emptyMap());
        recorder.configure(key -> key.equals("dubbo.diagnostics.enabled") ? "false" : null);
        recorder.record("call", "rpc", "complete", "failure", "TIMEOUT", Collections.emptyMap());
        assertTrue(records(recorder.snapshot(null, null, 0, 10), "events").isEmpty());
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> records(Map<String, Object> snapshot, String key) {
        return (List<Map<String, Object>>) snapshot.get(key);
    }
}

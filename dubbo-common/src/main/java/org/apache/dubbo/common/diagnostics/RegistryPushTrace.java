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

import org.apache.dubbo.common.URL;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Correlates the stages of one registry callback across its asynchronous dispatch boundaries. */
public final class RegistryPushTrace {
    private static final ThreadLocal<RegistryPushTrace> CURRENT = new ThreadLocal<>();

    private final DiagnosticRecorder recorder;
    private final String id = DiagnosticRecorder.newId("push");
    private final String source;
    private final long started = System.nanoTime();

    private RegistryPushTrace(DiagnosticRecorder recorder, String source) {
        this.recorder = recorder;
        this.source = source;
    }

    public static RegistryPushTrace start(URL consumer, String source, int count) {
        DiagnosticRecorder recorder = DiagnosticRecorder.get(consumer.getOrDefaultApplicationModel());
        if (!recorder.isEnabled()) {
            return null;
        }
        RegistryPushTrace trace = new RegistryPushTrace(recorder, source);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("source", source);
        details.put("addressCount", count);
        trace.record("nacos.received", "pending", "", details);
        return trace;
    }

    public static RegistryPushTrace current() {
        return CURRENT.get();
    }

    public static void run(RegistryPushTrace trace, Runnable operation) {
        RegistryPushTrace previous = CURRENT.get();
        if (trace == previous) {
            operation.run();
            return;
        }
        if (trace == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(trace);
        }
        try {
            operation.run();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    public static void attach(Map<String, Object> details) {
        RegistryPushTrace trace = current();
        if (trace != null) {
            trace.addFields(details);
        }
    }

    public void record(String stage, String outcome, String reason, Map<String, ?> fields) {
        Map<String, Object> details = new LinkedHashMap<>(fields);
        addFields(details);
        recorder.record(id, "discovery", stage, outcome, reason, details);
    }

    private void addFields(Map<String, Object> details) {
        details.put("pushId", id);
        details.put("pushSource", source);
        details.put("pushElapsedMicros", TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - started));
    }
}

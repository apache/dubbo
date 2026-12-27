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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** An immutable, bounded description of a runtime state or event. Never retains framework objects. */
public final class DiagnosticRecord {
    private final long sequence;
    private final long timestamp;
    private final long monotonicTime;
    private final String objectId;
    private final String category;
    private final String stage;
    private final String outcome;
    private final String reason;
    private final Map<String, String> details;
    private final int estimatedBytes;

    DiagnosticRecord(
            long sequence,
            long timestamp,
            long monotonicTime,
            String objectId,
            String category,
            String stage,
            String outcome,
            String reason,
            Map<String, String> details) {
        this.sequence = sequence;
        this.timestamp = timestamp;
        this.monotonicTime = monotonicTime;
        this.objectId = objectId;
        this.category = category;
        this.stage = stage;
        this.outcome = outcome;
        this.reason = reason;
        this.details = Collections.unmodifiableMap(new LinkedHashMap<>(details));
        int bytes =
                256 + 2 * (objectId.length() + category.length() + stage.length() + outcome.length() + reason.length());
        for (Map.Entry<String, String> entry : details.entrySet()) {
            bytes += 96 + 2 * (entry.getKey().length() + entry.getValue().length());
        }
        estimatedBytes = bytes;
    }

    public long getSequence() {
        return sequence;
    }

    long getMonotonicTime() {
        return monotonicTime;
    }

    int getEstimatedBytes() {
        return estimatedBytes;
    }

    public String getObjectId() {
        return objectId;
    }

    public Map<String, String> getDetails() {
        return details;
    }

    public Map<String, Object> asMap() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sequence", sequence);
        result.put("timestamp", timestamp);
        result.put("objectId", objectId);
        result.put("category", category);
        result.put("stage", stage);
        result.put("outcome", outcome);
        result.put("reason", reason);
        result.put("details", details);
        return Collections.unmodifiableMap(result);
    }
}

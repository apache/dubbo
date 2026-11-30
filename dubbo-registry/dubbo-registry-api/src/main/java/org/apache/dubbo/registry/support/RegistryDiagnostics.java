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
package org.apache.dubbo.registry.support;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Scalar registry lifecycle evidence. Remote acceptance is asserted only at the remote operation boundary. */
public final class RegistryDiagnostics {
    private RegistryDiagnostics() {}

    public static void record(
            URL registry, URL service, String operation, String outcome, String reason, Map<String, ?> extra) {
        try {
            DiagnosticRecorder recorder = DiagnosticRecorder.get(service.getOrDefaultApplicationModel());
            if (!recorder.isEnabled()) {
                return;
            }
            String key = registry.getProtocol() + "://" + registry.getAddress() + "/" + service.getServiceKey();
            String id = "registry-" + UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)) + "-" + operation;
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("service", service.getServiceKey());
            details.put("registryProtocol", registry.getProtocol());
            details.put("registryAddress", registry.getAddress());
            details.put("serviceProtocol", service.getProtocol());
            details.put("serviceAddress", service.getAddress());
            details.putAll(extra);
            recorder.record(id, "discovery", operation, outcome, reason, details);
            recorder.updateState(id, "discovery", operation, outcome, reason, details);
        } catch (RuntimeException | LinkageError ignored) {
            /* Registry semantics take precedence over evidence. */
        }
    }
}

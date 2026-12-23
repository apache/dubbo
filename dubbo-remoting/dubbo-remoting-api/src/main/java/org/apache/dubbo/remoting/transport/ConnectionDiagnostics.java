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
package org.apache.dubbo.remoting.transport;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class ConnectionDiagnostics {
    private ConnectionDiagnostics() {}

    static void observe(AbstractClient client, String id, String phase, Throwable error, long started) {
        try {
            URL url = client.getUrl();
            if (url == null) {
                return;
            }
            int timeout = client.getConnectTimeout();
            DiagnosticRecorder recorder = DiagnosticRecorder.get(url.getOrDefaultApplicationModel());
            if (!recorder.isEnabled()) {
                return;
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("service", url.getServiceKey());
            details.put("peer", url.getAddress());
            details.put("protocol", url.getProtocol());
            details.put("connectTimeoutMillis", timeout);
            details.put("durationMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            details.put("exceptionType", error == null ? "" : error.getClass().getName());
            recorder.record(
                    id,
                    "connection",
                    phase,
                    error == null ? "success" : "failure",
                    error == null ? "" : "NETWORK",
                    details);
            recorder.updateState(
                    id,
                    "connection",
                    phase,
                    error == null ? "success" : "failure",
                    error == null ? "" : "NETWORK",
                    details);
        } catch (RuntimeException | LinkageError ignored) {
            /* Do not change connection behavior. */
        }
    }
}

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
package org.apache.dubbo.rpc.cluster.diagnostics;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;
import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.diagnostics.DiagnosticInvoker;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Optional repeatable local probe, not a substitute for an end-to-end RPC load test. */
class DiagnosticsPerformanceTest {
    @Test
    @EnabledIfSystemProperty(named = "dubbo.diagnostics.performance", matches = "true")
    void compareDisabledDefaultAndDetailedLocalSuccessPaths() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        try {
            ApplicationModel application = framework.newApplication();
            DiagnosticRecorder recorder = DiagnosticRecorder.get(application);
            URL url = URL.valueOf("dubbo://localhost:20880/Demo").setScopeModel(application.getDefaultModule());
            AppResponse response = new AppResponse("ok");
            Invoker<Object> provider = new Invoker<Object>() {
                @Override
                public Class<Object> getInterface() {
                    return Object.class;
                }

                @Override
                public URL getUrl() {
                    return url;
                }

                @Override
                public boolean isAvailable() {
                    return true;
                }

                @Override
                public void destroy() {}

                @Override
                public Result invoke(Invocation invocation) {
                    return response;
                }
            };
            DiagnosticInvoker<Object> invoker = new DiagnosticInvoker<>(provider, "consumer");
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("javaVersion", System.getProperty("java.version"));
            report.put("scope", "local diagnostic wrapper; excludes network, serialization and routing");
            Object bean = ManagementFactory.getThreadMXBean();
            Class<?> extended = Class.forName("com.sun.management.ThreadMXBean");
            Method allocations = extended.getMethod("getThreadAllocatedBytes", long.class);
            for (String mode : new String[] {"disabled", "default", "detailed"}) {
                recorder.configure(Collections.singletonMap(
                        "dubbo.diagnostics.enabled", String.valueOf(!mode.equals("disabled")))::get);
                if (mode.equals("detailed")) {
                    recorder.enableDetailed("Demo", null, 120);
                }
                run(invoker, 30000);
                long[] nanos = new long[5];
                long[] allocated = new long[5];
                for (int round = 0; round < 5; round++) {
                    long bytes = ((Number) allocations.invoke(
                                    bean, Thread.currentThread().getId()))
                            .longValue();
                    long started = System.nanoTime();
                    run(invoker, 50000);
                    nanos[round] = (System.nanoTime() - started) / 50000;
                    allocated[round] = (((Number) allocations.invoke(
                                                    bean, Thread.currentThread().getId()))
                                            .longValue()
                                    - bytes)
                            / 50000;
                }
                Arrays.sort(nanos);
                Arrays.sort(allocated);
                Map<String, Object> measurements = new LinkedHashMap<>();
                measurements.put("medianNanosPerCall", nanos[2]);
                measurements.put("medianAllocatedBytesPerCall", allocated[2]);
                Map<String, Object> snapshot = recorder.snapshot("", "", 0, 256);
                measurements.put("retainedBytes", snapshot.get("retainedBytes"));
                measurements.put("evicted", snapshot.get("evicted"));
                assertTrue(((Number) snapshot.get("retainedBytes")).longValue()
                        <= ((Number) snapshot.get("byteCapacity")).longValue());
                if (!mode.equals("detailed")) {
                    assertTrue(((List<?>) snapshot.get("events")).isEmpty());
                }
                report.put(mode, measurements);
            }
            Files.createDirectories(Paths.get("target"));
            Files.write(
                    Paths.get("target/diagnostics-performance.json"),
                    JsonUtils.toJson(report).getBytes(StandardCharsets.UTF_8));
            System.out.println("DIAGNOSTICS_PERFORMANCE " + JsonUtils.toJson(report));
        } finally {
            framework.destroy();
        }
    }

    private static void run(Invoker<Object> invoker, int iterations) {
        for (int index = 0; index < iterations; index++) {
            invoker.invoke(new RpcInvocation("hello", "Demo", "Demo", new Class<?>[0], new Object[0]));
        }
    }
}

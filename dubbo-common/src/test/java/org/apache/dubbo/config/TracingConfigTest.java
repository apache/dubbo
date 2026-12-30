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
package org.apache.dubbo.config;

import org.apache.dubbo.rpc.model.ApplicationModel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * @date 2026-12-29
 */
class TracingConfigTest {

    @Test
    void testRefreshAppliesKebabCaseNestedProperties() {
        try {
            System.setProperty(
                    "dubbo.tracing.tracing-exporter.zipkin-config.endpoint", "http://localhost:9411/api/v2/spans");
            System.setProperty("dubbo.tracing.tracing-exporter.otlp-config.endpoint", "http://localhost:4317");
            ApplicationModel.reset();

            TracingConfig tracingConfig = new TracingConfig();
            tracingConfig.refresh();

            assertNotNull(tracingConfig.getTracingExporter().getZipkinConfig());
            assertEquals(
                    "http://localhost:9411/api/v2/spans",
                    tracingConfig.getTracingExporter().getZipkinConfig().getEndpoint());
            assertNotNull(tracingConfig.getTracingExporter().getOtlpConfig());
            assertEquals(
                    "http://localhost:4317",
                    tracingConfig.getTracingExporter().getOtlpConfig().getEndpoint());
        } finally {
            System.clearProperty("dubbo.tracing.tracing-exporter.zipkin-config.endpoint");
            System.clearProperty("dubbo.tracing.tracing-exporter.otlp-config.endpoint");
            ApplicationModel.reset();
        }
    }

    @Test
    void testKebabCaseWinsOverCamelCaseForSameNestedProperty() {
        try {
            System.setProperty(
                    "dubbo.tracing.tracing-exporter.zipkin-config.endpoint", "http://localhost:9411/api/v2/spans");
            System.setProperty("dubbo.tracing.tracingExporter.zipkinConfig.endpoint", "http://localhost:9999/camel");
            ApplicationModel.reset();

            TracingConfig tracingConfig = new TracingConfig();
            tracingConfig.refresh();

            assertNotNull(tracingConfig.getTracingExporter().getZipkinConfig());
            assertEquals(
                    "http://localhost:9411/api/v2/spans",
                    tracingConfig.getTracingExporter().getZipkinConfig().getEndpoint());
        } finally {
            System.clearProperty("dubbo.tracing.tracing-exporter.zipkin-config.endpoint");
            System.clearProperty("dubbo.tracing.tracingExporter.zipkinConfig.endpoint");
            ApplicationModel.reset();
        }
    }
}

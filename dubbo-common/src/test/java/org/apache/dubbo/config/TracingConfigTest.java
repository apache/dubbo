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

import org.apache.dubbo.config.context.ConfigMode;
import org.apache.dubbo.config.nested.ExporterConfig;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for refreshing nested configuration properties in {@link TracingConfig}.
 *
 * @date 2026-12-29
 */
class TracingConfigTest {

    @Test
    void testRefreshAppliesKebabCaseNestedProperties() {
        FrameworkModel frameworkModel = new FrameworkModel();
        try {
            ApplicationModel applicationModel = frameworkModel.newApplication();
            Map<String, String> external = new HashMap<>();
            external.put("dubbo.tracing.enabled", "true");
            external.put("dubbo.tracing.tracing-exporter.", "ignored");
            external.put("dubbo.tracing.tracing-exporter.zipkin-config.endpoint", "http://localhost:9411/api/v2/spans");
            external.put("dubbo.tracing.tracing-exporter.otlp-config.endpoint", "http://localhost:4317");
            external.put("dubbo.tracing.tracing-exporter.otlp-config.compression-method", "gzip");
            external.put("dubbo.tracing.baggage.correlation.enabled", "false");
            applicationModel.modelEnvironment().initialize();
            applicationModel.modelEnvironment().setExternalConfigMap(external);

            TracingConfig tracingConfig = new TracingConfig(applicationModel);
            tracingConfig.refresh();

            assertTrue(tracingConfig.getEnabled());
            assertNotNull(tracingConfig.getTracingExporter().getZipkinConfig());
            assertEquals(
                    "http://localhost:9411/api/v2/spans",
                    tracingConfig.getTracingExporter().getZipkinConfig().getEndpoint());
            assertNotNull(tracingConfig.getTracingExporter().getOtlpConfig());
            assertEquals(
                    "http://localhost:4317",
                    tracingConfig.getTracingExporter().getOtlpConfig().getEndpoint());
            assertEquals(
                    "gzip", tracingConfig.getTracingExporter().getOtlpConfig().getCompressionMethod());
            assertFalse(tracingConfig.getBaggage().getCorrelation().isEnabled());
        } finally {
            frameworkModel.destroy();
        }
    }

    @Test
    void testRefreshAppliesMixedSnakeAndCamelCaseNestedProperties() {
        FrameworkModel frameworkModel = new FrameworkModel();
        try {
            ApplicationModel applicationModel = frameworkModel.newApplication();
            Map<String, String> external = new HashMap<>();
            external.put("dubbo.tracing.tracing_exporter.zipkinConfig.endpoint", "http://localhost:9411/api/v2/spans");
            external.put("dubbo.tracing.tracingExporter.otlp_config.compression_method", "gzip");
            applicationModel.modelEnvironment().initialize();
            applicationModel.modelEnvironment().setExternalConfigMap(external);

            TracingConfig tracingConfig = new TracingConfig(applicationModel);
            tracingConfig.refresh();

            assertNotNull(tracingConfig.getTracingExporter().getZipkinConfig());
            assertEquals(
                    "http://localhost:9411/api/v2/spans",
                    tracingConfig.getTracingExporter().getZipkinConfig().getEndpoint());
            assertNotNull(tracingConfig.getTracingExporter().getOtlpConfig());
            assertEquals(
                    "gzip", tracingConfig.getTracingExporter().getOtlpConfig().getCompressionMethod());
        } finally {
            frameworkModel.destroy();
        }
    }

    @Test
    void testRefreshPreservesSourcePriorityBetweenCamelAndKebabNestedProperties() {
        String sysCamelZipkin = "dubbo.tracing.tracingExporter.zipkinConfig.endpoint";
        String sysKebabOtlp = "dubbo.tracing.tracing-exporter.otlp-config.endpoint";
        FrameworkModel frameworkModel = new FrameworkModel();
        try {
            // Higher-priority system properties use camelCase for zipkin and kebab-case for otlp
            System.setProperty(sysCamelZipkin, "http://high-priority-camel:9411/api/v2/spans");
            System.setProperty(sysKebabOtlp, "http://high-priority-kebab:4317");

            ApplicationModel applicationModel = frameworkModel.newApplication();
            Map<String, String> external = new HashMap<>();
            // Lower-priority external config uses the opposite naming styles
            external.put("dubbo.tracing.tracing-exporter.zipkin-config.endpoint", "http://low-priority-kebab:9411");
            external.put("dubbo.tracing.tracingExporter.otlpConfig.endpoint", "http://low-priority-camel:4317");
            applicationModel.modelEnvironment().initialize();
            applicationModel.modelEnvironment().setExternalConfigMap(external);

            TracingConfig tracingConfig = new TracingConfig(applicationModel);
            tracingConfig.refresh();

            assertEquals(
                    "http://high-priority-camel:9411/api/v2/spans",
                    tracingConfig.getTracingExporter().getZipkinConfig().getEndpoint());
            assertEquals(
                    "http://high-priority-kebab:4317",
                    tracingConfig.getTracingExporter().getOtlpConfig().getEndpoint());
        } finally {
            System.clearProperty(sysCamelZipkin);
            System.clearProperty(sysKebabOtlp);
            frameworkModel.destroy();
        }
    }

    @Test
    void testRefreshKebabCaseNestedPropertiesHonorsOverrideIfAbsent() {
        String propKey = "dubbo.config.mode";
        FrameworkModel frameworkModel = new FrameworkModel();
        try {
            System.setProperty(propKey, ConfigMode.OVERRIDE_IF_ABSENT.name());
            ApplicationModel applicationModel = frameworkModel.newApplication();
            Map<String, String> external = new HashMap<>();
            external.put("dubbo.tracing.tracing-exporter.zipkin-config.endpoint", "http://from-external:9411");
            external.put("dubbo.tracing.tracing-exporter.otlp-config.endpoint", "http://from-external:4317");
            applicationModel.modelEnvironment().initialize();
            applicationModel.modelEnvironment().setExternalConfigMap(external);

            TracingConfig tracingConfig = new TracingConfig(applicationModel);
            ExporterConfig exporterConfig = new ExporterConfig();
            exporterConfig.setZipkinConfig(new ExporterConfig.ZipkinConfig("http://programmatic:9411"));
            tracingConfig.setTracingExporter(exporterConfig);

            tracingConfig.refresh();

            assertEquals(
                    "http://programmatic:9411",
                    tracingConfig.getTracingExporter().getZipkinConfig().getEndpoint());
            assertNotNull(tracingConfig.getTracingExporter().getOtlpConfig());
            assertEquals(
                    "http://from-external:4317",
                    tracingConfig.getTracingExporter().getOtlpConfig().getEndpoint());
        } finally {
            System.clearProperty(propKey);
            frameworkModel.destroy();
        }
    }
}

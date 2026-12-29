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

import org.apache.dubbo.config.context.ConfigManager;
import org.apache.dubbo.config.context.ConfigMode;
import org.apache.dubbo.rpc.model.ApplicationModel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AbstractConfigTest {

    @Test
    void testOverrideWithConfigMergesBooleanIsGetterProperties() {
        ConsumerConfig oldConfig = new ConsumerConfig();
        oldConfig.setCheck(true);
        oldConfig.setTimeout(1000);

        ConsumerConfig newConfig = new ConsumerConfig();
        newConfig.setCheck(false);
        newConfig.setTimeout(5000);

        oldConfig.overrideWithConfig(newConfig, true);

        // 'check' is exposed only through isCheck(), 'timeout' through getTimeout();
        // both must be merged.
        assertFalse(oldConfig.isCheck());
        assertEquals(5000, oldConfig.getTimeout());
    }

    @Test
    void testOverrideWithConfigFillsAbsentBooleanIsGetterProperties() {
        ConsumerConfig oldConfig = new ConsumerConfig();
        ConsumerConfig newConfig = new ConsumerConfig();
        newConfig.setCheck(false);

        oldConfig.overrideWithConfig(newConfig, false);

        assertEquals(Boolean.FALSE, oldConfig.isCheck());
    }

    @Test
    void testRefreshOverrideIfAbsentKeepsProgrammaticBoolean() {
        try {
            System.setProperty(ConfigManager.DUBBO_CONFIG_MODE, ConfigMode.OVERRIDE_IF_ABSENT.name());
            System.setProperty("dubbo.consumer.check", "false");
            ApplicationModel.reset();

            ConsumerConfig consumerConfig = new ConsumerConfig();
            consumerConfig.setCheck(true);
            consumerConfig.refresh();

            assertTrue(consumerConfig.isCheck());
        } finally {
            System.clearProperty(ConfigManager.DUBBO_CONFIG_MODE);
            System.clearProperty("dubbo.consumer.check");
            ApplicationModel.reset();
        }
    }

    @Test
    void testRefreshOverrideIfAbsentAppliesToPrimitiveBooleanIsGetter() {
        try {
            System.setProperty(ConfigManager.DUBBO_CONFIG_MODE, ConfigMode.OVERRIDE_IF_ABSENT.name());
            System.setProperty("dubbo.tracing.baggage.correlation.enabled", "false");
            ApplicationModel.reset();

            TracingConfig tracingConfig = new TracingConfig();
            tracingConfig.refresh();

            // Correlation.enabled is a primitive boolean (default true) exposed only
            // through isEnabled(); it must not be treated as already set, so the
            // configured value still applies under OVERRIDE_IF_ABSENT.
            assertFalse(tracingConfig.getBaggage().getCorrelation().isEnabled());
        } finally {
            System.clearProperty(ConfigManager.DUBBO_CONFIG_MODE);
            System.clearProperty("dubbo.tracing.baggage.correlation.enabled");
            ApplicationModel.reset();
        }
    }
}

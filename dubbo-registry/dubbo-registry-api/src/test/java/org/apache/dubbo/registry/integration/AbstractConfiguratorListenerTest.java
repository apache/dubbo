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
package org.apache.dubbo.registry.integration;

import org.apache.dubbo.common.config.configcenter.ConfigChangeType;
import org.apache.dubbo.common.config.configcenter.ConfigChangedEvent;
import org.apache.dubbo.rpc.model.ApplicationModel;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class AbstractConfiguratorListenerTest {

    private static final String OVERRIDE_RULE =
            "[\"override://0.0.0.0/com.xx.Service?category=configurators&timeout=6666&dynamic=false\"]";

    private static final String EMPTY_RULE =
            "configVersion: v2.7\n" + "scope: service\n" + "key: com.xx.Service\n" + "configs: []\n";

    private static class CountingListener extends AbstractConfiguratorListener {
        private int notifyCount;

        CountingListener() {
            super(ApplicationModel.defaultModel().getDefaultModule());
        }

        @Override
        protected void notifyOverrides() {
            notifyCount++;
        }
    }

    @Test
    void testDeletedBeforeAnyRuleDoesNotThrow() {
        CountingListener listener = new CountingListener();

        Assertions.assertDoesNotThrow(
                () -> listener.process(new ConfigChangedEvent("key", "group", null, ConfigChangeType.DELETED)));

        Assertions.assertTrue(listener.getConfigurators().isEmpty());
        Assertions.assertEquals(1, listener.notifyCount);
    }

    @Test
    void testDeletedClearsAppliedRule() {
        CountingListener listener = new CountingListener();
        listener.process(new ConfigChangedEvent("key", "group", OVERRIDE_RULE, ConfigChangeType.ADDED));
        Assertions.assertEquals(1, listener.getConfigurators().size());

        listener.process(new ConfigChangedEvent("key", "group", null, ConfigChangeType.DELETED));

        Assertions.assertTrue(listener.getConfigurators().isEmpty());
        Assertions.assertEquals(2, listener.notifyCount);
    }

    @Test
    void testRuleEmptiedToNoConfigsClearsOverrides() {
        CountingListener listener = new CountingListener();
        listener.process(new ConfigChangedEvent("key", "group", OVERRIDE_RULE, ConfigChangeType.ADDED));
        Assertions.assertEquals(1, listener.getConfigurators().size());

        // The operator replaces the rule with one that has no configs left:
        // the previous overrides must stop applying, not stay in effect.
        listener.process(new ConfigChangedEvent("key", "group", EMPTY_RULE, ConfigChangeType.MODIFIED));

        Assertions.assertTrue(listener.getConfigurators().isEmpty());
        Assertions.assertEquals(2, listener.notifyCount);
    }
}

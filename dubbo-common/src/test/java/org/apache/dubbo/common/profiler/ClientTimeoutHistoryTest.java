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
package org.apache.dubbo.common.profiler;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests opt-in, capacity and framework isolation for timeout history.
 *
 * @date 2026/11/29
 */
class ClientTimeoutHistoryTest {

    @Test
    void keepsOnlyRecentTimeoutsInTheEnabledFramework() {
        FrameworkModel framework = new FrameworkModel();
        FrameworkModel otherFramework = new FrameworkModel();
        try {
            URL url = URL.valueOf("dubbo://127.0.0.1:20880").setScopeModel(framework);
            URL otherUrl = URL.valueOf("dubbo://127.0.0.1:20880").setScopeModel(otherFramework);
            long now = System.currentTimeMillis();
            ClientTimeoutHistory history = framework.getOrRegisterBean(ClientTimeoutHistory.class);
            ClientTimeoutHistory other = otherFramework.getOrRegisterBean(ClientTimeoutHistory.class);
            ClientTimeoutHistory.record(url, "dubbo", "disabled", url.getAddress(), 10, now);
            assertEquals(0, samples(history).size());

            history.setEnabled(true);
            for (int i = 0; i <= ClientTimeoutHistory.CAPACITY; i++) {
                ClientTimeoutHistory.record(url, "dubbo", String.valueOf(i), url.getAddress(), 10, now);
            }
            ClientTimeoutHistory.record(otherUrl, "dubbo", "other", otherUrl.getAddress(), 10, now);
            List<Map<String, Object>> recent = samples(history);
            assertEquals(ClientTimeoutHistory.CAPACITY, recent.size());
            assertEquals(
                    String.valueOf(ClientTimeoutHistory.CAPACITY), recent.get(0).get("operation"));
            assertEquals("1", recent.get(recent.size() - 1).get("operation"));
            assertEquals(0, samples(other).size());

            history.setEnabled(false);
            ClientTimeoutHistory.record(url, "dubbo", "disabled again", url.getAddress(), 10, now);
            assertEquals(recent, samples(history));
            history.clear();
            assertTrue(samples(history).isEmpty());
        } finally {
            framework.destroy();
            otherFramework.destroy();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> samples(ClientTimeoutHistory history) {
        return (List<Map<String, Object>>) history.snapshot().get("samples");
    }
}

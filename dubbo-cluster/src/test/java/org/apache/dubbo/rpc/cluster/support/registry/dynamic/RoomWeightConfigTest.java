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
package org.apache.dubbo.rpc.cluster.support.registry.dynamic;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RoomWeightConfigTest {

    /**
     * interface-level default: backup=30
     * method-level overrides: findOrder.backup=50, createOrder.backup=0
     */
    private RoomWeightConfig build() {
        Map<String, Integer> interfaceWeights = new HashMap<>();
        interfaceWeights.put("backup", 30);
        Map<String, Map<String, Integer>> methodWeights = new HashMap<>();
        methodWeights.put("findOrder", map("backup", 50));
        methodWeights.put("createOrder", map("backup", 0));
        return new RoomWeightConfig(interfaceWeights, methodWeights);
    }

    private static Map<String, Integer> map(String k, int v) {
        Map<String, Integer> m = new HashMap<>();
        m.put(k, v);
        return m;
    }

    @Test
    void methodLevelOverridesInterfaceLevel() {
        RoomWeightConfig cfg = build();
        assertEquals(50, cfg.resolveWeight("findOrder", "backup"));
        assertEquals(0, cfg.resolveWeight("createOrder", "backup"));
    }

    @Test
    void unlistedMethodFallsBackToInterfaceDefault() {
        RoomWeightConfig cfg = build();
        assertEquals(30, cfg.resolveWeight("someOtherMethod", "backup"));
    }

    @Test
    void unlistedMethodAndUnlistedRegistryIsAbsent() {
        // absent -> DEFAULT_SC (-1), meaning "no weight / never selected"
        RoomWeightConfig cfg = build();
        assertEquals(RoomWeightConfig.DEFAULT_SC, cfg.resolveWeight("findOrder", "unknownRegistry"));
        assertEquals(RoomWeightConfig.DEFAULT_SC, cfg.resolveWeight("someOtherMethod", "unknownRegistry"));
    }

    @Test
    void methodEntryWithoutInterfaceDefaultStillResolves() {
        // findOrder explicitly 50, no interface-level entry for backup
        RoomWeightConfig cfg =
                new RoomWeightConfig(new HashMap<>(), Collections.singletonMap("findOrder", map("backup", 50)));
        assertEquals(50, cfg.resolveWeight("findOrder", "backup"));
        assertEquals(RoomWeightConfig.DEFAULT_SC, cfg.resolveWeight("otherMethod", "backup")); // nothing configured
    }

    @Test
    void emptyConfigResolvesAbsent() {
        assertTrue(RoomWeightConfig.EMPTY.isEmpty());
        assertEquals(RoomWeightConfig.DEFAULT_SC, RoomWeightConfig.EMPTY.resolveWeight("any", "backup"));
    }

    @Test
    void nullRegistryIdResolvesAbsent() {
        RoomWeightConfig cfg = build();
        assertEquals(RoomWeightConfig.DEFAULT_SC, cfg.resolveWeight("findOrder", null));
    }
}

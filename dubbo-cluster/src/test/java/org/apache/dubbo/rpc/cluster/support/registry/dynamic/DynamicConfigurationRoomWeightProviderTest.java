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

import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamicConfigurationRoomWeightProviderTest {

    @Test
    void parseEmpty() {
        assertTrue(DynamicConfigurationRoomWeightProvider.parse(null).isEmpty());
        assertTrue(DynamicConfigurationRoomWeightProvider.parse("").isEmpty());
        assertTrue(DynamicConfigurationRoomWeightProvider.parse("   ").isEmpty());
    }

    @Test
    void parseInterfaceLevelOnly() {
        RoomWeightConfig cfg = DynamicConfigurationRoomWeightProvider.parse("backup:30");
        assertEquals(30, cfg.interfaceWeights().get("backup"));
        assertTrue(cfg.methodWeights().isEmpty());
    }

    @Test
    void parseMultipleInterfaceLevelCommaSeparated() {
        RoomWeightConfig cfg = DynamicConfigurationRoomWeightProvider.parse("backupA:30,backupB:40");
        assertEquals(30, cfg.interfaceWeights().get("backupA"));
        assertEquals(40, cfg.interfaceWeights().get("backupB"));
    }

    @Test
    void parseInterfaceAndMethodLevelNewlineSeparated() {
        RoomWeightConfig cfg =
                DynamicConfigurationRoomWeightProvider.parse("backup:30\nfindOrder.backup:50\ncreateOrder.backup:0");
        assertEquals(30, cfg.interfaceWeights().get("backup"));
        assertEquals(50, cfg.methodWeights().get("findOrder").get("backup"));
        assertEquals(0, cfg.methodWeights().get("createOrder").get("backup"));
    }

    @Test
    void parseInterfaceAndMethodLevelCommaSeparated() {
        RoomWeightConfig cfg =
                DynamicConfigurationRoomWeightProvider.parse("backup:30,findOrder.backup:50,createOrder.backup:0");
        assertEquals(30, cfg.interfaceWeights().get("backup"));
        assertEquals(50, cfg.methodWeights().get("findOrder").get("backup"));
        assertEquals(0, cfg.methodWeights().get("createOrder").get("backup"));
    }

    @Test
    void parseSkipsCommentLines() {
        RoomWeightConfig cfg = DynamicConfigurationRoomWeightProvider.parse(
                "# room weights for BarService\nbackup:30\n# method overrides\nfindOrder.backup:50");
        assertEquals(30, cfg.interfaceWeights().get("backup"));
        assertEquals(50, cfg.methodWeights().get("findOrder").get("backup"));
    }

    @Test
    void parseMethodLevelWithoutInterfaceDefault() {
        RoomWeightConfig cfg = DynamicConfigurationRoomWeightProvider.parse("findOrder.backup:50");
        assertTrue(cfg.interfaceWeights().isEmpty());
        assertEquals(50, cfg.methodWeights().get("findOrder").get("backup"));
    }

    @Test
    void parseMethodWithMultipleRegistries() {
        RoomWeightConfig cfg =
                DynamicConfigurationRoomWeightProvider.parse("findOrder.backupA:50,findOrder.backupB:10");
        Map<String, Integer> m = cfg.methodWeights().get("findOrder");
        assertEquals(50, m.get("backupA"));
        assertEquals(10, m.get("backupB"));
    }

    @Test
    void parseMalformedEntriesAreSkipped() {
        RoomWeightConfig cfg = DynamicConfigurationRoomWeightProvider.parse(
                "backup:30\nbackupNoColon\nbackup:-5\nbackup:abc\nfindOrder.:50");
        // only the valid interface-level entry survives
        assertEquals(1, cfg.interfaceWeights().size());
        assertEquals(30, cfg.interfaceWeights().get("backup"));
        assertTrue(cfg.methodWeights().isEmpty());
    }
}

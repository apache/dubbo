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

import org.apache.dubbo.common.config.Environment;
import org.apache.dubbo.common.config.configcenter.ConfigurationListener;
import org.apache.dubbo.common.config.configcenter.DynamicConfiguration;
import org.apache.dubbo.rpc.model.ScopeModel;

import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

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

    /**
     * If listener registration succeeds, the synchronously-read initial value is published
     * to the cache and later change events overwrite it.
     */
    @Test
    void initCachesInitialWeightsWhenListenerRegistered() {
        DynamicConfiguration dc = mock(DynamicConfiguration.class);
        given(dc.getConfig(
                        "com.foo.BarService::.cluster-traffic",
                        DynamicConfigurationRoomWeightProvider.WEIGHT_CONFIG_GROUP,
                        0L))
                .willReturn("backup:30");
        ScopeModel scopeModel = scopeModel(dc);

        DynamicConfigurationRoomWeightProvider provider = new DynamicConfigurationRoomWeightProvider();
        provider.init("com.foo.BarService::", scopeModel);

        RoomWeightConfig cached = provider.getRoomWeights("com.foo.BarService::");
        assertEquals(30, cached.interfaceWeights().get("backup"));
    }

    /**
     * Regression: if addListener throws AFTER the initial value was cached, the cached
     * weights must be rolled back. Otherwise they would have no subscription (and there is
     * no retry), so later configuration changes for that service would never be applied —
     * silently serving stale, frozen weights. Rolling back falls through to the safe
     * default (100% preferred).
     */
    @Test
    void initRollsBackCacheWhenListenerRegistrationFails() {
        DynamicConfiguration dc = mock(DynamicConfiguration.class);
        given(dc.getConfig(
                        "com.foo.BarService::.cluster-traffic",
                        DynamicConfigurationRoomWeightProvider.WEIGHT_CONFIG_GROUP,
                        0L))
                .willReturn("backup:30");
        doThrow(new RuntimeException("listener registration failed"))
                .when(dc)
                .addListener(
                        eq("com.foo.BarService::.cluster-traffic"),
                        eq(DynamicConfigurationRoomWeightProvider.WEIGHT_CONFIG_GROUP),
                        any(ConfigurationListener.class));
        ScopeModel scopeModel = scopeModel(dc);

        DynamicConfigurationRoomWeightProvider provider = new DynamicConfigurationRoomWeightProvider();
        provider.init("com.foo.BarService::", scopeModel);

        // cache must be empty → 100% preferred, not the stale "backup:30"
        assertTrue(provider.getRoomWeights("com.foo.BarService::").isEmpty());
    }

    private static ScopeModel scopeModel(DynamicConfiguration dc) {
        Environment env = mock(Environment.class);
        given(env.getDynamicConfiguration()).willReturn(Optional.of(dc));
        ScopeModel scopeModel = mock(ScopeModel.class);
        given(scopeModel.modelEnvironment()).willReturn(env);
        return scopeModel;
    }
}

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
import org.apache.dubbo.common.config.configcenter.ConfigChangedEvent;
import org.apache.dubbo.common.config.configcenter.ConfigurationListener;
import org.apache.dubbo.common.config.configcenter.DynamicConfiguration;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.utils.StringUtils;
import org.apache.dubbo.rpc.model.ScopeModel;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.apache.dubbo.common.constants.LoggerCodeConstants.REGISTRY_FAILED_PARSE_DYNAMIC_CONFIG;

/**
 *
 *
 * Backed by dynamic configuration.
 * The key is {@code com.foo.BarService::.cluster-traffic}; in ZK this maps to the node
 * {@code /dubbo/config/dubbo/com.foo.BarService::.cluster-traffic}, whose content is e.g.:
 * backup:30 # traffic limit for the whole room/interface
 * findOrder.backup:50 # method-level traffic limit
 * createOrder.backup:0
 * Note: "backup" here stands for a registry id such as "ak". See {@link PreferredTrafficCluster}
 * for a full example.
 *
 */
public class DynamicConfigurationRoomWeightProvider implements RoomWeightProvider, ConfigurationListener {

    private static final ErrorTypeAwareLogger logger =
            LoggerFactory.getErrorTypeAwareLogger(DynamicConfigurationRoomWeightProvider.class);

    public static final String WEIGHT_CONFIG_GROUP = DynamicConfiguration.DEFAULT_GROUP;

    /**
     * The configuration suffix. Only keys with this suffix are used for room traffic splitting.
     */
    public static final String CLUSTER_TRAFFIC_SUFFIX = ".cluster-traffic";

    // key: xxx.xxIface:: (the service key)
    // value: the room traffic configuration for that key.
    private final Map<String, RoomWeightConfig> cache = new ConcurrentHashMap<>();

    @Override
    public void init(String serviceKey, ScopeModel scopeModel) {
        if (StringUtils.isEmpty(serviceKey) || scopeModel == null) {
            return;
        }
        String configKey = serviceKey + CLUSTER_TRAFFIC_SUFFIX;
        Environment env = scopeModel.modelEnvironment();
        DynamicConfiguration dynamicConfiguration =
                env == null ? null : env.getDynamicConfiguration().orElse(null);
        if (dynamicConfiguration == null) {
            // No config center configured: weights stay empty, 100% preferred.
            logger.warn(
                    REGISTRY_FAILED_PARSE_DYNAMIC_CONFIG,
                    "No config center configured",
                    "",
                    "No config center configured: weights stay empty, 100% preferred for key " + configKey);
            return;
        }
        try {
            // read the initial value synchronously and cache it BEFORE registering the
            // listener: once the listener is registered, any change event overwrites the
            // cache via process(), so populating the cache first avoids a window in which
            // an event arrives before the cache is set.
            String content = dynamicConfiguration.getConfig(configKey, WEIGHT_CONFIG_GROUP, 0L);
            cache.put(serviceKey, parse(content));
            // subscribe to configuration changes.
            dynamicConfiguration.addListener(configKey, WEIGHT_CONFIG_GROUP, this);
        } catch (Exception e) {
            // If addListener failed after the cache was populated, those initial weights
            // have no subscription and would never be refreshed — and there is no retry,
            // so later configuration changes for this service would never be applied.
            // Remove them so the service falls back to the safe default (100% preferred)
            // instead of silently serving stale, frozen weights.
            cache.remove(serviceKey);
            logger.warn(
                    REGISTRY_FAILED_PARSE_DYNAMIC_CONFIG,
                    "Failed to init room weights from dynamic configuration",
                    "",
                    "Failed to init room weights for key " + configKey + " from dynamic configuration: "
                            + e.getMessage()
                            + "; cached initial weights were rolled back (100% preferred until the service is restarted).",
                    e);
        }
    }

    /**
     * Pure cache read, called on every invocation.
     */
    @Override
    public RoomWeightConfig getRoomWeights(String serviceKey) {
        if (StringUtils.isEmpty(serviceKey)) {
            return RoomWeightConfig.EMPTY;
        }
        RoomWeightConfig cached = cache.get(serviceKey);
        return cached == null ? RoomWeightConfig.EMPTY : cached;
    }

    @Override
    public void process(ConfigChangedEvent event) {
        if (event == null || StringUtils.isEmpty(event.getKey())) {
            return;
        }
        RoomWeightConfig parsed = parse(event.getContent());
        int i = event.getKey().indexOf(CLUSTER_TRAFFIC_SUFFIX);
        if (i < 0) {
            return;
        }
        cache.put(event.getKey().substring(0, i), parsed);
        if (logger.isInfoEnabled()) {
            logger.info("Room weights refreshed for " + event.getKey() + ": " + parsed);
        }
    }

    /**
     * Parse the node content into a {@link RoomWeightConfig}.
     *
     * <p>Entries may be separated by commas and/or newlines. Each entry is one of:
     * <ul>
     *   <li>{@code registryId:weight} — interface-level default</li>
     *   <li>{@code methodName.registryId:weight} — method-level override</li>
     * </ul>
     * <p>Examples:
     * <pre>{@code
     *   c3:30
     *   findOrder.c3:50
     *   createOrder.c3:0
     * }</pre>
     * or equivalently on one line: {@code backup:30,findOrder.backup:50,createOrder.backup:0}
     */
    static RoomWeightConfig parse(String content) {
        if (StringUtils.isEmpty(content)) {
            return RoomWeightConfig.EMPTY;
        }
        // entries may be separated by newlines and/or commas.
        String[] entries = content.split("[,\\r\\n]+");
        // interface-level weights
        Map<String, Integer> interfaceWeights = new LinkedHashMap<>();
        // method-level weights
        Map<String, Map<String, Integer>> methodWeights = new LinkedHashMap<>();
        for (String raw : entries) {
            String entry = raw.trim();
            // skip comment lines
            if (entry.isEmpty() || entry.startsWith("#")) {
                continue;
            }
            int colon = entry.lastIndexOf(':');
            if (colon <= 0 || colon == entry.length() - 1) {
                logger.warn(
                        REGISTRY_FAILED_PARSE_DYNAMIC_CONFIG,
                        "Malformed room weight entry",
                        "",
                        "Skip malformed room weight entry: " + raw);
                continue;
            }
            String left = entry.substring(0, colon).trim();
            String weightStr = entry.substring(colon + 1).trim();
            int weight;
            try {
                if (weightStr.contains("#")) {
                    weight = Integer.parseInt(
                            weightStr.substring(0, weightStr.indexOf("#")).trim());
                } else {
                    weight = Integer.parseInt(weightStr);
                }
            } catch (NumberFormatException e) {
                logger.warn(
                        REGISTRY_FAILED_PARSE_DYNAMIC_CONFIG,
                        "Non-numeric room weight",
                        "",
                        "Skip non-numeric room weight for " + left + ": " + weightStr);
                continue;
            }
            if (weight < 0) {
                logger.warn(
                        REGISTRY_FAILED_PARSE_DYNAMIC_CONFIG,
                        "Negative room weight",
                        "",
                        "Skip negative room weight for " + left + ": " + weight);
                continue;
            }
            if (weight > 100) {
                logger.warn(
                        REGISTRY_FAILED_PARSE_DYNAMIC_CONFIG,
                        "Room weight greater than 100",
                        "",
                        "The data center weight is greater than 100, The " + left + " current weight is " + weight
                                + ". it will be set to 100 by default. ");
                weight = 100;
            }

            int dot = left.indexOf('.');
            if (dot > 0) {
                String method = left.substring(0, dot).trim();
                String registryId = left.substring(dot + 1).trim();
                if (method.isEmpty() || registryId.isEmpty()) {
                    logger.warn(
                            REGISTRY_FAILED_PARSE_DYNAMIC_CONFIG,
                            "Malformed room weight entry",
                            "",
                            "Skip malformed room weight entry: " + raw);
                    continue;
                }
                methodWeights
                        .computeIfAbsent(method, k -> new LinkedHashMap<>())
                        .put(registryId, weight);
            } else {
                if (left.isEmpty()) {
                    logger.warn(
                            REGISTRY_FAILED_PARSE_DYNAMIC_CONFIG,
                            "Malformed room weight entry",
                            "",
                            "Skip malformed room weight entry: " + raw);
                    continue;
                }
                interfaceWeights.put(left, weight);
            }
        }
        // freeze as read-only
        Map<String, Map<String, Integer>> frozenMethods = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Integer>> e : methodWeights.entrySet()) {
            frozenMethods.put(e.getKey(), Collections.unmodifiableMap(e.getValue()));
        }
        return new RoomWeightConfig(
                Collections.unmodifiableMap(interfaceWeights), Collections.unmodifiableMap(frozenMethods));
    }
}

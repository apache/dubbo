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
import java.util.Map;

/**
 * Parsed room-traffic weights for one interface, carrying both an interface-level
 * default and per-method overrides.
 *
 * <p>Lookup precedence at call time: a method-level entry for a registry wins over the
 * interface-level entry; a registry absent from both gets weight 0. Weights are
 * <em>nested thresholds</em> for the caller's nearest-threshold selection (see
 * {@link PreferredTrafficClusterInvoker}), not additive portions: with resolved
 * distinct weights {@code w(1) < ... < w(n)}, room {@code i} receives the slice
 * {@code (w(i-1), w(i)]} and the preferred room (never listed here) absorbs
 * {@code 100 - max(resolved weights)} for the invoked method — not
 * {@code 100 - sum(resolved weights)}.
 *
 * @see RoomWeightProvider
 */
public final class RoomWeightConfig {

    public static final RoomWeightConfig EMPTY = new RoomWeightConfig(Collections.emptyMap(), Collections.emptyMap());

    public static final int DEFAULT_SC = 0;

    /**
     * Interface-level weights.
     */
    private final Map<String, Integer> interfaceWeights;

    /**
     * Method-level weights (overrides). A method-level entry takes precedence over the
     * interface-level weight.
     */
    private final Map<String, Map<String, Integer>> methodWeights;

    public RoomWeightConfig(Map<String, Integer> interfaceWeights, Map<String, Map<String, Integer>> methodWeights) {
        this.interfaceWeights = interfaceWeights == null ? Collections.emptyMap() : interfaceWeights;
        this.methodWeights = methodWeights == null ? Collections.emptyMap() : methodWeights;
    }

    public Map<String, Integer> interfaceWeights() {
        return interfaceWeights;
    }

    public Map<String, Map<String, Integer>> methodWeights() {
        return methodWeights;
    }

    /**
     * Returns the weight for the given method and registry. Default is 0, meaning no
     * weight is configured (never selected). Valid weights range from 1 to 100.
     */
    public int resolveWeight(String methodName, String registryClusterId) {
        if (registryClusterId == null) {
            return DEFAULT_SC;
        }
        Map<String, Integer> methodMap = methodWeights.get(methodName);
        if (methodMap != null && methodMap.containsKey(registryClusterId)) {
            return methodMap.get(registryClusterId);
        }
        return interfaceWeights.getOrDefault(registryClusterId, DEFAULT_SC);
    }

    public boolean isEmpty() {
        return interfaceWeights.isEmpty() && methodWeights.isEmpty();
    }
}

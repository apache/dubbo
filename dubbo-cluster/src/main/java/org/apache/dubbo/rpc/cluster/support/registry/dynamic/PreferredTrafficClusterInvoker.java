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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.extension.ExtensionLoader;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.utils.StringUtils;
import org.apache.dubbo.rpc.Constants;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.cluster.ClusterInvoker;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.LoadBalance;
import org.apache.dubbo.rpc.cluster.support.AbstractClusterInvoker;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static org.apache.dubbo.common.constants.CommonConstants.PREFERRED_KEY;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.CLUSTER_FAILED_SITE_SELECTION;
import static org.apache.dubbo.rpc.cluster.support.registry.dynamic.RoomWeightConfig.DEFAULT_SC;

/**
 * Room traffic splitting. Maximum is 100; the primary room defaults to 100. Uses a
 * nearest-threshold selection strategy rather than precise weighted random.
 * Supports both interface and method level; method level takes precedence over interface level.
 * Configuration: the key is {@code com.xiaomi.XX::.cluster-traffic}, and the value only needs to
 * describe the backup rooms, e.g.:
 * <p>
 * backup:30  # traffic percentage handled by the backup room for the whole interface
 * findOrder.backup:50 # method-level (finer-grained) traffic configuration
 * </p>
 *
 * @see DynamicConfigurationRoomWeightProvider
 */
public class PreferredTrafficClusterInvoker<T> extends AbstractClusterInvoker<T> {

    private static final ErrorTypeAwareLogger logger =
            LoggerFactory.getErrorTypeAwareLogger(PreferredTrafficClusterInvoker.class);

    private static final int TOTAL = 100;

    private RoomWeightProvider weightProvider;

    public PreferredTrafficClusterInvoker(Directory<T> directory) {
        super(directory);
        ExtensionLoader<RoomWeightProvider> loader =
                directory.getConsumerUrl().getOrDefaultApplicationModel().getExtensionLoader(RoomWeightProvider.class);
        if (loader.hasExtension("room-weight")) {
            weightProvider = loader.getExtension("room-weight");
            // register the listener + synchronously preload the initial config at construction time;
            // afterwards doInvoke only reads the cache.
            String serviceKey = getUrl().getColonSeparatedKey();
            weightProvider.init(serviceKey, getUrl().getOrDefaultApplicationModel());
        }
    }

    /**
     * Test-friendly constructor: injects a {@link RoomWeightProvider} directly, bypassing
     * SPI resolution and the config center so selection logic can be exercised in isolation.
     */
    PreferredTrafficClusterInvoker(Directory<T> directory, RoomWeightProvider weightProvider) {
        super(directory);
        this.weightProvider = weightProvider;
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public Result doInvoke(Invocation invocation, List<Invoker<T>> invokers, LoadBalance loadbalance)
            throws RpcException {
        if (invokers == null || invokers.isEmpty()) {
            throw new RpcException(
                    "No provider available for interface " + getInterface().getName() + ", invokers is empty.");
        }

        String serviceKey = getUrl().getColonSeparatedKey();
        RoomWeightConfig weights =
                weightProvider == null ? RoomWeightConfig.EMPTY : weightProvider.getRoomWeights(serviceKey);

        // method level takes precedence over interface level: method-level override > interface-level default > 0
        String methodName = invocation.getMethodName();

        // primary room invoker.
        ClusterInvoker<T> preferredInvoker = null;

        // sc ranges over [1, 100]
        int sc = ThreadLocalRandom.current().nextInt(TOTAL) + 1;
        ClusterInvoker<T> chosedInvoker = null;
        int chosedWeight = Integer.MAX_VALUE;
        for (Invoker<T> invoker : invokers) {
            ClusterInvoker<T> clusterInvoker = (ClusterInvoker<T>) invoker;
            URL registryUrl = clusterInvoker.getRegistryUrl();
            // mark preferred as the primary room, used for fallback traffic. The preferred room's weight is 100.
            if (registryUrl.getParameter(PREFERRED_KEY, false)) {
                // remember the preferred room; its weight is resolved after the sum
                if (preferredInvoker != null && logger.isWarnEnabled()) {
                    logger.warn(
                            CLUSTER_FAILED_SITE_SELECTION,
                            "Multiple preferred registries found",
                            "",
                            "Multiple preferred registries found for " + serviceKey + "; the last one wins: "
                                    + registryUrl);
                }
                preferredInvoker = clusterInvoker;
                continue;
            }
            // cluster id, i.e. dubbo.registries.<id>; the id is arbitrary as long as it is unique, e.g. c3 or ak
            String clusterId = registryUrl.getParameter(Constants.ID_KEY);
            // resolve the weight
            int w = StringUtils.isNotEmpty(clusterId) ? weights.resolveWeight(methodName, clusterId) : DEFAULT_SC;
            // Note: the mechanism here is "nearest" — any weight that satisfies sc<=w is enough.
            // e.g. if room A is set to 50 and room B to 30, they do NOT together take 80% of traffic;
            // instead room B's 30 is carved out of room A's 50, so room A only handles 20% (sc in [21, 50]).
            // Note: never assign two rooms the same number, otherwise one of them will never receive traffic.
            if (sc <= w && chosedWeight > w) {
                chosedInvoker = clusterInvoker;
                chosedWeight = w;
            }
        }
        // the primary room must exist.
        if (preferredInvoker == null) {
            throw new RpcException("No preferred registry (preferred=true) configured for service "
                    + serviceKey
                    + "; preferred-traffic cluster requires exactly one preferred room.");
        }

        // pick the nearest invoker
        if (chosedInvoker != null) {
            return chosedInvoker.invoke(invocation);
        }

        // consistent with the legacy RPC architecture: even if instances under a room are unavailable,
        // traffic is still routed there and the business layer receives the error.
        return preferredInvoker.invoke(invocation);
    }

    // precise weighted random is not used here, because it would require a new int[] on every call,
    // which theoretically adds young-GC pressure under high QPS.
    //    @SuppressWarnings("unchecked")
    //    private Invoker<T> weightedRandomPick(List<Invoker<T>> invokers, int[] weights) {
    //        int total = 0;
    //        for (int w : weights) {
    //            if (w > 0) {
    //                total += w;
    //            }
    //        }
    //        if (total <= 0) {
    //            // fallback: if every room's traffic weight is 0, use the primary room
    //            for (int i = 0; i < invokers.size(); i++) {
    //                ClusterInvoker<T> ci = (ClusterInvoker<T>) invokers.get(i);
    //                if (ci.getRegistryUrl().getParameter(PREFERRED_KEY, false)) {
    //                    return (Invoker<T>) ci;
    //                }
    //            }
    //            // if no primary room is specified, default to the first one as primary.
    //            return (Invoker<T>) invokers.get(0);
    //        }
    //        int cursor = ThreadLocalRandom.current().nextInt(total);
    //        int acc = 0;
    //        for (int i = 0; i < invokers.size(); i++) {
    //            if (weights[i] <= 0) {
    //                continue;
    //            }
    //            acc += weights[i];
    //            if (cursor < acc) {
    //                return (Invoker<T>) invokers.get(i);
    //            }
    //        }
    //        return (Invoker<T>) invokers.get(invokers.size() - 1);
    //    }
}

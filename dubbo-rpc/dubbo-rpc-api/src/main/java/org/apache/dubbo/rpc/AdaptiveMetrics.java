
/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.dubbo.rpc;

import org.apache.dubbo.common.utils.ConcurrentHashMapUtils;
import org.apache.dubbo.common.utils.StringUtils;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Stores provider performance information and calculates its load.
 */
public class AdaptiveMetrics {

    private final ConcurrentMap<String, AdaptiveMetrics> metricsStatistics =
            new ConcurrentHashMap<>();

    private long currentProviderTime = 0;
    private double providerCPULoad = 0;
    private long lastLatency = 0;
    private long currentTime = 0;

    // Allows a small difference between provider and consumer clocks.
    private long pickTime = System.currentTimeMillis();

    private double beta = 0.5;

    private final AtomicLong consumerReq = new AtomicLong();
    private final AtomicLong consumerSuccess = new AtomicLong();
    private final AtomicLong errorReq = new AtomicLong();

    private double ewma = 0;

    /*
     * True when new provider metrics have arrived since the last getLoad().
     *
     * volatile makes this update visible between the provider metrics thread
     * and the thread that calculates the load.
     *
     * This is a freshness flag, not a counter.
     */
    private volatile boolean providerUpdated = false;

    public double getLoad(String idKey, int weight, int timeout) {

        AdaptiveMetrics metrics = getStatus(idKey);

        // Give this provider a chance to be selected if it has not been
        // selected for more than twice the timeout.
        if (System.currentTimeMillis() - metrics.pickTime > timeout * 2) {
            return 0;
        }

        if (metrics.currentTime > 0) {

            // Calculate how many timeout periods have passed.
            long multiple =
                    (System.currentTimeMillis() - metrics.currentTime) / timeout + 1;

            if (multiple > 0) {

                if (metrics.providerUpdated) {

                    // New provider metrics are available.
                    // Keep the real latency instead of replacing it with a penalty.
                    metrics.providerUpdated = false;

                } else {

                    // No new provider metrics have arrived.
                    // Gradually reduce the old latency value.
                    //
                    // Keep a minimum value so latency never becomes zero.
                    long floor = Math.max(1L, timeout / 100L);

                    metrics.lastLatency = Math.max(
                            floor,
                            metrics.lastLatency >> multiple
                    );
                }

                // Update the average latency using the latest value.
                metrics.ewma =
                        metrics.beta * metrics.ewma
                        + (1 - metrics.beta) * metrics.lastLatency;

                // Save the current time for the next load calculation.
                metrics.currentTime = System.currentTimeMillis();
            }
        }

        // Calculate requests that are still running.
        long inflight = metrics.consumerReq.get()
                - metrics.consumerSuccess.get()
                - metrics.errorReq.get();

        // Calculate the provider load score.
        return metrics.providerCPULoad
                * (Math.sqrt(metrics.ewma) + 1)
                * (inflight + 1)
                / ((((double) metrics.consumerSuccess.get()
                / (double) (metrics.consumerReq.get() + 1)) * weight) + 1);
    }

    public AdaptiveMetrics getStatus(String idKey) {

        // Return existing metrics or create new metrics for this provider.
        return ConcurrentHashMapUtils.computeIfAbsent(
                metricsStatistics,
                idKey,
                k -> new AdaptiveMetrics()
        );
    }

    public void addConsumerReq(String idKey) {

        AdaptiveMetrics metrics = getStatus(idKey);

        metrics.consumerReq.incrementAndGet();
    }

    public void addConsumerSuccess(String idKey) {

        AdaptiveMetrics metrics = getStatus(idKey);

        metrics.consumerSuccess.incrementAndGet();
    }

    public void addErrorReq(String idKey) {

        AdaptiveMetrics metrics = getStatus(idKey);

        metrics.errorReq.incrementAndGet();
    }

    public void setPickTime(String idKey, long time) {

        AdaptiveMetrics metrics = getStatus(idKey);

        metrics.pickTime = time;
    }

    public void setProviderMetrics(
            String idKey,
            Map<String, String> metricsMap) {

        AdaptiveMetrics metrics = getStatus(idKey);

        // Read the provider's reported timestamp.
        long serviceTime = Long.parseLong(
                Optional.ofNullable(metricsMap.get("curTime"))
                        .filter(v -> StringUtils.isNumeric(v, false))
                        .orElse("0")
        );

        // Ignore metrics that come from an older timestamp.
        if (metrics.currentProviderTime > serviceTime) {
            return;
        }

        // Save the provider's latest timestamp.
        metrics.currentProviderTime = serviceTime;
        metrics.currentTime = serviceTime;

        // Read the provider's CPU load.
        metrics.providerCPULoad = Double.parseDouble(
                Optional.ofNullable(metricsMap.get("load"))
                        .filter(v -> StringUtils.isNumeric(v, true))
                        .orElse("0")
        );

        // Read the provider's actual response time.
        metrics.lastLatency = Long.parseLong(
                Optional.ofNullable(metricsMap.get("rt"))
                        .filter(v -> StringUtils.isNumeric(v, false))
                        .orElse("0")
        );

        // Use the latest provider response time in the average calculation.
        metrics.beta = 0.5;

        // Calculate the exponentially weighted moving average (EWMA).
        metrics.ewma = metrics.beta * metrics.ewma
                + (1 - metrics.beta) * metrics.lastLatency;

        // Tell getLoad() that fresh provider metrics have arrived.
        metrics.providerUpdated = true;
    }
}

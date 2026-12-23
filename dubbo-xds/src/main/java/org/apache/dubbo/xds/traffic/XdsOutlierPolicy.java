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
package org.apache.dubbo.xds.traffic;

import java.util.Objects;

import com.google.protobuf.Duration;
import com.google.protobuf.UInt32Value;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.OutlierDetection;

/** Immutable A50 configuration, independent of CDS acceptance and load-balancer integration. */
public final class XdsOutlierPolicy {
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final long MAX_DURATION_SECONDS = 315_576_000_000L;
    private static final XdsOutlierPolicy DISABLED =
            new XdsOutlierPolicy(10 * NANOS_PER_SECOND, 30 * NANOS_PER_SECOND, 300 * NANOS_PER_SECOND, 10, null, null);

    private final long intervalNanos;
    private final long baseEjectionTimeNanos;
    private final long maxEjectionTimeNanos;
    private final int maxEjectionPercent;
    private final SuccessRate successRate;
    private final FailurePercentage failurePercentage;

    private XdsOutlierPolicy(
            long intervalNanos,
            long baseEjectionTimeNanos,
            long maxEjectionTimeNanos,
            int maxEjectionPercent,
            SuccessRate successRate,
            FailurePercentage failurePercentage) {
        this.intervalNanos = intervalNanos;
        this.baseEjectionTimeNanos = baseEjectionTimeNanos;
        this.maxEjectionTimeNanos = maxEjectionTimeNanos;
        this.maxEjectionPercent = maxEjectionPercent;
        this.successRate = successRate;
        this.failurePercentage = failurePercentage;
    }

    public static XdsOutlierPolicy disabled() {
        return DISABLED;
    }

    /**
     * Parses the A50 CDS baseline. No outlier_detection means disabled; an empty message enables
     * success-rate ejection with defaults. Success-rate enforcement 0 disables that algorithm;
     * failure-percentage enforcement absent or 0 disables that algorithm.
     *
     * <p>All three supported durations and all four supported percentage fields are validated even
     * when an algorithm is disabled. Other parameters of a disabled algorithm are ignored. All
     * unsupported fields (including consecutive 5xx/gateway/local-origin, split-origin errors,
     * monitors, jitter, active health checking and always_eject_one_host) and unknown fields are
     * ignored, NOT implemented. This is the A50 default-ignore contract, not Envoy equivalence.
     *
     * <p>Invalid supported fields throw IllegalArgumentException for the caller's CDS NACK path.
     * Parsing alone does not install validation or enable outlier detection in the resource graph.
     * Protobuf-valid durations beyond the monotonic long-nanosecond range saturate at Long.MAX_VALUE
     * rather than overflow; that is the runtime timing representation's limit.
     */
    public static XdsOutlierPolicy parse(Cluster cluster) {
        Objects.requireNonNull(cluster, "cluster");
        if (!cluster.hasOutlierDetection()) return disabled();
        OutlierDetection outlier = cluster.getOutlierDetection();
        long interval = outlier.hasInterval() ? duration(outlier.getInterval(), "interval") : 10 * NANOS_PER_SECOND;
        long base = outlier.hasBaseEjectionTime()
                ? duration(outlier.getBaseEjectionTime(), "base_ejection_time")
                : 30 * NANOS_PER_SECOND;
        long maximum = outlier.hasMaxEjectionTime()
                ? duration(outlier.getMaxEjectionTime(), "max_ejection_time")
                : Math.max(300 * NANOS_PER_SECOND, base);
        int maxPercent = percentage(
                outlier.hasMaxEjectionPercent(), outlier.getMaxEjectionPercent(), 10, "max_ejection_percent");
        int successEnforcement = percentage(
                outlier.hasEnforcingSuccessRate(), outlier.getEnforcingSuccessRate(), 100, "enforcing_success_rate");
        int failureEnforcement = percentage(
                outlier.hasEnforcingFailurePercentage(),
                outlier.getEnforcingFailurePercentage(),
                0,
                "enforcing_failure_percentage");
        int failureThreshold = percentage(
                outlier.hasFailurePercentageThreshold(),
                outlier.getFailurePercentageThreshold(),
                85,
                "failure_percentage_threshold");
        SuccessRate success = successEnforcement == 0
                ? null
                : new SuccessRate(
                        unsigned(outlier.hasSuccessRateStdevFactor(), outlier.getSuccessRateStdevFactor(), 1900),
                        successEnforcement,
                        unsigned(outlier.hasSuccessRateMinimumHosts(), outlier.getSuccessRateMinimumHosts(), 5),
                        unsigned(outlier.hasSuccessRateRequestVolume(), outlier.getSuccessRateRequestVolume(), 100));
        FailurePercentage failure = failureEnforcement == 0
                ? null
                : new FailurePercentage(
                        failureThreshold,
                        failureEnforcement,
                        unsigned(
                                outlier.hasFailurePercentageMinimumHosts(),
                                outlier.getFailurePercentageMinimumHosts(),
                                5),
                        unsigned(
                                outlier.hasFailurePercentageRequestVolume(),
                                outlier.getFailurePercentageRequestVolume(),
                                50));
        return new XdsOutlierPolicy(interval, base, maximum, maxPercent, success, failure);
    }

    private static long unsigned(boolean present, UInt32Value value, long defaultValue) {
        return present ? Integer.toUnsignedLong(value.getValue()) : defaultValue;
    }

    private static int percentage(boolean present, UInt32Value value, int defaultValue, String name) {
        long percent = unsigned(present, value, defaultValue);
        if (percent > 100) throw new IllegalArgumentException("outlier_detection " + name + " must be <= 100");
        return (int) percent;
    }

    private static long duration(Duration value, String name) {
        long seconds = value.getSeconds();
        int nanos = value.getNanos();
        if (seconds < 0 || seconds > MAX_DURATION_SECONDS || nanos < 0 || nanos >= NANOS_PER_SECOND) {
            throw new IllegalArgumentException(
                    "outlier_detection " + name + " must be a non-negative protobuf Duration");
        }
        if (seconds > (Long.MAX_VALUE - nanos) / NANOS_PER_SECOND) return Long.MAX_VALUE;
        return seconds * NANOS_PER_SECOND + nanos;
    }

    /** Algorithm presence, not max_ejection_percent, controls counting and sweep scheduling. */
    public boolean isEnabled() {
        return successRate != null || failurePercentage != null;
    }

    public long getIntervalNanos() {
        return intervalNanos;
    }

    public long getBaseEjectionTimeNanos() {
        return baseEjectionTimeNanos;
    }

    public long getMaxEjectionTimeNanos() {
        return maxEjectionTimeNanos;
    }

    public int getMaxEjectionPercent() {
        return maxEjectionPercent;
    }

    public SuccessRate getSuccessRate() {
        return successRate;
    }

    public FailurePercentage getFailurePercentage() {
        return failurePercentage;
    }

    public static final class SuccessRate {
        private final long stdevFactor;
        private final int enforcementPercentage;
        private final long minimumHosts;
        private final long requestVolume;

        private SuccessRate(long stdevFactor, int enforcementPercentage, long minimumHosts, long requestVolume) {
            this.stdevFactor = stdevFactor;
            this.enforcementPercentage = enforcementPercentage;
            this.minimumHosts = minimumHosts;
            this.requestVolume = requestVolume;
        }

        public long getStdevFactor() {
            return stdevFactor;
        }

        public int getEnforcementPercentage() {
            return enforcementPercentage;
        }

        public long getMinimumHosts() {
            return minimumHosts;
        }

        public long getRequestVolume() {
            return requestVolume;
        }
    }

    public static final class FailurePercentage {
        private final int threshold;
        private final int enforcementPercentage;
        private final long minimumHosts;
        private final long requestVolume;

        private FailurePercentage(int threshold, int enforcementPercentage, long minimumHosts, long requestVolume) {
            this.threshold = threshold;
            this.enforcementPercentage = enforcementPercentage;
            this.minimumHosts = minimumHosts;
            this.requestVolume = requestVolume;
        }

        public int getThreshold() {
            return threshold;
        }

        public int getEnforcementPercentage() {
            return enforcementPercentage;
        }

        public long getMinimumHosts() {
            return minimumHosts;
        }

        public long getRequestVolume() {
            return requestVolume;
        }
    }
}

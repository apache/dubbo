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

import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;

import com.google.protobuf.BoolValue;
import com.google.protobuf.Duration;
import com.google.protobuf.UInt32Value;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.OutlierDetection;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class XdsOutlierPolicyTest {
    @Test
    void absentMessageIsDisabledButEmptyMessageEnablesDefaultSuccessRate() {
        XdsOutlierPolicy absent = XdsOutlierPolicy.parse(Cluster.getDefaultInstance());
        assertSame(XdsOutlierPolicy.disabled(), absent);
        assertFalse(absent.isEnabled());
        assertNull(absent.getSuccessRate());
        assertNull(absent.getFailurePercentage());
        XdsOutlierPolicy defaults = parse(OutlierDetection.newBuilder());
        assertTrue(defaults.isEnabled());
        assertEquals(10_000_000_000L, defaults.getIntervalNanos());
        assertEquals(30_000_000_000L, defaults.getBaseEjectionTimeNanos());
        assertEquals(300_000_000_000L, defaults.getMaxEjectionTimeNanos());
        assertEquals(10, defaults.getMaxEjectionPercent());
        assertEquals(1900, defaults.getSuccessRate().getStdevFactor());
        assertEquals(100, defaults.getSuccessRate().getEnforcementPercentage());
        assertEquals(5, defaults.getSuccessRate().getMinimumHosts());
        assertEquals(100, defaults.getSuccessRate().getRequestVolume());
        assertNull(defaults.getFailurePercentage());
    }

    @Test
    void failurePercentageRequiresExplicitPositiveEnforcementAndHasA50Defaults() {
        XdsOutlierPolicy failure = parse(OutlierDetection.newBuilder()
                .setEnforcingSuccessRate(UInt32Value.of(0))
                .setEnforcingFailurePercentage(UInt32Value.of(1)));
        assertTrue(failure.isEnabled());
        assertNull(failure.getSuccessRate());
        assertEquals(85, failure.getFailurePercentage().getThreshold());
        assertEquals(1, failure.getFailurePercentage().getEnforcementPercentage());
        assertEquals(5, failure.getFailurePercentage().getMinimumHosts());
        assertEquals(50, failure.getFailurePercentage().getRequestVolume());
        assertFalse(parse(OutlierDetection.newBuilder().setEnforcingSuccessRate(UInt32Value.of(0)))
                .isEnabled());
        assertFalse(parse(OutlierDetection.newBuilder()
                        .setEnforcingSuccessRate(UInt32Value.of(0))
                        .setEnforcingFailurePercentage(UInt32Value.of(0)))
                .isEnabled());
    }

    @Test
    void explicitValuesAndUnsignedNonPercentageParametersArePreserved() {
        XdsOutlierPolicy policy = parse(OutlierDetection.newBuilder()
                .setInterval(Duration.newBuilder().setNanos(7).build())
                .setBaseEjectionTime(Duration.newBuilder().setSeconds(400).build())
                .setMaxEjectionPercent(UInt32Value.of(100))
                .setSuccessRateStdevFactor(UInt32Value.of(-1))
                .setSuccessRateMinimumHosts(UInt32Value.of(-1))
                .setSuccessRateRequestVolume(UInt32Value.of(-1))
                .setEnforcingFailurePercentage(UInt32Value.of(100))
                .setFailurePercentageThreshold(UInt32Value.of(0))
                .setFailurePercentageMinimumHosts(UInt32Value.of(-1))
                .setFailurePercentageRequestVolume(UInt32Value.of(-1)));
        assertEquals(7, policy.getIntervalNanos());
        assertEquals(400_000_000_000L, policy.getMaxEjectionTimeNanos(), "Default max is at least base");
        assertEquals(0xffff_ffffL, policy.getSuccessRate().getStdevFactor());
        assertEquals(0xffff_ffffL, policy.getSuccessRate().getMinimumHosts());
        assertEquals(0xffff_ffffL, policy.getSuccessRate().getRequestVolume());
        assertEquals(0xffff_ffffL, policy.getFailurePercentage().getMinimumHosts());
        assertEquals(0xffff_ffffL, policy.getFailurePercentage().getRequestVolume());
        assertEquals(0, policy.getFailurePercentage().getThreshold());
        XdsOutlierPolicy explicitMax = parse(OutlierDetection.newBuilder()
                .setBaseEjectionTime(Duration.newBuilder().setSeconds(400).build())
                .setMaxEjectionTime(Duration.getDefaultInstance()));
        assertEquals(0, explicitMax.getMaxEjectionTimeNanos(), "Runtime applies max(base,max)");
    }

    @Test
    void allSupportedPercentagesValidateUnsignedValuesEvenForDisabledAlgorithms() {
        List<BiConsumer<OutlierDetection.Builder, UInt32Value>> setters = Arrays.asList(
                OutlierDetection.Builder::setMaxEjectionPercent,
                OutlierDetection.Builder::setEnforcingSuccessRate,
                OutlierDetection.Builder::setEnforcingFailurePercentage,
                OutlierDetection.Builder::setFailurePercentageThreshold);
        for (BiConsumer<OutlierDetection.Builder, UInt32Value> setter : setters) {
            for (int invalid : new int[] {101, -1, Integer.MIN_VALUE}) {
                OutlierDetection.Builder builder = OutlierDetection.newBuilder()
                        .setEnforcingSuccessRate(UInt32Value.of(0))
                        .setEnforcingFailurePercentage(UInt32Value.of(0));
                setter.accept(builder, UInt32Value.of(invalid));
                assertThrows(IllegalArgumentException.class, () -> parse(builder));
            }
            for (int valid : new int[] {0, 10, 100}) {
                OutlierDetection.Builder builder = OutlierDetection.newBuilder();
                setter.accept(builder, UInt32Value.of(valid));
                assertDoesNotThrow(() -> parse(builder));
            }
        }
    }

    @Test
    void supportedDurationsRejectNegativesInvalidNanosAndOutOfProtobufRange() {
        List<BiConsumer<OutlierDetection.Builder, Duration>> setters = Arrays.asList(
                OutlierDetection.Builder::setInterval,
                OutlierDetection.Builder::setBaseEjectionTime,
                OutlierDetection.Builder::setMaxEjectionTime);
        List<Duration> invalid = Arrays.asList(
                Duration.newBuilder().setSeconds(-1).build(),
                Duration.newBuilder().setNanos(-1).build(),
                Duration.newBuilder().setSeconds(1).setNanos(-1).build(),
                Duration.newBuilder().setSeconds(-1).setNanos(1).build(),
                Duration.newBuilder().setNanos(1_000_000_000).build(),
                Duration.newBuilder().setSeconds(315_576_000_001L).build(),
                Duration.newBuilder().setSeconds(Long.MAX_VALUE).build());
        for (BiConsumer<OutlierDetection.Builder, Duration> setter : setters) {
            for (Duration value : invalid) {
                OutlierDetection.Builder builder =
                        OutlierDetection.newBuilder().setEnforcingSuccessRate(UInt32Value.of(0));
                setter.accept(builder, value);
                assertThrows(IllegalArgumentException.class, () -> parse(builder));
            }
            for (Duration value : Arrays.asList(
                    Duration.getDefaultInstance(),
                    Duration.newBuilder().setNanos(999_999_999).build(),
                    Duration.newBuilder()
                            .setSeconds(315_576_000_000L)
                            .setNanos(999_999_999)
                            .build())) {
                OutlierDetection.Builder builder = OutlierDetection.newBuilder();
                setter.accept(builder, value);
                assertDoesNotThrow(() -> parse(builder));
            }
        }
    }

    @Test
    void hugeValidDurationsSaturateWithoutWrappingAndLongNanosBoundaryIsExact() {
        XdsOutlierPolicy huge = parse(OutlierDetection.newBuilder()
                .setInterval(Duration.newBuilder().setSeconds(315_576_000_000L).build()));
        assertEquals(Long.MAX_VALUE, huge.getIntervalNanos());
        XdsOutlierPolicy boundary = parse(OutlierDetection.newBuilder()
                .setBaseEjectionTime(Duration.newBuilder()
                        .setSeconds(Long.MAX_VALUE / 1_000_000_000L)
                        .setNanos((int) (Long.MAX_VALUE % 1_000_000_000L))
                        .build()));
        assertEquals(Long.MAX_VALUE, boundary.getBaseEjectionTimeNanos());
        assertEquals(Long.MAX_VALUE, boundary.getMaxEjectionTimeNanos());
    }

    @Test
    void unsupportedEnvoyAlgorithmsAndParametersAreIgnoredNotEnabledOrValidated() {
        XdsOutlierPolicy ignored = parse(OutlierDetection.newBuilder()
                .setEnforcingSuccessRate(UInt32Value.of(0))
                .setConsecutive5Xx(UInt32Value.of(1))
                .setEnforcingConsecutive5Xx(UInt32Value.of(-1))
                .setConsecutiveGatewayFailure(UInt32Value.of(1))
                .setEnforcingConsecutiveGatewayFailure(UInt32Value.of(100))
                .setSplitExternalLocalOriginErrors(true)
                .setConsecutiveLocalOriginFailure(UInt32Value.of(1))
                .setEnforcingConsecutiveLocalOriginFailure(UInt32Value.of(100))
                .setEnforcingLocalOriginSuccessRate(UInt32Value.of(100))
                .setEnforcingFailurePercentageLocalOrigin(UInt32Value.of(100))
                .setMaxEjectionTimeJitter(Duration.newBuilder().setSeconds(-1).build())
                .setAlwaysEjectOneHost(BoolValue.of(true))
                .setSuccessfulActiveHealthCheckUnejectHost(BoolValue.of(true)));
        assertFalse(ignored.isEnabled());
        assertNull(ignored.getSuccessRate());
        assertNull(ignored.getFailurePercentage());
    }

    private static XdsOutlierPolicy parse(OutlierDetection.Builder outlier) {
        return XdsOutlierPolicy.parse(
                Cluster.newBuilder().setOutlierDetection(outlier).build());
    }
}

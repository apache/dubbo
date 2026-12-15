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

import org.apache.dubbo.xds.traffic.XdsOutlierDetector.Address;
import org.apache.dubbo.xds.traffic.XdsOutlierDetector.AttemptPermit;
import org.apache.dubbo.xds.traffic.XdsOutlierDetector.Key;
import org.apache.dubbo.xds.traffic.XdsOutlierDetector.Snapshot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.google.protobuf.BoolValue;
import com.google.protobuf.Duration;
import com.google.protobuf.UInt32Value;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.OutlierDetection;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Real policy/algorithm tests only; these are not transport or Istio integration tests. */
class XdsOutlierDetectorTest {
    private final AtomicLong clock = new AtomicLong();
    private static final Address A = new Address("127.0.0.1", 7070);
    private static final Address B = new Address("127.0.0.1", 7071);
    private static final Key KEY = new Key("echo.test:7070", "outbound|7070||echo.test", 0);

    @Test
    void disabledAlgorithmsDoNotCountScheduleOrEject() {
        try (XdsOutlierDetector detector = detector()) {
            detector.update(XdsOutlierPolicy.disabled(), Collections.singletonList(A));
            outcomes(detector, A, 0, 100);
            assertFalse(detector.needsSweep());
            assertEquals(-1, detector.nextSweepDelayNanos());
            assertFalse(detector.tick(Long.MAX_VALUE));
            assertEquals(0, snapshot(detector, A).getActiveFailures());
            detector.update(
                    parse(failure().setEnforcingFailurePercentage(UInt32Value.of(0))), Collections.singletonList(A));
            assertFalse(detector.needsSweep());
        }
    }

    @Test
    void successOutlierUsesPopulationStdevAndDefaultsWithStrictLessThan() {
        List<Address> hosts = hosts(5);
        try (XdsOutlierDetector detector = detector()) {
            detector.update(parse(timing().setMaxEjectionPercent(UInt32Value.of(100))), hosts);
            for (int i = 0; i < 4; i++) outcomes(detector, hosts.get(i), 100, 0);
            outcomes(detector, hosts.get(4), 0, 100);
            assertTrue(detector.tick(1));
            // Mean=.8, population stdev=.4, default factor=1.9 => threshold=.04.
            // Sample stdev would produce a negative threshold and miss this outlier.
            for (int i = 0; i < 4; i++) assertFalse(detector.isEjected(hosts.get(i)));
            assertTrue(detector.isEjected(hosts.get(4)));
        }
        try (XdsOutlierDetector detector = detector()) {
            detector.update(
                    parse(timing().setSuccessRateMinimumHosts(UInt32Value.of(2))
                            .setSuccessRateRequestVolume(UInt32Value.of(1))
                            .setSuccessRateStdevFactor(UInt32Value.of(0))
                            .setMaxEjectionPercent(UInt32Value.of(100))),
                    Arrays.asList(A, B));
            outcomes(detector, A, 1, 0);
            outcomes(detector, B, 1, 0);
            assertFalse(detector.tick(1), "Both success rates equal the threshold");
        }
    }

    @Test
    void successVolumeAndMinimumHostsExcludeIdleOrLowVolumeHosts() {
        List<Address> hosts = hosts(5);
        try (XdsOutlierDetector detector = detector()) {
            detector.update(parse(timing().setMaxEjectionPercent(UInt32Value.of(100))), hosts);
            for (int i = 0; i < 4; i++) outcomes(detector, hosts.get(i), 100, 0);
            outcomes(detector, hosts.get(4), 0, 99);
            assertFalse(detector.tick(1), "Only four addresses meet the default volume of 100");
            outcomes(detector, hosts.get(4), 0, 100);
            assertFalse(detector.tick(2), "Previous-window traffic cannot satisfy minimum hosts");
        }
    }

    @Test
    void failureThresholdIsStrictGreaterAndVolumeMinimumHostsAreEligibleHosts() {
        try (XdsOutlierDetector detector = detector()) {
            detector.update(
                    parse(failure().setFailurePercentageRequestVolume(UInt32Value.of(20))),
                    Collections.singletonList(A));
            outcomes(detector, A, 3, 17);
            assertFalse(detector.tick(1), "85 percent equals threshold; do not eject");
            outcomes(detector, A, 2, 18);
            assertTrue(detector.tick(2));
        }
        try (XdsOutlierDetector detector = detector()) {
            detector.update(
                    parse(failure()
                            .setFailurePercentageMinimumHosts(UInt32Value.of(2))
                            .setFailurePercentageRequestVolume(UInt32Value.of(2))),
                    Arrays.asList(A, B));
            outcomes(detector, A, 0, 2);
            outcomes(detector, B, 1, 0);
            assertFalse(detector.tick(1), "Two addresses but only one has enough volume");
            outcomes(detector, A, 0, 1);
            outcomes(detector, B, 2, 0);
            assertFalse(detector.tick(2), "A is individually below the request volume");
            outcomes(detector, A, 0, 2);
            outcomes(detector, B, 2, 0);
            assertTrue(detector.tick(3));
            assertFalse(detector.isEjected(B));
        }
    }

    @Test
    void zeroRequestVolumeDoesNotGiveIdleAddressesAnArtificialFailureRate() {
        try (XdsOutlierDetector detector = detector()) {
            detector.update(
                    parse(failure()
                            .setFailurePercentageRequestVolume(UInt32Value.of(0))
                            .setFailurePercentageMinimumHosts(UInt32Value.of(0))),
                    Arrays.asList(A, B));
            assertFalse(detector.tick(1));
            assertFalse(detector.isEjected(A));
            assertFalse(detector.isEjected(B));
        }
    }

    @Test
    void maxEjectionPercentNeverRoundsUpOrAlwaysEjectsOneHost() {
        for (int count : new int[] {1, 9, 10, 11, 20}) {
            List<Address> hosts = hosts(count);
            for (int max : new int[] {0, 10, 100}) {
                try (XdsOutlierDetector detector = detector()) {
                    detector.update(
                            parse(failure()
                                    .setMaxEjectionPercent(UInt32Value.of(max))
                                    .setAlwaysEjectOneHost(BoolValue.of(true))),
                            hosts);
                    for (Address host : hosts) outcomes(detector, host, 0, 1);
                    detector.tick(1);
                    assertEquals(count * max / 100, ejectedCount(detector));
                    assertTrue(detector.needsSweep(), "max=0 does not disable algorithms or counting");
                }
            }
        }
    }

    @Test
    void twoAlgorithmsCannotEjectTheSameEndpointTwiceInOneSweepOrWhileAlreadyEjected() {
        List<Address> hosts = hosts(5);
        AtomicInteger draws = new AtomicInteger();
        try (XdsOutlierDetector detector = new XdsOutlierDetector(KEY, clock::get, () -> {
            draws.incrementAndGet();
            return 0;
        })) {
            detector.update(
                    parse(failure().clearEnforcingSuccessRate().setSuccessRateRequestVolume(UInt32Value.of(1))), hosts);
            for (int i = 0; i < 4; i++) outcomes(detector, hosts.get(i), 1, 0);
            Address bad = hosts.get(4);
            AttemptPermit inFlight = detector.newAttempt(bad);
            outcomes(detector, bad, 0, 1);
            assertTrue(detector.tick(1));
            assertEquals(1, ejectedCount(detector));
            assertEquals(1, draws.get());
            assertEquals(1, snapshot(detector, bad).getEjectionMultiplier());
            inFlight.recordOutcome(false);
            assertFalse(detector.tick(2));
            assertEquals(1, draws.get(), "Already-ejected endpoints do not consume enforcement draws");
            assertEquals(1, snapshot(detector, bad).getEjectionMultiplier());
            assertEquals(Long.valueOf(1), snapshot(detector, bad).getEjectionTimestampNanos());
            // An actual attempt acquired before a concurrent picker-state refresh still counts.
            detector.newAttempt(bad).recordOutcome(false);
            assertEquals(1, snapshot(detector, bad).getActiveFailures());
            assertFalse(detector.tick(3));
            assertEquals(1, snapshot(detector, bad).getEjectionMultiplier());
            assertEquals(1, draws.get());
        }
    }

    @Test
    void ejectionBackoffRecoversStrictlyAfterDurationCapsAndDecaysOnlyOnUnejectedSweeps() {
        try (XdsOutlierDetector detector = detector()) {
            detector.update(parse(failure()), Collections.singletonList(A));
            outcomes(detector, A, 0, 1);
            assertTrue(detector.tick(1));
            assertFalse(detector.tick(3), "Equal to timestamp + base is still ejected");
            assertTrue(detector.isEjected(A));
            assertTrue(detector.tick(4));
            assertEquals(1, snapshot(detector, A).getEjectionMultiplier(), "No decay on recovery sweep");
            outcomes(detector, A, 0, 1);
            assertTrue(detector.tick(5));
            assertEquals(2, snapshot(detector, A).getEjectionMultiplier());
            assertFalse(detector.tick(9));
            assertTrue(detector.tick(10));
            outcomes(detector, A, 0, 1);
            assertTrue(detector.tick(11));
            assertEquals(3, snapshot(detector, A).getEjectionMultiplier());
            assertFalse(detector.tick(16), "min(2*3, max(2,5)) is 5");
            assertTrue(detector.tick(17));
            assertNull(snapshot(detector, A).getEjectionTimestampNanos());
            detector.tick(18);
            assertEquals(2, snapshot(detector, A).getEjectionMultiplier());
            detector.tick(19);
            detector.tick(20);
            assertEquals(0, snapshot(detector, A).getEjectionMultiplier());
        }
    }

    @Test
    void backoffMultiplicationSaturatesInsteadOfOverflowingIntoImmediateRecovery() {
        long base = Long.MAX_VALUE / 2 + 1;
        Duration baseDuration = Duration.newBuilder()
                .setSeconds(base / 1_000_000_000L)
                .setNanos((int) (base % 1_000_000_000L))
                .build();
        try (XdsOutlierDetector detector = detector()) {
            detector.update(
                    parse(failure()
                            .setBaseEjectionTime(baseDuration)
                            .setMaxEjectionTime(Duration.newBuilder()
                                    .setSeconds(315_576_000_000L)
                                    .build())),
                    Collections.singletonList(A));
            outcomes(detector, A, 0, 1);
            assertTrue(detector.tick(1));
            assertFalse(detector.tick(base + 1));
            assertTrue(detector.tick(base + 2));
            outcomes(detector, A, 0, 1);
            assertTrue(detector.tick(base + 3));
            assertEquals(2, snapshot(detector, A).getEjectionMultiplier());
            assertFalse(detector.tick(base + 4));
            assertTrue(detector.isEjected(A));
        }
    }

    @Test
    void maxEjectionTimeSmallerThanBaseDoesNotShortenBaseAndZeroDurationIsStrict() {
        try (XdsOutlierDetector detector = detector()) {
            detector.update(
                    parse(failure().setBaseEjectionTime(nanos(3)).setMaxEjectionTime(nanos(1))),
                    Collections.singletonList(A));
            outcomes(detector, A, 0, 1);
            detector.tick(1);
            assertFalse(detector.tick(4));
            assertTrue(detector.tick(5));
        }
        try (XdsOutlierDetector detector = detector()) {
            detector.update(
                    parse(failure()
                            .setInterval(nanos(0))
                            .setBaseEjectionTime(nanos(0))
                            .setMaxEjectionTime(nanos(0))),
                    Collections.singletonList(A));
            outcomes(detector, A, 0, 1);
            assertTrue(detector.tick(0));
            assertTrue(detector.isEjected(A), "Do not uneject at the same timestamp even for zero duration");
            assertFalse(detector.tick(0));
            assertTrue(detector.tick(1));
        }
    }

    @Test
    void enabledUpdatesRetainLastTimerTimestampWindowAndEjectionState() {
        clock.set(100);
        try (XdsOutlierDetector detector = detector()) {
            detector.update(parse(failure().setInterval(nanos(10))), Arrays.asList(A, B));
            long generation = snapshot(detector, A).getGeneration();
            outcomes(detector, A, 0, 1);
            clock.set(104);
            detector.update(
                    parse(failure().setInterval(nanos(6))), Arrays.asList(B, new Address(A.getHost(), A.getPort())));
            assertEquals(2, detector.nextSweepDelayNanos());
            assertEquals(generation, snapshot(detector, A).getGeneration());
            assertEquals(1, snapshot(detector, A).getActiveFailures());
            assertFalse(detector.tick(105));
            assertTrue(detector.tick(106));
            assertEquals(1, snapshot(detector, A).getWindowFailures());
            clock.set(107);
            detector.update(
                    parse(failure()
                            .setInterval(nanos(1))
                            .setBaseEjectionTime(nanos(0))
                            .setMaxEjectionTime(nanos(0))),
                    Arrays.asList(A, B));
            assertTrue(detector.isEjected(A));
            assertEquals(0, detector.nextSweepDelayNanos());
            assertTrue(detector.tick(107), "Recovery uses current config while retaining original timestamp");
        }
    }

    @Test
    void shortenedOverdueIntervalStartsImmediatelyAndLateTimerDoesOnlyOneWindowSwap() {
        try (XdsOutlierDetector detector = detector()) {
            detector.update(parse(failure().setInterval(nanos(10))), Collections.singletonList(A));
            outcomes(detector, A, 1, 0);
            clock.set(20);
            detector.update(parse(failure().setInterval(nanos(5))), Collections.singletonList(A));
            assertEquals(0, detector.nextSweepDelayNanos());
            assertFalse(detector.tick());
            assertEquals(1, snapshot(detector, A).getWindowSuccesses());
            assertEquals(5, detector.nextSweepDelayNanos());
            assertFalse(detector.tick(20));
            assertEquals(1, snapshot(detector, A).getWindowSuccesses(), "Not due: do not swap twice");
        }
    }

    @Test
    void disableClearsEjectionMultiplierBothBucketsAndInvalidatesOldCountingEpoch() {
        try (XdsOutlierDetector detector = detector()) {
            detector.update(parse(failure()), Collections.singletonList(A));
            AttemptPermit beforeReset = detector.newAttempt(A);
            outcomes(detector, A, 0, 1);
            detector.tick(1);
            long generation = snapshot(detector, A).getGeneration();
            detector.update(XdsOutlierPolicy.disabled(), Collections.singletonList(A));
            assertFalse(detector.isEjected(A));
            assertFalse(detector.needsSweep());
            assertEquals(-1, detector.nextSweepDelayNanos());
            assertEquals(0, snapshot(detector, A).getEjectionMultiplier());
            assertEquals(0, snapshot(detector, A).getActiveFailures());
            assertEquals(0, snapshot(detector, A).getWindowFailures());
            clock.set(50);
            detector.update(parse(failure()), Collections.singletonList(A));
            assertEquals(1, detector.nextSweepDelayNanos());
            assertEquals(generation, snapshot(detector, A).getGeneration());
            beforeReset.recordOutcome(false);
            assertEquals(0, snapshot(detector, A).getActiveFailures(), "Pre-disable permits cannot cross reset");
            assertFalse(detector.tick(51));
            outcomes(detector, A, 0, 1);
            assertTrue(detector.tick(52));
            assertEquals(1, snapshot(detector, A).getEjectionMultiplier());
        }
    }

    @Test
    void unchangedAddressesRetainEntriesRemovedAddressesRetireAndLateCallbacksCannotPolluteReadd() {
        try (XdsOutlierDetector detector = detector()) {
            XdsOutlierPolicy policy = parse(failure());
            detector.update(policy, Arrays.asList(A, B));
            long oldGeneration = snapshot(detector, A).getGeneration();
            long bGeneration = snapshot(detector, B).getGeneration();
            AttemptPermit oldA = detector.newAttempt(A);
            AttemptPermit retainedB = detector.newAttempt(B);
            detector.update(policy, Collections.singletonList(B));
            assertEquals(1, detector.snapshot().size());
            detector.update(policy, Arrays.asList(A, B));
            assertTrue(snapshot(detector, A).getGeneration() > oldGeneration);
            assertEquals(bGeneration, snapshot(detector, B).getGeneration());
            oldA.recordOutcome(false);
            retainedB.recordOutcome(true);
            assertEquals(0, snapshot(detector, A).getActiveFailures());
            assertEquals(1, snapshot(detector, B).getActiveSuccesses());
            detector.newAttempt(new Address("gone.test", 7070)).recordOutcome(false);
            assertEquals(2, detector.snapshot().size(), "Unknown callbacks do not recreate idle entries");
            detector.update(policy, Collections.emptyList());
            assertTrue(detector.snapshot().isEmpty());
            assertFalse(detector.needsSweep());
            clock.set(100);
            detector.update(policy, Collections.singletonList(A));
            assertEquals(0, detector.nextSweepDelayNanos(), "Enabled idle retains last timer timestamp");
        }
    }

    @Test
    void addressShrinkRetainsExistingEjectionsButCannotOverEjectFurther() {
        List<Address> hosts = hosts(10);
        try (XdsOutlierDetector detector = detector()) {
            XdsOutlierPolicy policy = parse(failure().setMaxEjectionPercent(UInt32Value.of(10)));
            detector.update(policy, hosts);
            outcomes(detector, hosts.get(0), 0, 1);
            assertTrue(detector.tick(1));
            detector.update(policy, hosts.subList(0, 2));
            assertTrue(detector.isEjected(hosts.get(0)));
            outcomes(detector, hosts.get(1), 0, 1);
            assertFalse(detector.tick(2));
            assertFalse(detector.isEjected(hosts.get(1)), "Retained ejection already exhausts smaller cap");
        }
    }

    @Test
    void terminalOutcomeCountsOnceAndLongStreamsCompleteInCurrentNotStartingWindow() {
        try (XdsOutlierDetector detector = detector()) {
            detector.update(parse(failure()), Collections.singletonList(A));
            AttemptPermit stream = detector.newAttempt(A);
            detector.tick(1);
            detector.tick(2);
            assertEquals(0, snapshot(detector, A).getWindowSuccesses(), "No establishment success");
            stream.recordOutcome(true);
            stream.recordOutcome(false);
            stream.close();
            assertEquals(1, snapshot(detector, A).getActiveSuccesses());
            assertEquals(0, snapshot(detector, A).getActiveFailures());
            detector.tick(3);
            assertEquals(1, snapshot(detector, A).getWindowSuccesses());
            detector.tick(4);
            assertEquals(0, snapshot(detector, A).getWindowSuccesses(), "Double bucket clears old windows");
            AttemptPermit abandoned = detector.newAttempt(A);
            abandoned.close();
            abandoned.close();
            abandoned.recordOutcome(false);
            assertEquals(0, snapshot(detector, A).getActiveFailures());
            AttemptPermit cancelledTransport = detector.newAttempt(A);
            cancelledTransport.recordOutcome(false);
            cancelledTransport.recordOutcome(true);
            assertEquals(1, snapshot(detector, A).getActiveFailures(), "Actual terminal failure is recorded once");
        }
    }

    @Test
    void closeIsIdempotentCancelsSchedulingRemovesEntriesAndMakesAllOldPermitsSafe() {
        XdsOutlierDetector detector = detector();
        detector.update(parse(failure()), Collections.singletonList(A));
        AttemptPermit inFlight = detector.newAttempt(A);
        detector.close();
        detector.close();
        inFlight.recordOutcome(false);
        inFlight.close();
        detector.update(parse(failure()), Arrays.asList(A, B));
        detector.newAttempt(A).recordOutcome(false);
        assertTrue(detector.snapshot().isEmpty());
        assertFalse(detector.needsSweep());
        assertEquals(-1, detector.nextSweepDelayNanos());
        assertFalse(detector.tick(100));
    }

    @Test
    void sameHostPortAcrossInvokerIdentitiesDeduplicatesWithoutMergingDifferentPorts() {
        Address alias = new Address(A.getHost(), A.getPort());
        try (XdsOutlierDetector detector = detector()) {
            detector.update(parse(failure()), Arrays.asList(A, alias, B));
            assertEquals(2, detector.snapshot().size());
            detector.newAttempt(A).recordOutcome(true);
            detector.newAttempt(alias).recordOutcome(false);
            assertEquals(1, snapshot(detector, A).getActiveSuccesses());
            assertEquals(1, snapshot(detector, alias).getActiveFailures());
            assertEquals(0, snapshot(detector, B).getActiveFailures());
        }
        assertEquals(new Address("[::1]", 7070), new Address("::1", 7070));
        assertEquals("[::1]:7070", new Address("::1", 7070).toString());
    }

    @Test
    void targetClusterPriorityAndDetectorInstancesHaveIsolatedStatisticsAndEjectionLimits() {
        List<Key> keys = Arrays.asList(
                KEY,
                new Key(KEY.getTarget(), KEY.getCluster(), 1),
                new Key(KEY.getTarget(), "other-cluster", 0),
                new Key("other-target", KEY.getCluster(), 0),
                new Key(KEY.getTarget(), KEY.getCluster(), 0));
        List<XdsOutlierDetector> detectors = new ArrayList<>();
        try {
            for (Key key : keys) {
                XdsOutlierDetector detector = new XdsOutlierDetector(key, clock::get, () -> 0);
                detector.update(parse(failure()), Collections.singletonList(A));
                detectors.add(detector);
            }
            outcomes(detectors.get(0), A, 0, 1);
            for (XdsOutlierDetector detector : detectors) detector.tick(1);
            assertTrue(detectors.get(0).isEjected(A));
            for (int i = 1; i < detectors.size(); i++) {
                assertFalse(detectors.get(i).isEjected(A));
                assertEquals(0, snapshot(detectors.get(i), A).getWindowFailures());
            }
            assertEquals(KEY, keys.get(4));
            assertEquals(KEY.hashCode(), keys.get(4).hashCode());
            for (int i = 1; i < 4; i++) assertNotEquals(KEY, keys.get(i));
            assertEquals(0xffff_ffffL, new Key("t", "c", 0xffff_ffffL).getPriority());
            assertThrows(IllegalArgumentException.class, () -> new Key("t", "c", -1));
            assertThrows(IllegalArgumentException.class, () -> new Key("t", "c", 0x1_0000_0000L));
        } finally {
            detectors.forEach(XdsOutlierDetector::close);
        }
    }

    @Test
    void deterministicEnforcementUsesStrictRandomComparisonAndRandomConstructor() {
        AtomicInteger draws = new AtomicInteger();
        try (XdsOutlierDetector detector =
                new XdsOutlierDetector(KEY, clock::get, () -> 49 + draws.getAndIncrement())) {
            detector.update(parse(failure().setEnforcingFailurePercentage(UInt32Value.of(50))), Arrays.asList(A, B));
            outcomes(detector, A, 0, 1);
            outcomes(detector, B, 0, 1);
            detector.tick(1);
            assertTrue(detector.isEjected(A));
            assertFalse(detector.isEjected(B), "Sample equal to enforcement percentage does not eject");
            assertEquals(2, draws.get());
        }
        try (XdsOutlierDetector detector = new XdsOutlierDetector(KEY, clock::get, new Random(123))) {
            detector.update(
                    parse(failure().setEnforcingFailurePercentage(UInt32Value.of(50))), Collections.singletonList(A));
            outcomes(detector, A, 0, 1);
            detector.tick(1);
            assertEquals(new Random(123).nextInt(100) < 50, detector.isEjected(A));
        }
    }

    @Test
    void snapshotsAreImmutableCopiesBoundedToCurrentAddresses() {
        try (XdsOutlierDetector detector = detector()) {
            detector.update(parse(failure()), Arrays.asList(A, B));
            List<Snapshot> before = detector.snapshot();
            assertThrows(UnsupportedOperationException.class, before::clear);
            outcomes(detector, A, 0, 1);
            detector.tick(1);
            assertFalse(before.get(0).isEjected());
            assertEquals(0, before.get(0).getActiveFailures());
            assertEquals(KEY, snapshot(detector, A).getKey());
            detector.update(parse(failure()), Collections.singletonList(B));
            assertEquals(1, detector.snapshot().size());
            assertEquals(2, before.size());
        }
    }

    @Test
    void monotonicNanoTimeWrapStillSchedulesAndRecoversWithoutWallClockOrSleep() {
        clock.set(Long.MAX_VALUE - 2);
        try (XdsOutlierDetector detector = detector()) {
            detector.update(parse(failure().setInterval(nanos(4))), Collections.singletonList(A));
            outcomes(detector, A, 0, 1);
            assertEquals(1, detector.nextSweepDelayNanos(Long.MIN_VALUE));
            assertTrue(detector.tick(Long.MIN_VALUE + 1));
            assertEquals(4, detector.nextSweepDelayNanos(Long.MIN_VALUE + 1));
            assertTrue(detector.tick(Long.MIN_VALUE + 5));
            assertFalse(detector.isEjected(A));
        }
    }

    private XdsOutlierDetector detector() {
        return new XdsOutlierDetector(KEY, clock::get, () -> 0);
    }

    private static OutlierDetection.Builder timing() {
        return OutlierDetection.newBuilder()
                .setInterval(nanos(1))
                .setBaseEjectionTime(nanos(2))
                .setMaxEjectionTime(nanos(5));
    }

    private static OutlierDetection.Builder failure() {
        return timing().setEnforcingSuccessRate(UInt32Value.of(0))
                .setEnforcingFailurePercentage(UInt32Value.of(100))
                .setFailurePercentageMinimumHosts(UInt32Value.of(1))
                .setFailurePercentageRequestVolume(UInt32Value.of(1))
                .setMaxEjectionPercent(UInt32Value.of(100));
    }

    private static Duration nanos(int nanos) {
        return Duration.newBuilder().setNanos(nanos).build();
    }

    private static XdsOutlierPolicy parse(OutlierDetection.Builder outlier) {
        return XdsOutlierPolicy.parse(
                Cluster.newBuilder().setOutlierDetection(outlier).build());
    }

    private static List<Address> hosts(int count) {
        List<Address> hosts = new ArrayList<>();
        for (int i = 0; i < count; i++) hosts.add(new Address("127.0.0.1", 7000 + i));
        return hosts;
    }

    private static void outcomes(XdsOutlierDetector detector, Address address, int successes, int failures) {
        for (int i = 0; i < successes; i++) detector.newAttempt(address).recordOutcome(true);
        for (int i = 0; i < failures; i++) detector.newAttempt(address).recordOutcome(false);
    }

    private static Snapshot snapshot(XdsOutlierDetector detector, Address address) {
        return detector.snapshot().stream()
                .filter(value -> value.getAddress().equals(address))
                .findFirst()
                .get();
    }

    private static long ejectedCount(XdsOutlierDetector detector) {
        return detector.snapshot().stream().filter(Snapshot::isEjected).count();
    }
}

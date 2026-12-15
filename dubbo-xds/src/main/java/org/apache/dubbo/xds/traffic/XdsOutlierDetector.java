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

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * Standalone A50 statistics for one target/cluster/priority, with no global state or owned threads.
 * The owner supplies accepted logical addresses, schedules tick on its shared execution pool, checks
 * isEjected when picking, and records actual transport attempt outcomes (each retry separately).
 * This class never destroys invokers, removes discovery endpoints, or changes connection state.
 */
public final class XdsOutlierDetector implements AutoCloseable {
    private final Key key;
    private final LongSupplier clock;
    private final IntSupplier randomPercent;
    private final Map<Address, Entry> entries = new LinkedHashMap<>();
    private XdsOutlierPolicy policy = XdsOutlierPolicy.disabled();
    private long nextGeneration;
    private long lastSweepNanos;
    private boolean timerStarted;
    private boolean closed;

    public XdsOutlierDetector(Key key) {
        this(key, System::nanoTime, () -> ThreadLocalRandom.current().nextInt(100));
    }

    public XdsOutlierDetector(Key key, LongSupplier clock, Random random) {
        this(key, clock, percentSource(random));
    }

    /** Clock is monotonic; randomPercent must return integers in [0, 100). */
    public XdsOutlierDetector(Key key, LongSupplier clock, IntSupplier randomPercent) {
        this.key = Objects.requireNonNull(key, "key");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.randomPercent = Objects.requireNonNull(randomPercent, "randomPercent");
    }

    private static IntSupplier percentSource(Random random) {
        Objects.requireNonNull(random, "random");
        return () -> random.nextInt(100);
    }

    public Key getKey() {
        return key;
    }

    /**
     * Attributes, locality, policy/endpoint weights, security epochs and invoker identity must NOT
     * enter Address. Multiple identities for the same host/port share one entry. Multi-address
     * transports are not eligible: the caller must not issue a permit for them.
     *
     * <p>Unchanged addresses retain statistics, ejection and multiplier. Removed entries are
     * immediately retired with no history; late permits cannot reach a subsequently re-added entry.
     * Enabled-to-enabled config changes preserve the last timer timestamp and current window.
     * Disabling both algorithms cancels scheduling, clears ejections, multipliers and counters, and
     * invalidates outstanding permits; re-enabling starts a new counting epoch.
     */
    public synchronized void update(XdsOutlierPolicy policy, Collection<Address> addresses) {
        update(policy, addresses, null);
    }

    /** Internal accepted-topology stamps; suppliers are lock-free graph getters, never user callbacks. */
    synchronized void update(
            XdsOutlierPolicy policy, Collection<Address> addresses, Map<Address, BooleanSupplier> epochs) {
        if (closed) return;
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(addresses, "addresses");
        Set<Address> unique = new LinkedHashSet<>();
        for (Address address : addresses) unique.add(Objects.requireNonNull(address, "address"));
        Iterator<Map.Entry<Address, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Address, Entry> current = iterator.next();
            if (!unique.contains(current.getKey())
                    || (epochs != null && current.getValue().acceptedEpoch != epochs.get(current.getKey()))) {
                current.getValue().retire();
                iterator.remove();
            }
        }
        for (Address address : unique) {
            if (!entries.containsKey(address))
                entries.put(address, new Entry(address, ++nextGeneration, epochs == null ? null : epochs.get(address)));
        }
        this.policy = policy;
        if (!policy.isEnabled()) {
            timerStarted = false;
            for (Entry entry : entries.values()) {
                entry.resetCounters();
                entry.ejected = false;
                entry.multiplier = 0;
            }
        } else if (!timerStarted) {
            lastSweepNanos = clock.getAsLong();
            timerStarted = true;
            for (Entry entry : entries.values()) entry.resetCounters();
        }
    }

    /** Whether the owner needs a sweep task, not whether it is already due. Empty address sets idle. */
    public synchronized boolean needsSweep() {
        return !closed && timerStarted && !entries.isEmpty();
    }

    /** Returns -1 when no task is needed, otherwise a non-negative delay (0 means due). */
    public synchronized long nextSweepDelayNanos() {
        return nextSweepDelayNanos(clock.getAsLong());
    }

    public synchronized long nextSweepDelayNanos(long now) {
        if (!needsSweep()) return -1;
        long elapsed = elapsed(now, lastSweepNanos);
        return elapsed >= policy.getIntervalNanos() ? 0 : policy.getIntervalNanos() - elapsed;
    }

    public synchronized boolean isEjected(Address address) {
        Entry entry = entries.get(address);
        return entry != null && entry.isCurrent() && entry.ejected;
    }

    /**
     * Issue ONLY after admission and acquisition of an actual transport attempt: circuit/EDS drops,
     * buffering and synthetic fault responses are not upstream outcomes. Unknown addresses and
     * disabled/closed detectors return an inert permit. This is accounting, not an admission gate:
     * an already-acquired transport attempt still counts if ejection raced with picking. Unary and
     * long-lived streams record exactly once at their terminal outcome; stream
     * establishment or individual messages must not be recorded as success. The caller classifies
     * the final gRPC status into success/failure; A50 has no separate local-origin classification.
     */
    public synchronized AttemptPermit newAttempt(Address address) {
        Entry entry = entries.get(address);
        if (closed || !policy.isEnabled() || entry == null || !entry.isCurrent()) entry = null;
        return new AttemptPermit(entry);
    }

    public boolean tick() {
        return tick(clock.getAsLong());
    }

    /**
     * Performs at most one due sweep, even after a delayed timer. Returns true only if ejection
     * eligibility changed, so the owner can refresh picking state. Counter swapping and completion
     * recording are serialized: completions crossing a window enter the current active bucket.
     * Monotonic differences support nanoTime wrap within its signed-long elapsed-time range.
     */
    public synchronized boolean tick(long now) {
        if (nextSweepDelayNanos(now) != 0) return false;
        lastSweepNanos = now;
        for (Entry entry : entries.values()) entry.swap();
        int ejected = 0;
        for (Entry entry : entries.values()) if (entry.ejected) ejected++;
        int capacity = (int) ((long) entries.size() * policy.getMaxEjectionPercent() / 100);
        int remaining = Math.max(0, capacity - ejected);
        int afterSuccess = successRate(now, remaining);
        int afterFailure = failurePercentage(now, afterSuccess);
        boolean changed = afterFailure != remaining;
        for (Entry entry : entries.values()) {
            if (!entry.ejected) {
                if (entry.multiplier > 0) entry.multiplier--;
            } else if (elapsed(now, entry.ejectionNanos) > ejectionDuration(entry.multiplier)) {
                entry.ejected = false;
                changed = true;
            }
        }
        return changed;
    }

    private int successRate(long now, int remaining) {
        XdsOutlierPolicy.SuccessRate config = policy.getSuccessRate();
        if (config == null || remaining == 0) return remaining;
        int hosts = 0;
        double sum = 0;
        for (Entry entry : entries.values()) {
            if (entry.window.hasVolume(config.getRequestVolume())) {
                hosts++;
                sum += entry.window.successRate();
            }
        }
        if (hosts == 0 || hosts < config.getMinimumHosts()) return remaining;
        double mean = sum / hosts;
        double squaredDeviations = 0;
        for (Entry entry : entries.values()) {
            if (entry.window.hasVolume(config.getRequestVolume())) {
                double deviation = entry.window.successRate() - mean;
                squaredDeviations += deviation * deviation;
            }
        }
        double threshold = mean - Math.sqrt(squaredDeviations / hosts) * (config.getStdevFactor() / 1000.0);
        for (Entry entry : entries.values()) {
            if (remaining == 0) break;
            if (!entry.ejected
                    && entry.window.hasVolume(config.getRequestVolume())
                    && entry.window.successRate() < threshold
                    && enforce(config.getEnforcementPercentage())) {
                eject(entry, now);
                remaining--;
            }
        }
        return remaining;
    }

    private int failurePercentage(long now, int remaining) {
        XdsOutlierPolicy.FailurePercentage config = policy.getFailurePercentage();
        if (config == null || remaining == 0) return remaining;
        int hosts = 0;
        for (Entry entry : entries.values()) if (entry.window.hasVolume(config.getRequestVolume())) hosts++;
        if (hosts < config.getMinimumHosts()) return remaining;
        for (Entry entry : entries.values()) {
            if (remaining == 0) break;
            if (!entry.ejected
                    && entry.window.hasVolume(config.getRequestVolume())
                    && entry.window.failurePercentage() > config.getThreshold()
                    && enforce(config.getEnforcementPercentage())) {
                eject(entry, now);
                remaining--;
            }
        }
        return remaining;
    }

    private boolean enforce(int percentage) {
        int sample = randomPercent.getAsInt();
        if (sample < 0 || sample >= 100) throw new IllegalArgumentException("randomPercent must return [0, 100)");
        return sample < percentage;
    }

    private static void eject(Entry entry, long now) {
        entry.ejected = true;
        entry.ejectionNanos = now;
        if (entry.multiplier < Long.MAX_VALUE) entry.multiplier++;
    }

    private long ejectionDuration(long multiplier) {
        long base = policy.getBaseEjectionTimeNanos();
        long multiplied = base != 0 && multiplier > Long.MAX_VALUE / base ? Long.MAX_VALUE : base * multiplier;
        return Math.min(multiplied, Math.max(base, policy.getMaxEjectionTimeNanos()));
    }

    private static long elapsed(long now, long then) {
        return Math.max(0, now - then);
    }

    /** Immutable, bounded by unique currently configured EDS addresses; no retired statistics. */
    public synchronized List<Snapshot> snapshot() {
        List<Snapshot> result = new ArrayList<>(entries.size());
        for (Entry entry : entries.values()) result.add(new Snapshot(key, entry));
        return Collections.unmodifiableList(result);
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        timerStarted = false;
        for (Entry entry : entries.values()) entry.retire();
        entries.clear();
    }

    public final class AttemptPermit implements AutoCloseable {
        private final Entry entry;
        private final long counterEpoch;
        private final AtomicBoolean completed = new AtomicBoolean();

        private AttemptPermit(Entry entry) {
            this.entry = entry;
            counterEpoch = entry == null ? 0 : entry.counterEpoch;
        }

        /** First terminal outcome wins. No lookup by address: an old callback cannot count a new entry. */
        public void recordOutcome(boolean successful) {
            if (!completed.compareAndSet(false, true) || entry == null) return;
            synchronized (XdsOutlierDetector.this) {
                if (closed
                        || !entry.live
                        || !policy.isEnabled()
                        || entry.counterEpoch != counterEpoch
                        || !entry.isCurrent()) return;
                if (successful) {
                    if (entry.active.successes < Long.MAX_VALUE) entry.active.successes++;
                } else {
                    if (entry.active.failures < Long.MAX_VALUE) entry.active.failures++;
                }
            }
        }

        /** Abandon accounting without manufacturing an outcome (not a transport CANCELLED status). */
        @Override
        public void close() {
            completed.compareAndSet(false, true);
        }
    }

    private static final class Bucket {
        long successes;
        long failures;

        void clear() {
            successes = 0;
            failures = 0;
        }

        boolean hasVolume(long minimum) {
            // Even request_volume=0 cannot make an idle endpoint's undefined rate a sample.
            return (successes != 0 || failures != 0) && (double) successes + failures >= minimum;
        }

        double successRate() {
            return successes / ((double) successes + failures);
        }

        double failurePercentage() {
            return (100.0 * failures) / ((double) successes + failures);
        }
    }

    private static final class Entry {
        final Address address;
        final long generation;
        final BooleanSupplier acceptedEpoch;
        Bucket active = new Bucket();
        Bucket window = new Bucket();
        long counterEpoch;
        boolean live = true;
        boolean ejected;
        long ejectionNanos;
        long multiplier;

        Entry(Address address, long generation, BooleanSupplier acceptedEpoch) {
            this.address = address;
            this.generation = generation;
            this.acceptedEpoch = acceptedEpoch;
        }

        boolean isCurrent() {
            return acceptedEpoch == null || acceptedEpoch.getAsBoolean();
        }

        void swap() {
            window.clear();
            Bucket previous = active;
            active = window;
            window = previous;
        }

        void resetCounters() {
            counterEpoch++;
            active.clear();
            window.clear();
        }

        void retire() {
            live = false;
            resetCounters();
            ejected = false;
            multiplier = 0;
        }
    }

    /** Parent-owned detector-map key; never share an instance across targets, clusters or priorities. */
    public static final class Key {
        private final String target;
        private final String cluster;
        private final long priority;

        public Key(String target, String cluster, long priority) {
            this.target = Objects.requireNonNull(target, "target");
            this.cluster = Objects.requireNonNull(cluster, "cluster");
            if (priority < 0 || priority > 0xffff_ffffL) throw new IllegalArgumentException("priority must be uint32");
            this.priority = priority;
        }

        public String getTarget() {
            return target;
        }

        public String getCluster() {
            return cluster;
        }

        public long getPriority() {
            return priority;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Key)) return false;
            Key value = (Key) other;
            return target.equals(value.target) && cluster.equals(value.cluster) && priority == value.priority;
        }

        @Override
        public int hashCode() {
            return Objects.hash(target, cluster, priority);
        }
    }

    /** A single logical socket address, with no DNS resolution or invoker/security/policy attributes. */
    public static final class Address {
        private final String host;
        private final int port;

        public Address(String host, int port) {
            Objects.requireNonNull(host, "host");
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            if (host.isEmpty() || port < 0 || port > 65535) throw new IllegalArgumentException("invalid host/port");
            this.host = host;
            this.port = port;
        }

        public String getHost() {
            return host;
        }

        public int getPort() {
            return port;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Address)) return false;
            Address value = (Address) other;
            return host.equals(value.host) && port == value.port;
        }

        @Override
        public int hashCode() {
            return Objects.hash(host, port);
        }

        @Override
        public String toString() {
            return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
        }
    }

    public static final class Snapshot {
        private final Key key;
        private final Address address;
        private final long generation;
        private final boolean ejected;
        private final Long ejectionTimestampNanos;
        private final long ejectionMultiplier;
        private final long activeSuccesses;
        private final long activeFailures;
        private final long windowSuccesses;
        private final long windowFailures;

        private Snapshot(Key key, Entry entry) {
            this.key = key;
            address = entry.address;
            generation = entry.generation;
            ejected = entry.ejected;
            ejectionTimestampNanos = entry.ejected ? entry.ejectionNanos : null;
            ejectionMultiplier = entry.multiplier;
            activeSuccesses = entry.active.successes;
            activeFailures = entry.active.failures;
            windowSuccesses = entry.window.successes;
            windowFailures = entry.window.failures;
        }

        public Key getKey() {
            return key;
        }

        public Address getAddress() {
            return address;
        }

        public long getGeneration() {
            return generation;
        }

        public boolean isEjected() {
            return ejected;
        }

        public Long getEjectionTimestampNanos() {
            return ejectionTimestampNanos;
        }

        public long getEjectionMultiplier() {
            return ejectionMultiplier;
        }

        public long getActiveSuccesses() {
            return activeSuccesses;
        }

        public long getActiveFailures() {
            return activeFailures;
        }

        public long getWindowSuccesses() {
            return windowSuccesses;
        }

        public long getWindowFailures() {
            return windowFailures;
        }
    }
}

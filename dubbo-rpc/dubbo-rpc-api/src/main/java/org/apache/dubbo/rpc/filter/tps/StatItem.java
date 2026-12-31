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
package org.apache.dubbo.rpc.filter.tps;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Judge whether a particular invocation of service provider method should be allowed within a configured time interval.
 * As a state it contain name of key ( e.g. method), last invocation time, interval and rate count.
 */
class StatItem {

    private final String name;

    private final long interval;

    private final int rate;

    /**
     * Window start and remaining tokens as one immutable state, swapped with
     * CAS. Keeping them in two separate atomics let every thread that raced
     * past an expired window refill the token bucket on its own
     * ({@code token.set(rate)}), so far more than {@code rate} calls could be
     * allowed in a single window under concurrency.
     */
    private final AtomicReference<State> state;

    StatItem(String name, int rate, long interval) {
        this.name = name;
        this.rate = rate;
        this.interval = interval;
        this.state = new AtomicReference<>(new State(System.currentTimeMillis(), rate));
    }

    public boolean isAllowable() {
        if (rate <= 0) {
            return false;
        }
        while (true) {
            State current = state.get();
            long now = System.currentTimeMillis();
            if (now > current.lastResetTime + interval) {
                // Exactly one racing thread wins the reset and consumes the
                // first token of the new window; the others retry against the
                // fresh state instead of refilling the bucket again.
                if (state.compareAndSet(current, new State(now, rate - 1))) {
                    return true;
                }
            } else if (current.token <= 0) {
                return false;
            } else if (state.compareAndSet(current, new State(current.lastResetTime, current.token - 1))) {
                return true;
            }
        }
    }

    public long getInterval() {
        return interval;
    }

    public int getRate() {
        return rate;
    }

    long getLastResetTime() {
        return state.get().lastResetTime;
    }

    int getToken() {
        return state.get().token;
    }

    private static final class State {
        private final long lastResetTime;
        private final int token;

        private State(long lastResetTime, int token) {
            this.lastResetTime = lastResetTime;
            this.token = token;
        }
    }

    @Override
    public String toString() {
        return "StatItem " + "[name=" + name + ", " + "rate = " + rate + ", " + "interval = " + interval + ']';
    }
}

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
package org.apache.dubbo.common.profiler;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.logger.Logger;
import org.apache.dubbo.common.logger.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps a bounded, opt-in history of locally observed client timeouts per framework.
 *
 * @date 2026/11/29
 */
public final class ClientTimeoutHistory {

    static final int CAPACITY = 128;
    private static final Logger LOGGER = LoggerFactory.getLogger(ClientTimeoutHistory.class);
    private static final int MAX_TEXT_LENGTH = 256;
    private final Deque<Map<String, Object>> samples = new ArrayDeque<>();
    private boolean enabled;

    public static void record(
            URL url, String protocol, String operation, String peer, int timeoutMillis, long startedAtMillis) {
        if (url == null) {
            return;
        }
        try {
            ClientTimeoutHistory history = url.getOrDefaultFrameworkModel().getBean(ClientTimeoutHistory.class);
            if (history != null) {
                history.add(protocol, operation, peer, timeoutMillis, startedAtMillis);
            }
        } catch (RuntimeException failure) {
            LOGGER.debug("Could not record RPC timeout", failure);
        }
    }

    public synchronized void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public synchronized void clear() {
        samples.clear();
    }

    public synchronized Map<String, Object> snapshot() {
        List<Map<String, Object>> recent = new ArrayList<>(samples);
        Collections.reverse(recent);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("enabled", enabled);
        snapshot.put("samples", recent);
        return snapshot;
    }

    private synchronized void add(
            String protocol, String operation, String peer, int timeoutMillis, long startedAtMillis) {
        if (!enabled) {
            return;
        }
        long observedAt = System.currentTimeMillis();
        Map<String, Object> sample = new LinkedHashMap<>();
        sample.put("protocol", bounded(protocol));
        sample.put("operation", bounded(operation));
        sample.put("peer", bounded(peer));
        sample.put("timeoutMillis", timeoutMillis);
        sample.put("observedAtMillis", observedAt);
        sample.put("elapsedMillis", Math.max(0L, observedAt - startedAtMillis));
        if (samples.size() == CAPACITY) {
            samples.removeFirst();
        }
        samples.addLast(Collections.unmodifiableMap(sample));
    }

    private static String bounded(String text) {
        return text == null || text.length() <= MAX_TEXT_LENGTH ? text : text.substring(0, MAX_TEXT_LENGTH);
    }
}

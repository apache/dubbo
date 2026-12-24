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
package org.apache.dubbo.common.utils;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LRUCacheTest {
    @Test
    void testNegativeCapacityLeavesCacheUnchanged() {
        LRUCache<String, Integer> cache = new LRUCache<>(2);
        cache.put("live", 1);

        assertThrows(IllegalArgumentException.class, () -> cache.setMaxCapacity(-1));

        assertThat(cache.getMaxCapacity(), equalTo(2));
        assertThat(cache.get("live"), equalTo(1));
    }

    @Test
    void testZeroCapacityClearsCache() {
        LRUCache<String, Integer> cache = new LRUCache<>(2);
        cache.put("live", 1);

        cache.setMaxCapacity(0);

        assertThat(cache.size(), equalTo(0));
    }

    @Test
    void testTrimWhenCapacityReduced() {
        LRUCache<String, Integer> cache = new LRUCache<>(5);

        cache.put("1", 1);
        cache.put("2", 2);
        cache.put("3", 3);
        cache.put("4", 4);
        cache.put("5", 5);

        assertThat(cache.size(), equalTo(5));

        // Reduce capacity and verify immediate trimming
        cache.setMaxCapacity(3);

        assertThat(cache.size(), equalTo(3));

        // Oldest entries should be evicted
        assertFalse(cache.containsKey("1"));
        assertFalse(cache.containsKey("2"));
    }
}

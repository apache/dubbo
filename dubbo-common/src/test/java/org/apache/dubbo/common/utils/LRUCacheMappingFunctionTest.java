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

import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class LRUCacheMappingFunctionTest {
    @Test
    void testLRUCacheRejectsNullMappingFunction() {
        assertRejectsNullMappingFunction(new LRUCache<>(2));
    }

    @Test
    void testLRU2CacheRejectsNullMappingFunction() {
        assertRejectsNullMappingFunction(new LRU2Cache<>(2));
    }

    private void assertRejectsNullMappingFunction(Map<String, Integer> cache) {
        // Insert each key twice so it also reaches the main cache in LRU2Cache.
        cache.put("first", 1);
        cache.put("first", 1);
        cache.put("second", 2);
        cache.put("second", 2);
        assertTrue(cache.containsKey("first"));

        assertThrows(NullPointerException.class, () -> cache.computeIfAbsent("missing", null));
        assertThrows(NullPointerException.class, () -> cache.computeIfAbsent("first", null));

        // Rejecting the function must not refresh the eldest entry.
        cache.put("third", 3);
        cache.put("third", 3);
        assertFalse(cache.containsKey("first"));
        assertTrue(cache.containsKey("second"));
        assertTrue(cache.containsKey("third"));

        // A valid hit must refresh access order without running the mapping function.
        Integer value = cache.computeIfAbsent("second", key -> fail("Unexpected computation on a hit"));
        assertEquals(Integer.valueOf(2), value);
        cache.put("fourth", 4);
        cache.put("fourth", 4);
        assertTrue(cache.containsKey("second"));
        assertFalse(cache.containsKey("third"));
        assertTrue(cache.containsKey("fourth"));
    }
}

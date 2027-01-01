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
package org.apache.dubbo.common.extension.support;

import org.apache.dubbo.rpc.model.ApplicationModel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ActivateComparatorTest {

    private ActivateComparator activateComparator;

    @BeforeEach
    public void setup() {
        activateComparator =
                new ActivateComparator(ApplicationModel.defaultModel().getExtensionDirector());
    }

    @Test
    void testActivateComparator() {
        Filter1 f1 = new Filter1();
        Filter2 f2 = new Filter2();
        Filter3 f3 = new Filter3();
        Filter4 f4 = new Filter4();
        List<Class<?>> filters = new ArrayList<>();
        filters.add(f1.getClass());
        filters.add(f2.getClass());
        filters.add(f3.getClass());
        filters.add(f4.getClass());

        Collections.sort(filters, activateComparator);

        Assertions.assertEquals(f4.getClass(), filters.get(0));
        Assertions.assertEquals(f3.getClass(), filters.get(1));
        Assertions.assertEquals(f2.getClass(), filters.get(2));
        Assertions.assertEquals(f1.getClass(), filters.get(3));
    }

    @Test
    void testCompareIsAntisymmetricForEqualOrderBeforeAfter() {
        // Filter2 declares before = "_1" and Filter3 declares after = "_4"; neither
        // constraint mentions the other, and both keep the default order. Comparing
        // them must still give opposite signs in the two directions, otherwise the
        // TreeMaps used to collect activated extensions cannot search or
        // de-duplicate by class reliably.
        List<Class<?>> filters = Arrays.asList(Filter1.class, Filter2.class, Filter3.class, Filter4.class);
        for (Class<?> left : filters) {
            for (Class<?> right : filters) {
                if (left == right) {
                    Assertions.assertEquals(0, activateComparator.compare(left, right));
                } else {
                    Assertions.assertEquals(
                            Integer.signum(activateComparator.compare(left, right)),
                            -Integer.signum(activateComparator.compare(right, left)),
                            left.getSimpleName() + " vs " + right.getSimpleName());
                    Assertions.assertNotEquals(0, activateComparator.compare(left, right));
                }
            }
        }
    }

    @Test
    void testTreeMapDeDuplicationForEqualOrderBeforeAfter() {
        List<Class<?>> filters = Arrays.asList(Filter1.class, Filter2.class, Filter3.class, Filter4.class);
        // Every insertion order, then re-put every class as a second module would
        // when DefaultFilterChainBuilder de-duplicates filters across modules.
        for (int shift = 0; shift < filters.size(); shift++) {
            Map<Class<?>, Class<?>> map = new TreeMap<>(activateComparator);
            for (int i = 0; i < filters.size(); i++) {
                Class<?> filter = filters.get((i + shift) % filters.size());
                map.putIfAbsent(filter, filter);
            }
            for (Class<?> filter : filters) {
                map.putIfAbsent(filter, filter);
            }
            Assertions.assertEquals(filters.size(), map.size(), "shift=" + shift + ", map=" + map.keySet());
            for (Class<?> filter : filters) {
                Assertions.assertTrue(map.containsKey(filter), "shift=" + shift + ", missing " + filter);
            }
        }
    }

    @Test
    void testFilterOrder() {
        Order0Filter1 order0Filter1 = new Order0Filter1();
        Order0Filter2 order0Filter2 = new Order0Filter2();

        List<Class<?>> filters = null;

        {
            filters = new ArrayList<>();
            filters.add(order0Filter1.getClass());
            filters.add(order0Filter2.getClass());
            filters.sort(activateComparator);
            Assertions.assertEquals(order0Filter1.getClass(), filters.get(0));
            Assertions.assertEquals(order0Filter2.getClass(), filters.get(1));
        }

        {
            filters = new ArrayList<>();
            filters.add(order0Filter2.getClass());
            filters.add(order0Filter1.getClass());
            filters.sort(activateComparator);
            Assertions.assertEquals(order0Filter1.getClass(), filters.get(0));
            Assertions.assertEquals(order0Filter2.getClass(), filters.get(1));
        }
    }
}

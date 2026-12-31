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

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class WrapperComparatorTest {

    @Test
    void testEqualOrderClassesCompareAntisymmetrically() {
        // Order0Filter1 and Order0Filter2 both declare the default order (0).
        int forward = WrapperComparator.COMPARATOR.compare(Order0Filter1.class, Order0Filter2.class);
        int backward = WrapperComparator.COMPARATOR.compare(Order0Filter2.class, Order0Filter1.class);
        Assertions.assertTrue(forward < 0, "expected Order0Filter1 to sort before Order0Filter2");
        Assertions.assertTrue(backward > 0, "comparison must be antisymmetric: compare(b, a) == -compare(a, b)");
    }

    @Test
    void testEqualOrderSortIsDeterministicRegardlessOfInputOrder() {
        List<Class<?>> first = new ArrayList<>();
        first.add(Order0Filter2.class);
        first.add(Order0Filter1.class);
        first.sort(WrapperComparator.COMPARATOR);

        List<Class<?>> second = new ArrayList<>();
        second.add(Order0Filter1.class);
        second.add(Order0Filter2.class);
        second.sort(WrapperComparator.COMPARATOR);

        Assertions.assertEquals(first, second);
        Assertions.assertEquals(Order0Filter1.class, first.get(0));
        Assertions.assertEquals(Order0Filter2.class, first.get(1));
    }
}

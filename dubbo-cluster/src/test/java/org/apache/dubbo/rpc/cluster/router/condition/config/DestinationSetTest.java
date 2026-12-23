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
package org.apache.dubbo.rpc.cluster.router.condition.config;

import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.cluster.router.condition.config.model.DestinationSet;
import org.apache.dubbo.rpc.cluster.router.state.BitList;

import java.util.Collections;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DestinationSetTest {

    @Test
    void testRandDestinationFollowsWeight() {
        assertEquals(5000, countSecondDestination(1, 1), 500);
        assertEquals(1000, countSecondDestination(9, 1), 300);
        assertEquals(0, countSecondDestination(100, 0));
        assertEquals(10000, countSecondDestination(0, 100));
    }

    @SuppressWarnings("unchecked")
    private int countSecondDestination(int firstWeight, int secondWeight) {
        BitList<Invoker<Object>> first = new BitList<>(Collections.singletonList(Mockito.mock(Invoker.class)));
        BitList<Invoker<Object>> second = new BitList<>(Collections.singletonList(Mockito.mock(Invoker.class)));
        DestinationSet<Object> destinations = new DestinationSet<>();
        destinations.addDestination(firstWeight, first);
        destinations.addDestination(secondWeight, second);

        int count = 0;
        for (int i = 0; i < 10000; i++) {
            if (destinations.randDestination() == second) {
                count++;
            }
        }
        return count;
    }
}

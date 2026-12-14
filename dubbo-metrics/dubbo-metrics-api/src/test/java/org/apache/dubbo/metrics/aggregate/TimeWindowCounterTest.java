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
package org.apache.dubbo.metrics.aggregate;

import java.lang.reflect.Field;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TimeWindowCounterTest {

    @Test
    void test() {
        TimeWindowCounter counter = new TimeWindowCounter(10, 1);
        counter.increment();
        Assertions.assertEquals(1, counter.get());
        counter.decrement();
        Assertions.assertEquals(0, counter.get());
        counter.increment();
        counter.increment();
        Assertions.assertEquals(2, counter.get());
        Assertions.assertTrue(counter.bucketLivedSeconds() <= 1);
    }

    @Test
    void testRolloverIsolatesOldWriters() throws Exception {
        SlidingWindow<LongAdder> window = slidingWindow(new TimeWindowCounter(1, 1));
        Pane<LongAdder> oldPane = window.currentPane(0);
        oldPane.getValue().add(7);

        Pane<LongAdder> newPane = window.currentPane(1000);
        assertNotSame(oldPane, newPane);
        assertNotSame(oldPane.getValue(), newPane.getValue());
        assertEquals(0, oldPane.getStartInMs());
        assertEquals(7, oldPane.getValue().sum());
        assertEquals(1000, newPane.getStartInMs());
        assertEquals(2000, newPane.getEndInMs());
        assertEquals(0, newPane.getValue().sum());
        oldPane.getValue().increment();
        assertEquals(8, oldPane.getValue().sum());
        assertEquals(0, newPane.getValue().sum());
        newPane.getValue().add(5);
        newPane.getValue().add(-2);
        assertSame(newPane, window.currentPane(1000));
        assertSame(newPane.getValue(), window.getPaneValue(1000));
        assertEquals(3, newPane.getValue().sum());
    }

    @Test
    void testPublishedPaneAcceptsWritesBeforeUnlock() throws Exception {
        SlidingWindow<LongAdder> window = slidingWindow(new TimeWindowCounter(1, 1));
        window.currentPane(0);
        ReentrantLock updateLock = (ReentrantLock) field(SlidingWindow.class, window, "updateLock");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        updateLock.lock();
        try {
            // Retain an outer hold so a second writer observes the published pane before unlock.
            Pane<LongAdder> publishedPane = window.currentPane(1000);
            Future<Pane<LongAdder>> writer = executor.submit(() -> {
                Pane<LongAdder> pane = window.currentPane(1000);
                pane.getValue().increment();
                return pane;
            });
            assertSame(publishedPane, writer.get(5, TimeUnit.SECONDS));
            assertEquals(1, publishedPane.getValue().sum());
            publishedPane.getValue().increment();
            assertEquals(2, window.getPaneValue(1000).sum());
        } finally {
            updateLock.unlock();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
        assertEquals(2, window.getPaneValue(1000).sum());
    }

    @Test
    void testExpirationAndLateTimestamps() throws Exception {
        SlidingWindow<LongAdder> window = slidingWindow(new TimeWindowCounter(2, 2));
        window.currentPane(0).getValue().add(2);
        window.currentPane(1000).getValue().add(3);
        Pane<LongAdder> current = window.currentPane(2000);
        current.getValue().add(5);
        assertEquals(8, window.values(2001).stream().mapToLong(LongAdder::sum).sum());
        assertNull(window.getPaneValue(0));

        Pane<LongAdder> late = window.currentPane(0);
        late.getValue().increment();
        assertNotSame(current, late);
        assertEquals(0, late.getStartInMs());
        assertSame(current, window.currentPane(2000));
        assertEquals(5, current.getValue().sum());
        assertTrue(window.values(5001).isEmpty());
        assertNull(window.currentPane(-1));
    }

    @Test
    void testIncrementAndDecrementSteps() {
        TimeWindowCounter counter = new TimeWindowCounter(1, 60);
        counter.increment(5L);
        counter.decrement(2L);
        assertEquals(3, counter.get());
    }

    @SuppressWarnings("unchecked")
    private static SlidingWindow<LongAdder> slidingWindow(TimeWindowCounter counter) throws Exception {
        return (SlidingWindow<LongAdder>) field(TimeWindowCounter.class, counter, "slidingWindow");
    }

    private static Object field(Class<?> owner, Object instance, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }
}

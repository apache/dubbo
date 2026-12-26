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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SlidingWindowTest {

    static final int paneCount = 10;

    static final long intervalInMs = 2000;

    TestSlidingWindow window;

    @BeforeEach
    void setup() {
        window = new TestSlidingWindow(paneCount, intervalInMs);
    }

    @RepeatedTest(1000)
    void testCurrentPane() {
        assertNull(window.currentPane(/* invalid time*/ -1L));
        long timeInMs = System.currentTimeMillis();
        Pane<LongAdder> currentPane = window.currentPane(timeInMs);
        assertNotNull(currentPane);
        // reuse test
        assertEquals(currentPane, window.currentPane(timeInMs + window.getPaneIntervalInMs() * paneCount));
    }

    @Test
    void testGetPaneData() {
        assertNull(window.getPaneValue(/* invalid time*/ -1L));
        long time = System.currentTimeMillis();
        window.currentPane(time);
        assertNotNull(window.getPaneValue(time));
        assertNull(window.getPaneValue(time + window.getPaneIntervalInMs()));
    }

    @Test
    void testNewEmptyValue() {
        assertEquals(0L, window.newEmptyValue(System.currentTimeMillis()).sum());
    }

    @Test
    void testResetPaneTo() {
        Pane<LongAdder> currentPane = window.currentPane();
        currentPane.getValue().add(2);
        currentPane.getValue().add(1);
        assertEquals(3, currentPane.getValue().sum());
        window.resetPaneTo(currentPane, System.currentTimeMillis());
        assertEquals(0, currentPane.getValue().sum());
        currentPane.getValue().add(1);
        assertEquals(1, currentPane.getValue().sum());
    }

    @Test
    void testCalculatePaneStart() {
        long time = System.currentTimeMillis();
        assertTrue(window.calculatePaneStart(time) <= time);
        assertTrue(time < window.calculatePaneStart(time) + window.getPaneIntervalInMs());
    }

    @Test
    void testIsPaneDeprecated() {
        Pane<LongAdder> currentPane = window.currentPane();
        currentPane.setStartInMs(1000000L);
        assertTrue(window.isPaneDeprecated(currentPane));
    }

    @Test
    void testList() {
        window.currentPane();
        assertTrue(0 < window.list().size());
    }

    @Test
    void testValues() {
        window.currentPane().getValue().add(10);
        long sum = 0;
        for (LongAdder value : window.values()) {
            sum += value.sum();
        }
        assertEquals(10, sum);
    }

    @Test
    void testGetIntervalInMs() {
        assertEquals(intervalInMs, window.getIntervalInMs());
    }

    @Test
    void testGetPaneIntervalInMs() {
        assertEquals(intervalInMs / paneCount, window.getPaneIntervalInMs());
    }

    @ParameterizedTest
    @CsvSource({"false, 1000", "false, 2000", "true, 1000", "true, 2000"})
    void testRecheckExpiredPaneAfterAcquiringLock(boolean replacePane, long advancedTime) throws Exception {
        TestSlidingWindow window = new TestSlidingWindow(1, 1000, replacePane);
        PausingPane oldPane = new PausingPane(1);
        window.referenceArray.set(0, oldPane);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Pane<LongAdder>> delayedWriter = executor.submit(() -> {
                oldPane.pauseBeforeUpdateLock();
                Pane<LongAdder> pane = window.currentPane(1000);
                pane.getValue().increment();
                return pane;
            });
            await(oldPane.expiredReads);
            Pane<LongAdder> advancedPane = window.currentPane(advancedTime);
            advancedPane.getValue().increment();
            oldPane.resume.countDown();
            Pane<LongAdder> delayedPane = delayedWriter.get(5, TimeUnit.SECONDS);

            assertSame(advancedPane, window.referenceArray.get(0));
            assertEquals(advancedTime, advancedPane.getStartInMs());
            assertEquals(1, window.resets.get());
            if (advancedTime == 1000) {
                assertSame(advancedPane, delayedPane);
                assertEquals(2, advancedPane.getValue().sum());
            } else {
                assertEquals(1000, delayedPane.getStartInMs());
                assertEquals(1, delayedPane.getValue().sum());
                assertEquals(1, advancedPane.getValue().sum());
            }
        } finally {
            oldPane.resume.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void testConcurrentRolloverCreatesOneReplacement() throws Exception {
        int writers = 8;
        TestSlidingWindow window = new TestSlidingWindow(1, 1000, true);
        PausingPane oldPane = new PausingPane(writers);
        window.referenceArray.set(0, oldPane);
        ExecutorService executor = Executors.newFixedThreadPool(writers);
        List<Future<Pane<LongAdder>>> results = new ArrayList<>();
        try {
            for (int i = 0; i < writers; i++) {
                results.add(executor.submit(() -> {
                    oldPane.pauseBeforeUpdateLock();
                    Pane<LongAdder> pane = window.currentPane(1000);
                    pane.getValue().increment();
                    return pane;
                }));
            }
            // All writers have observed the expired generation before any can take the lock.
            await(oldPane.expiredReads);
            oldPane.resume.countDown();
            Pane<LongAdder> publishedPane = results.get(0).get(5, TimeUnit.SECONDS);
            for (Future<Pane<LongAdder>> result : results) {
                assertSame(publishedPane, result.get(5, TimeUnit.SECONDS));
            }
            assertSame(publishedPane, window.referenceArray.get(0));
            assertEquals(writers, publishedPane.getValue().sum());
            assertEquals(1, window.resets.get());
            assertEquals(1, window.valuesCreated.get());
        } finally {
            oldPane.resume.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void testConcurrentInitialPaneCreation() throws Exception {
        int writers = 8;
        CountDownLatch candidatesCreated = new CountDownLatch(writers);
        TestSlidingWindow window = new TestSlidingWindow(1, 1000, true) {
            @Override
            public LongAdder newEmptyValue(long timeMillis) {
                LongAdder value = super.newEmptyValue(timeMillis);
                candidatesCreated.countDown();
                // Force every writer to create its candidate before the first null-slot CAS.
                await(candidatesCreated);
                return value;
            }
        };
        ExecutorService executor = Executors.newFixedThreadPool(writers);
        List<Future<Pane<LongAdder>>> results = new ArrayList<>();
        try {
            for (int i = 0; i < writers; i++) {
                results.add(executor.submit(() -> {
                    Pane<LongAdder> pane = window.currentPane(1000);
                    pane.getValue().increment();
                    return pane;
                }));
            }
            Pane<LongAdder> publishedPane = results.get(0).get(5, TimeUnit.SECONDS);
            for (Future<Pane<LongAdder>> result : results) {
                assertSame(publishedPane, result.get(5, TimeUnit.SECONDS));
            }
            assertSame(publishedPane, window.referenceArray.get(0));
            assertEquals(writers, publishedPane.getValue().sum());
            assertEquals(writers, window.valuesCreated.get());
            assertEquals(0, window.resets.get());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "Timed out waiting for a controlled window transition");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static class PausingPane extends Pane<LongAdder> {
        private final CountDownLatch expiredReads;
        private final CountDownLatch resume = new CountDownLatch(1);
        private final ThreadLocal<Integer> reads = new ThreadLocal<>();

        PausingPane(int writers) {
            super(1000, 0, new LongAdder());
            expiredReads = new CountDownLatch(writers);
        }

        void pauseBeforeUpdateLock() {
            reads.set(0);
        }

        @Override
        public long getStartInMs() {
            long start = super.getStartInMs();
            Integer count = reads.get();
            if (count != null) {
                reads.set(count + 1);
                // The second read is the expired-pane comparison, immediately before tryLock.
                if (count == 1) {
                    expiredReads.countDown();
                    await(resume);
                }
            }
            return start;
        }
    }

    private static class TestSlidingWindow extends SlidingWindow<LongAdder> {

        private final boolean replacePane;
        private final AtomicInteger resets = new AtomicInteger();
        private final AtomicInteger valuesCreated = new AtomicInteger();

        public TestSlidingWindow(int paneCount, long intervalInMs) {
            this(paneCount, intervalInMs, false);
        }

        TestSlidingWindow(int paneCount, long intervalInMs, boolean replacePane) {
            super(paneCount, intervalInMs);
            this.replacePane = replacePane;
        }

        @Override
        public LongAdder newEmptyValue(long timeMillis) {
            valuesCreated.incrementAndGet();
            return new LongAdder();
        }

        @Override
        protected Pane<LongAdder> resetPaneTo(Pane<LongAdder> pane, long startInMs) {
            resets.incrementAndGet();
            if (replacePane) {
                return new Pane<>(paneIntervalInMs, startInMs, newEmptyValue(startInMs));
            }
            pane.setStartInMs(startInMs);
            pane.getValue().reset();
            return pane;
        }
    }
}

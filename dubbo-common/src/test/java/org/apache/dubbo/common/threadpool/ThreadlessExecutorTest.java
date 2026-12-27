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
package org.apache.dubbo.common.threadpool;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class ThreadlessExecutorTest {
    private static final ThreadlessExecutor executor;

    static {
        executor = new ThreadlessExecutor();
    }

    @Test
    void test() throws InterruptedException {
        for (int i = 0; i < 10; i++) {
            executor.execute(() -> {
                throw new RuntimeException("test");
            });
        }

        executor.waitAndDrain(123);

        AtomicBoolean invoked = new AtomicBoolean(false);
        executor.execute(() -> {
            invoked.set(true);
        });

        executor.waitAndDrain(123);
        Assertions.assertTrue(invoked.get());

        executor.shutdown();
    }

    @Test
    void shutdownRunsAcceptedTaskBeforeHookAndRejectsConcurrentSubmission() throws InterruptedException {
        ThreadlessExecutor executor = new ThreadlessExecutor();
        List<String> events = new CopyOnWriteArrayList<>();
        CountDownLatch acceptedStarted = new CountDownLatch(1);
        CountDownLatch allowAcceptedFinish = new CountDownLatch(1);
        AtomicInteger rejectedTaskRuns = new AtomicInteger();
        AtomicInteger hookRuns = new AtomicInteger();

        executor.addShutdownHook(() -> {
            hookRuns.incrementAndGet();
            events.add("hook");
        });
        executor.execute(() -> {
            events.add("accepted-start");
            acceptedStarted.countDown();
            try {
                allowAcceptedFinish.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            events.add("accepted-end");
        });

        Thread shutdownThread = new Thread(executor::shutdownNow);
        shutdownThread.start();
        boolean taskStarted = acceptedStarted.await(5, TimeUnit.SECONDS);
        try {
            Assertions.assertTrue(taskStarted);
            Assertions.assertThrows(
                    RejectedExecutionException.class, () -> executor.execute(rejectedTaskRuns::incrementAndGet));
            Assertions.assertEquals(0, rejectedTaskRuns.get());
            Assertions.assertEquals(0, hookRuns.get());
        } finally {
            allowAcceptedFinish.countDown();
        }

        shutdownThread.join(TimeUnit.SECONDS.toMillis(5));
        Assertions.assertFalse(shutdownThread.isAlive());
        Assertions.assertEquals(Arrays.asList("accepted-start", "accepted-end", "hook"), events);
        Assertions.assertEquals(1, hookRuns.get());

        executor.shutdownNow();
        Assertions.assertEquals(1, hookRuns.get());
    }
}

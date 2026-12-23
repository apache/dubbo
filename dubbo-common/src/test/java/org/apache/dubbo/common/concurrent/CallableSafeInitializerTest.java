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
package org.apache.dubbo.common.concurrent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * @date 2026-12-21
 */
class CallableSafeInitializerTest {

    private static <T> T getWithTimeout(CallableSafeInitializer<T> initializer) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "callable-safe-initializer-test");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<T> future = executor.submit(initializer::get);
            return future.get(10, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            Assertions.fail("get() did not return within 10 seconds, it is stuck spinning");
            return null;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception) {
                throw (Exception) e.getCause();
            }
            throw e;
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void testGetRetriesAfterInitializeFailure() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        CallableSafeInitializer<String> initializer = new CallableSafeInitializer<>(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("first attempt fails");
            }
            return "initialized";
        });

        Assertions.assertThrows(RuntimeException.class, initializer::get);
        // A later get() must retry initialization instead of spinning forever.
        Assertions.assertEquals("initialized", getWithTimeout(initializer));
        Assertions.assertEquals(2, attempts.get());
        // Once initialized, the same value is returned without re-initializing.
        Assertions.assertEquals("initialized", initializer.get());
        Assertions.assertEquals(2, attempts.get());
    }

    @Test
    void testGetAfterInitializeReturnsNull() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        CallableSafeInitializer<String> initializer =
                new CallableSafeInitializer<>(() -> attempts.incrementAndGet() == 1 ? null : "initialized");

        Assertions.assertThrows(IllegalStateException.class, () -> getWithTimeout(initializer));
        Assertions.assertEquals("initialized", getWithTimeout(initializer));
        Assertions.assertEquals(2, attempts.get());
    }

    @Test
    void testConcurrentGetAfterFailure() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        CallableSafeInitializer<String> initializer = new CallableSafeInitializer<>(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("first attempt fails");
            }
            return "initialized";
        });
        Assertions.assertThrows(RuntimeException.class, initializer::get);

        ExecutorService executor = Executors.newFixedThreadPool(8, runnable -> {
            Thread thread = new Thread(runnable, "callable-safe-initializer-test");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                futures.add(executor.submit((Callable<String>) initializer::get));
            }
            for (Future<String> future : futures) {
                Assertions.assertEquals("initialized", future.get(10, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }
        Assertions.assertEquals(2, attempts.get());
    }

    @Test
    void testConcurrentGetInitializesOnlyOnce() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        CallableSafeInitializer<String> initializer = new CallableSafeInitializer<>(() -> {
            attempts.incrementAndGet();
            Thread.sleep(50);
            return "initialized";
        });

        ExecutorService executor = Executors.newFixedThreadPool(8, runnable -> {
            Thread thread = new Thread(runnable, "callable-safe-initializer-test");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                futures.add(executor.submit((Callable<String>) initializer::get));
            }
            for (Future<String> future : futures) {
                Assertions.assertEquals("initialized", future.get(10, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }
        Assertions.assertEquals(1, attempts.get());
    }

    @Test
    void testRemoveAllowsReinitialize() {
        AtomicInteger attempts = new AtomicInteger();
        CallableSafeInitializer<String> initializer =
                new CallableSafeInitializer<>(() -> "value-" + attempts.incrementAndGet());

        Assertions.assertEquals("value-1", initializer.get());
        Assertions.assertEquals("value-1", initializer.remove());
        Assertions.assertEquals("value-2", initializer.get());
        Assertions.assertEquals(2, attempts.get());
    }
}

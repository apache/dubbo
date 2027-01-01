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

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryLimitedLinkedBlockingQueueTest {
    private static final Logger logger = LoggerFactory.getLogger(MemoryLimitedLinkedBlockingQueueTest.class);

    @Test
    void test() {
        final Instrumentation instrumentation = instrumentation();
        MemoryLimitedLinkedBlockingQueue<Runnable> queue = new MemoryLimitedLinkedBlockingQueue<>(1, instrumentation);
        // an object needs more than 1 byte of space, so it will fail here
        assertThat(queue.offer(() -> logger.info("add fail")), is(false));

        // will success
        queue.setMemoryLimit(Integer.MAX_VALUE);
        assertThat(queue.offer(() -> logger.info("add success")), is(true));
    }

    @Test
    void testDrainToReleasesMemory() {
        final Instrumentation instrumentation = instrumentation();
        Object first = new Object();
        Object second = new Object();
        long objectSize = instrumentation.getObjectSize(first);
        MemoryLimitedLinkedBlockingQueue<Object> queue =
                new MemoryLimitedLinkedBlockingQueue<>(objectSize * 3 + 1, instrumentation);
        assertTrue(queue.offer(first));
        assertTrue(queue.offer(second));
        assertEquals(objectSize * 2, queue.getCurrentMemory());

        assertEquals(0, queue.drainTo(new ArrayList<>(), 0));
        assertThrows(NullPointerException.class, () -> queue.drainTo(null));
        assertThrows(IllegalArgumentException.class, () -> queue.drainTo(queue));

        List<Object> drained = new ArrayList<>();
        assertEquals(1, queue.drainTo(drained, 1));
        assertEquals(Collections.singletonList(first), drained);
        assertEquals(objectSize, queue.getCurrentMemory());

        List<Object> remaining = new ArrayList<>();
        assertEquals(1, queue.drainTo(remaining));
        assertEquals(Collections.singletonList(second), remaining);
        assertEquals(0, queue.getCurrentMemory());
        assertTrue(queue.offer(new Object()));
    }

    @Test
    void testDrainToDuplicateIntoSetReleasesMemory() {
        final Instrumentation instrumentation = instrumentation();
        Object element = new Object();
        long objectSize = instrumentation.getObjectSize(element);
        MemoryLimitedLinkedBlockingQueue<Object> queue =
                new MemoryLimitedLinkedBlockingQueue<>(objectSize * 3 + 1, instrumentation);
        assertTrue(queue.offer(element));
        assertTrue(queue.offer(element));
        Set<Object> target = new HashSet<>();

        assertEquals(2, queue.drainTo(target));
        assertEquals(Collections.singleton(element), target);
        assertEquals(0, queue.getCurrentMemory());
        assertTrue(queue.isEmpty());
        assertTrue(queue.offer(new Object()));
    }

    @Test
    void testSetMemoryLimitWakesBlockedProducer() throws InterruptedException {
        final Instrumentation instrumentation = instrumentation();
        Object value = new Object();
        long objectSize = instrumentation.getObjectSize(value);
        MemoryLimitedLinkedBlockingQueue<Object> queue = new MemoryLimitedLinkedBlockingQueue<>(1, instrumentation);
        Thread producer = new Thread(
                () -> {
                    try {
                        queue.put(value);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                },
                "memory-limited-producer");
        producer.setDaemon(true);
        producer.start();
        try {
            await().atMost(5, TimeUnit.SECONDS).until(() -> producer.getState() == Thread.State.WAITING);
            queue.setMemoryLimit(objectSize * 2);
            await().atMost(5, TimeUnit.SECONDS).until(() -> !producer.isAlive());
            assertEquals(objectSize, queue.getCurrentMemory());
            assertSame(value, queue.poll());
            assertEquals(0, queue.getCurrentMemory());
        } finally {
            producer.interrupt();
        }
    }

    @Test
    void testTimedOfferAccountsForMemory() throws InterruptedException {
        final Instrumentation instrumentation = instrumentation();
        Object first = new Object();
        long objectSize = instrumentation.getObjectSize(first);
        MemoryLimitedLinkedBlockingQueue<Object> queue =
                new MemoryLimitedLinkedBlockingQueue<>(objectSize + 1, instrumentation);

        assertTrue(queue.offer(first, 1, TimeUnit.SECONDS));
        assertEquals(objectSize, queue.getCurrentMemory());
        assertFalse(queue.offer(new Object(), 10, TimeUnit.MILLISECONDS));
        assertEquals(objectSize, queue.getCurrentMemory());
        assertSame(first, queue.poll());
        assertEquals(0, queue.getCurrentMemory());
        assertTrue(queue.offer(new Object(), 1, TimeUnit.SECONDS));
    }

    @Test
    void testPutReleasesMemoryWhenInterrupted() {
        MemoryLimitedLinkedBlockingQueue<Object> queue =
                new MemoryLimitedLinkedBlockingQueue<>(1024, interruptingInstrumentation());
        try {
            assertThrows(InterruptedException.class, () -> queue.put(new Object()));
            assertEquals(0, queue.getCurrentMemory());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void testTimedOfferReleasesMemoryWhenInterrupted() {
        MemoryLimitedLinkedBlockingQueue<Object> queue =
                new MemoryLimitedLinkedBlockingQueue<>(1024, interruptingInstrumentation());
        try {
            assertThrows(InterruptedException.class, () -> queue.offer(new Object(), 1, TimeUnit.SECONDS));
            assertEquals(0, queue.getCurrentMemory());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void testIteratorRemoveReleasesMemory() {
        final Instrumentation instrumentation = instrumentation();
        Object first = new Object();
        Object second = new Object();
        long objectSize = instrumentation.getObjectSize(first);
        MemoryLimitedLinkedBlockingQueue<Object> queue =
                new MemoryLimitedLinkedBlockingQueue<>(objectSize * 3 + 1, instrumentation);
        assertTrue(queue.offer(first));
        assertTrue(queue.offer(second));
        assertEquals(objectSize * 2, queue.getCurrentMemory());

        java.util.Iterator<Object> it = queue.iterator();
        assertSame(first, it.next());
        it.remove();
        assertEquals(objectSize, queue.getCurrentMemory());
        assertEquals(1, queue.size());
        assertThrows(IllegalStateException.class, it::remove);
        assertEquals(objectSize, queue.getCurrentMemory());
    }

    @Test
    void testIteratorRemoveDoesNotReleaseMemoryTwiceWhenAlreadyRemoved() {
        final Instrumentation instrumentation = instrumentation();
        Object first = new Object();
        Object second = new Object();
        long objectSize = instrumentation.getObjectSize(first);
        MemoryLimitedLinkedBlockingQueue<Object> queue =
                new MemoryLimitedLinkedBlockingQueue<>(objectSize * 3 + 1, instrumentation);
        assertTrue(queue.offer(first));
        assertTrue(queue.offer(second));

        java.util.Iterator<Object> it = queue.iterator();
        assertSame(first, it.next());
        assertSame(first, queue.poll());
        assertEquals(objectSize, queue.getCurrentMemory());

        it.remove();

        assertEquals(objectSize, queue.getCurrentMemory());
        assertEquals(1, queue.size());
        assertSame(second, queue.peek());
    }

    @Test
    void testBulkRemovalsReleaseMemory() {
        final Instrumentation instrumentation = instrumentation();
        Object first = new Object();
        Object second = new Object();
        Object third = new Object();
        long objectSize = instrumentation.getObjectSize(first);
        MemoryLimitedLinkedBlockingQueue<Object> queue =
                new MemoryLimitedLinkedBlockingQueue<>(objectSize * 4 + 1, instrumentation);
        assertTrue(queue.offer(first));
        assertTrue(queue.offer(second));
        assertTrue(queue.offer(third));

        assertTrue(queue.removeIf(e -> e == first));
        assertEquals(objectSize * 2, queue.getCurrentMemory());
        assertFalse(queue.removeIf(e -> e == first));

        assertTrue(queue.removeAll(Collections.singleton(second)));
        assertEquals(objectSize, queue.getCurrentMemory());

        assertFalse(queue.retainAll(Collections.singleton(third)));
        assertEquals(objectSize, queue.getCurrentMemory());
        assertTrue(queue.retainAll(Collections.emptySet()));
        assertEquals(0, queue.getCurrentMemory());
        assertTrue(queue.isEmpty());
        assertTrue(queue.offer(new Object()));
    }

    @Test
    void testCollectionConstructorAccountsForInitialElements() {
        final Instrumentation instrumentation = instrumentation();
        Object first = new Object();
        Object second = new Object();
        long objectSize = instrumentation.getObjectSize(first);
        List<Object> initialElements = Arrays.asList(first, second);
        MemoryLimitedLinkedBlockingQueue<Object> queue =
                new MemoryLimitedLinkedBlockingQueue<>(initialElements, objectSize * 2 + 1, instrumentation);
        assertEquals(2, queue.size());
        assertEquals(objectSize * 2, queue.getCurrentMemory());
        assertSame(first, queue.poll());
        assertEquals(objectSize, queue.getCurrentMemory());
        assertFalse(queue.contains(first));

        assertThrows(
                IllegalArgumentException.class,
                () -> new MemoryLimitedLinkedBlockingQueue<>(initialElements, objectSize + 1, instrumentation));
    }

    private static Instrumentation instrumentation() {
        ByteBuddyAgent.install();
        return ByteBuddyAgent.getInstrumentation();
    }

    private static Instrumentation interruptingInstrumentation() {
        final Instrumentation delegate = instrumentation();
        final AtomicBoolean shouldInterrupt = new AtomicBoolean(true);
        return (Instrumentation) Proxy.newProxyInstance(
                MemoryLimitedLinkedBlockingQueueTest.class.getClassLoader(),
                new Class<?>[] {Instrumentation.class},
                (proxy, method, args) -> {
                    Object result = method.invoke(delegate, args);
                    if ("getObjectSize".equals(method.getName()) && shouldInterrupt.compareAndSet(true, false)) {
                        Thread.currentThread().interrupt();
                    }
                    return result;
                });
    }
}

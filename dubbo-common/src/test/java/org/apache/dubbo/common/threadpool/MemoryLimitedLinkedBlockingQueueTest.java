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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;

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
    void testIteratorRemoveAndRemoveIfReleaseMemory() {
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

        Iterator<Object> iterator = queue.iterator();
        assertSame(first, iterator.next());
        iterator.remove();
        assertEquals(objectSize * 2, queue.getCurrentMemory());

        assertTrue(queue.removeIf(element -> element == second));
        assertEquals(objectSize, queue.getCurrentMemory());
        assertEquals(Collections.singletonList(third), new ArrayList<>(queue));

        Object fourth = new Object();
        assertTrue(queue.offer(second));
        assertTrue(queue.offer(fourth));
        assertTrue(queue.retainAll(Collections.singletonList(third)));
        assertEquals(objectSize, queue.getCurrentMemory());
        assertEquals(Collections.singletonList(third), new ArrayList<>(queue));

        assertTrue(queue.offer(second));
        assertTrue(queue.removeAll(Collections.singletonList(second)));
        assertEquals(objectSize, queue.getCurrentMemory());
        assertEquals(Collections.singletonList(third), new ArrayList<>(queue));

        queue.clear();
        assertEquals(0, queue.getCurrentMemory());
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
}

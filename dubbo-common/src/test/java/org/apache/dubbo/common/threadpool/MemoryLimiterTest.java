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
import java.util.concurrent.TimeUnit;

import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryLimiterTest {

    @Test
    void testLimitValidation() {
        final Instrumentation instrumentation = instrumentation();
        assertThrows(IllegalArgumentException.class, () -> new MemoryLimiter(0, instrumentation));
        assertThrows(IllegalArgumentException.class, () -> new MemoryLimiter(-1, instrumentation));

        MemoryLimiter limiter = new MemoryLimiter(instrumentation);
        assertThrows(IllegalArgumentException.class, () -> limiter.setMemoryLimit(0));
        assertThrows(IllegalArgumentException.class, () -> limiter.setMemoryLimit(-1));
        limiter.setMemoryLimit(1024);
        assertEquals(1024, limiter.getMemoryLimit());
    }

    @Test
    void testAcquireReleaseAndClear() {
        final Instrumentation instrumentation = instrumentation();
        Object first = new Object();
        Object second = new Object();
        long objectSize = instrumentation.getObjectSize(first);
        long memoryLimit = objectSize * 2 + 1;
        MemoryLimiter limiter = new MemoryLimiter(memoryLimit, instrumentation);

        assertThrows(NullPointerException.class, () -> limiter.acquire(null));
        assertTrue(limiter.acquire(first));
        assertEquals(objectSize, limiter.getCurrentMemory());
        assertEquals(memoryLimit - objectSize, limiter.getCurrentRemainMemory());
        assertTrue(limiter.acquire(second));
        assertFalse(limiter.acquire(new Object()));

        limiter.release(null);
        limiter.release(first);
        assertEquals(objectSize, limiter.getCurrentMemory());
        assertTrue(limiter.acquire(new Object()));

        limiter.clear();
        assertEquals(0, limiter.getCurrentMemory());
        assertEquals(memoryLimit, limiter.getCurrentRemainMemory());
    }

    @Test
    void testTimedAcquireReturnsFalseWhenLimitReached() throws InterruptedException {
        final Instrumentation instrumentation = instrumentation();
        Object first = new Object();
        long objectSize = instrumentation.getObjectSize(first);
        MemoryLimiter limiter = new MemoryLimiter(objectSize + 1, instrumentation);

        assertTrue(limiter.acquire(first));
        assertFalse(limiter.acquire(new Object(), 10, TimeUnit.MILLISECONDS));
        limiter.release(first);
        assertTrue(limiter.acquire(new Object(), 10, TimeUnit.MILLISECONDS));
    }

    private static Instrumentation instrumentation() {
        ByteBuddyAgent.install();
        return ByteBuddyAgent.getInstrumentation();
    }
}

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
package org.apache.dubbo.qos.logging;

import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LoggerLevelManagerTest {
    private static final String NAME = "org.apache.dubbo.test";
    private final AtomicLong clock = new AtomicLong();
    private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    private final FakeAccess access = new FakeAccess();
    private final LoggerLevelManager manager = new LoggerLevelManager(name -> access, clock::get, () -> scheduler, 2);

    @Test
    void invalidCommandsAndStatusDoNotProbeOrStartATimer() {
        AtomicInteger probes = new AtomicInteger();
        LoggerLevelManager manager = new LoggerLevelManager(
                name -> {
                    probes.incrementAndGet();
                    return access;
                },
                clock::get,
                () -> {
                    throw new AssertionError("timer must stay lazy");
                },
                2);
        assertEquals("OK", manager.execute("status", null, null, 0).get("status"));
        assertEquals(
                "INVALID_ARGUMENT", manager.execute("set", "ROOT", "DEBUG", 60).get("status"));
        assertEquals(
                "INVALID_ARGUMENT",
                manager.execute("set", "org.apache.dubbox", "DEBUG", 60).get("status"));
        assertEquals(
                "INVALID_ARGUMENT", manager.execute("set", NAME, "DEBUG", 601).get("status"));
        assertEquals("INVALID_ARGUMENT", manager.execute("set", NAME, "ALL", 60).get("status"));
        assertEquals(0, probes.get());
    }

    @Test
    void renewedDeadlineCannotBeRestoredByTheEarlierExpiryAndPreservesInheritance() {
        assertEquals("OK", manager.execute("set", NAME, "DEBUG", 10).get("status"));
        clock.set(TimeUnit.SECONDS.toNanos(9));
        assertEquals("OK", manager.execute("set", NAME, "TRACE", 10).get("status"));
        clock.set(TimeUnit.SECONDS.toNanos(11));
        manager.expireDue();
        assertEquals("TRACE", access.level);
        clock.set(TimeUnit.SECONDS.toNanos(20));
        manager.expireDue();
        assertEquals("INHERITED", access.level);
        assertEquals(0, manager.execute("status", null, null, 0).get("pending"));
        verify(scheduler).shutdown();
    }

    @Test
    void externalLevelOrContextChangesAreNotOverwritten() {
        manager.execute("set", NAME, "DEBUG", 1);
        access.level = "ERROR";
        assertEquals("CONFLICT", manager.execute("restore", NAME, null, 0).get("status"));
        assertEquals("ERROR", access.level);
        access.level = "INHERITED";
        manager.execute("set", NAME, "DEBUG", 1);
        access.current = false;
        clock.set(TimeUnit.SECONDS.toNanos(2));
        manager.expireDue();
        assertEquals("DEBUG", access.level);
        assertTrue(manager.execute("status", null, null, 0).toString().contains("CONFLICT"));
    }

    @Test
    void partialMutationIsRolledBackAndRollbackFailureIsVisibleAndRetryable() {
        access.failSet = true;
        Map<String, Object> result = manager.execute("set", NAME, "DEBUG", 60);
        assertEquals("ERROR", result.get("status"));
        assertEquals("RESTORED", result.get("rollback"));
        assertEquals("INHERITED", access.level);
        access.failRestore = true;
        result = manager.execute("set", NAME, "DEBUG", 60);
        assertEquals("FAILED", result.get("rollback"));
        assertEquals(1, manager.execute("status", null, null, 0).get("pending"));
        assertTrue(manager.execute("status", null, null, 0).toString().contains("RESTORE_FAILED"));
        access.failRestore = false;
        assertEquals("RESTORED", manager.execute("restore", NAME, null, 0).get("status"));
        assertEquals("INHERITED", access.level);
    }

    @Test
    void restorationThrowingAfterMutationRetainsTheOriginalStateForRetry() {
        manager.execute("set", NAME, "DEBUG", 60);
        access.failRestoreAfterWrite = true;
        assertEquals("RESTORE_FAILED", manager.execute("restore", NAME, null, 0).get("status"));
        assertEquals("INHERITED", access.level);
        access.failRestoreAfterWrite = false;
        assertEquals("RESTORED", manager.execute("restore", NAME, null, 0).get("status"));
    }

    @Test
    void capacityAndSchedulerRejectionHappenBeforeModification() {
        LoggerLevelManager manager = new LoggerLevelManager(name -> new FakeAccess(), clock::get, () -> scheduler, 1);
        assertEquals("OK", manager.execute("set", NAME, "DEBUG", 60).get("status"));
        assertEquals(
                "CAPACITY_REJECTED",
                manager.execute("set", NAME + ".other", "DEBUG", 60).get("status"));
        when(scheduler.scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class)))
                .thenThrow(new RejectedExecutionException());
        LoggerLevelManager rejected = new LoggerLevelManager(name -> access, clock::get, () -> scheduler, 1);
        assertEquals("ERROR", rejected.execute("set", NAME, "DEBUG", 60).get("status"));
        assertEquals("INHERITED", access.level);
    }

    @Test
    void aChangeDuringInitialInspectionIsRejectedBeforeWriting() {
        access.level = "WARN";
        assertEquals("CONFLICT", manager.execute("set", NAME, "DEBUG", 60).get("status"));
        assertEquals("WARN", access.level);
        verifyNoInteractions(scheduler);
    }

    @Test
    void reflectionAndLinkageFailuresAreIsolated() {
        for (Throwable failure : new Throwable[] {
            new NoSuchMethodException(),
            new IllegalAccessException(),
            new SecurityException(),
            new NoClassDefFoundError(),
            new AbstractMethodError()
        }) {
            LoggerLevelManager unsupported = new LoggerLevelManager(
                    name -> {
                        if (failure instanceof Exception) {
                            throw (Exception) failure;
                        }
                        throw (Error) failure;
                    },
                    clock::get,
                    () -> scheduler,
                    2);
            assertEquals(
                    "UNSUPPORTED", unsupported.execute("set", NAME, "DEBUG", 60).get("status"));
        }
        assertEquals("INHERITED", access.level);
        verifyNoInteractions(scheduler);
    }

    private static final class FakeAccess implements LoggerLevelAccess {
        String level = "INHERITED";
        boolean current = true;
        boolean failSet, failRestore, failRestoreAfterWrite;

        @Override
        public String backend() {
            return "TEST";
        }

        @Override
        public String originalConfiguredLevel() {
            return "INHERITED";
        }

        @Override
        public String configuredLevel() {
            return level;
        }

        @Override
        public String effectiveLevel() {
            return "INHERITED".equals(level) ? "INFO" : level;
        }

        @Override
        public boolean isCurrent() {
            return current;
        }

        @Override
        public void setLevel(String value) {
            level = value;
            if (failSet) {
                throw new IllegalStateException("setter failed after writing");
            }
        }

        @Override
        public void restore() {
            if (failRestore) {
                throw new IllegalStateException("restore failed");
            }
            level = "INHERITED";
            if (failRestoreAfterWrite) {
                throw new IllegalStateException("update failed after restoring");
            }
        }
    }
}

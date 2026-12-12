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
package org.apache.dubbo.xds.traffic;

import org.apache.dubbo.rpc.TriRpcStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class XdsExecutionPoolTest {
    @Test
    void manyReferencesShareFixedWorkersAndTimerAndReleaseTheLastLease() throws Exception {
        List<XdsExecutionPool.Lease> leases = new ArrayList<>();
        List<XdsExecutionPool.Permit> permits = new ArrayList<>();
        List<ScheduledFuture<?>> alarms = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(48);
        try {
            for (int i = 0; i < 48; i++) {
                XdsExecutionPool.Lease lease = XdsExecutionPool.acquire();
                leases.add(lease);
                XdsExecutionPool.Permit permit = lease.admit();
                permits.add(permit);
                alarms.add(permit.schedule(() -> fail("Cancelled timer ran"), 1, TimeUnit.DAYS));
                permit.execute(done::countDown);
            }
            assertTrue(done.await(3, TimeUnit.SECONDS));
            assertEquals(48, XdsExecutionPool.snapshot().owners);
            assertEquals(48, XdsExecutionPool.snapshot().timers);
            assertEquals(4, threads("dubbo-xds-worker"));
            assertEquals(1, threads("dubbo-xds-timer"));
        } finally {
            alarms.forEach(alarm -> alarm.cancel(false));
            permits.forEach(XdsExecutionPool.Permit::close);
            leases.forEach(XdsExecutionPool.Lease::close);
        }
        await(() -> XdsExecutionPool.snapshot().active == 0 && threads("dubbo-xds-") == 0);
        assertEquals(0, XdsExecutionPool.snapshot().pending);
        assertEquals(0, XdsExecutionPool.snapshot().timers);
        // A new framework/reference lifecycle gets fresh, usable facilities, not a retired static executor.
        try (XdsExecutionPool.Lease lease = XdsExecutionPool.acquire();
                XdsExecutionPool.Permit permit = lease.admit()) {
            permit.execute(() -> {}).get(3, TimeUnit.SECONDS);
        }
        await(() -> threads("dubbo-xds-") == 0);
    }

    @Test
    void blockedReferenceCannotMonopolizeWorkersAndCancellationRemovesRealQueueEntries() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        List<XdsExecutionPool.Permit> permits = new ArrayList<>();
        List<FutureTask<Void>> queued = new ArrayList<>();
        try (XdsExecutionPool.Lease first = XdsExecutionPool.acquire();
                XdsExecutionPool.Lease second = XdsExecutionPool.acquire()) {
            try {
                for (int i = 0; i < 2; i++) {
                    XdsExecutionPool.Permit permit = first.admit();
                    permits.add(permit);
                    permit.execute(() -> {
                        entered.countDown();
                        try {
                            assertTrue(release.await(3, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                    });
                }
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                for (int i = 0; i < 100; i++) {
                    XdsExecutionPool.Permit permit = first.admit();
                    permits.add(permit);
                    queued.add(permit.execute(() -> fail("Cancelled queue entry ran")));
                }
                assertEquals(100, first.snapshot().pending);
                try (XdsExecutionPool.Permit independent = second.admit()) {
                    independent.execute(() -> {}).get(1, TimeUnit.SECONDS);
                }
                assertEquals(2, first.snapshot().workers);
                queued.forEach(task -> assertTrue(task.cancel(false)));
                assertEquals(0, first.snapshot().pending);
                ScheduledFuture<?> alarm = permits.get(0).schedule(() -> {}, 1, TimeUnit.DAYS);
                assertTrue(alarm.cancel(false));
                assertEquals(0, first.snapshot().timers);
                assertEquals(0, XdsExecutionPool.timerQueueSize());
                permits.forEach(XdsExecutionPool.Permit::close);
                first.close();
                assertEquals(2, first.snapshot().active, "Running work retains admission after logical cancellation");
                try (XdsExecutionPool.Permit independent = second.admit()) {
                    independent.execute(() -> {}).get(1, TimeUnit.SECONDS);
                }
            } finally {
                queued.forEach(task -> task.cancel(false));
                permits.forEach(XdsExecutionPool.Permit::close);
                release.countDown();
            }
        }
        await(() -> XdsExecutionPool.snapshot().active == 0 && threads("dubbo-xds-") == 0);
    }

    @Test
    void lastLeaseWaitsForOutstandingEncodedBytesBeforeRetiring() throws Exception {
        XdsExecutionPool.Lease lease = XdsExecutionPool.acquire();
        XdsBufferBudget.Reservation bytes = lease.buffers.newCall().reserve(1);
        try {
            try (XdsExecutionPool.Permit permit = lease.admit()) {
                permit.execute(() -> {}).get(3, TimeUnit.SECONDS);
            }
            XdsExecutionPoolTest.await(() -> lease.snapshot().active == 0);
            lease.close();
            assertEquals(0, XdsExecutionPool.snapshot().owners);
            assertEquals(1, XdsExecutionPool.snapshot().bytes);
            assertEquals(4, threads("dubbo-xds-worker"));
        } finally {
            bytes.close();
            lease.close();
        }
        await(() -> threads("dubbo-xds-") == 0);
    }

    @Test
    void referenceAndProcessAdmissionAreHardLimitsIncludingUnstartedCalls() throws Exception {
        List<XdsExecutionPool.Lease> leases = new ArrayList<>();
        List<XdsExecutionPool.Permit> permits = new ArrayList<>();
        long rejected = XdsExecutionPool.snapshot().rejected;
        try {
            for (int r = 0; r < 8; r++) {
                XdsExecutionPool.Lease lease = XdsExecutionPool.acquire();
                leases.add(lease);
                for (int c = 0; c < XdsExecutionPool.REFERENCE_CALLS; c++) permits.add(lease.admit());
                assertExhausted(lease::admit);
            }
            XdsExecutionPool.Lease extra = XdsExecutionPool.acquire();
            leases.add(extra);
            assertExhausted(extra::admit);
            assertEquals(XdsExecutionPool.PROCESS_CALLS, XdsExecutionPool.snapshot().active);
            assertEquals(rejected + 9, XdsExecutionPool.snapshot().rejected);
        } finally {
            permits.forEach(XdsExecutionPool.Permit::close);
            leases.forEach(XdsExecutionPool.Lease::close);
        }
        await(() -> XdsExecutionPool.snapshot().active == 0);
    }

    private static void assertExhausted(Runnable action) {
        assertEquals(
                TriRpcStatus.Code.RESOURCE_EXHAUSTED,
                TriRpcStatus.getStatus(assertThrows(RuntimeException.class, action::run)).code);
    }

    static void await(BooleanSupplier condition) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.yield();
        assertTrue(condition.getAsBoolean());
    }

    private static long threads(String prefix) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.isAlive() && thread.getName().startsWith(prefix))
                .count();
    }
}

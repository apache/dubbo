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
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.protocol.tri.call.SerializedRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class XdsBufferBudgetTest {
    @Test
    void allThreeLimitsAreAtomicAndRollbackHasNoPartialReservation() {
        List<XdsBufferBudget.Reservation> reservations = new ArrayList<>();
        List<XdsBufferBudget.Reference> references = new ArrayList<>();
        try {
            for (int r = 0; r < 4; r++) {
                XdsBufferBudget.Reference reference = new XdsBufferBudget.Reference();
                references.add(reference);
                for (int c = 0; c < 4; c++) {
                    XdsBufferBudget.Call call = reference.newCall();
                    reservations.add(call.reserve((int) XdsBufferBudget.CALL_BYTES));
                    exhausted(() -> call.reserve(1));
                    assertEquals(XdsBufferBudget.CALL_BYTES, call.bytes());
                }
                exhausted(() -> reference.newCall().reserve(1));
                assertEquals(XdsBufferBudget.REFERENCE_BYTES, reference.bytes());
            }
            exhausted(() -> new XdsBufferBudget.Reference().newCall().reserve(1));
            assertEquals(XdsBufferBudget.PROCESS_BYTES, XdsExecutionPool.snapshot().bytes);
        } finally {
            reservations.forEach(XdsBufferBudget.Reservation::close);
            reservations.forEach(XdsBufferBudget.Reservation::close);
        }
        assertEquals(0, XdsBufferBudget.processBytes());
        references.forEach(reference -> assertEquals(0, reference.bytes()));
    }

    @Test
    void concurrentReferencesCannotOverbookTheLastProcessBytes() throws Exception {
        List<XdsBufferBudget.Reservation> held = new ArrayList<>();
        for (int r = 0; r < 4; r++) {
            XdsBufferBudget.Reference reference = new XdsBufferBudget.Reference();
            for (int c = 0; c < 4; c++) held.add(reference.newCall().reserve((int) XdsBufferBudget.CALL_BYTES - 1));
        }
        ExecutorService workers = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(16);
        AtomicInteger accepted = new AtomicInteger();
        List<XdsBufferBudget.Reservation> winners = java.util.Collections.synchronizedList(new ArrayList<>());
        try {
            for (int i = 0; i < 16; i++)
                workers.execute(() -> {
                    try {
                        start.await();
                        winners.add(new XdsBufferBudget.Reference().newCall().reserve(16));
                        accepted.incrementAndGet();
                    } catch (RuntimeException error) {
                        assertEquals(TriRpcStatus.Code.RESOURCE_EXHAUSTED, TriRpcStatus.getStatus(error).code);
                    } catch (InterruptedException error) {
                        throw new AssertionError(error);
                    } finally {
                        done.countDown();
                    }
                });
            start.countDown();
            assertTrue(done.await(3, TimeUnit.SECONDS));
            assertEquals(1, accepted.get());
            assertEquals(XdsBufferBudget.PROCESS_BYTES, XdsBufferBudget.processBytes());
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS));
            winners.forEach(XdsBufferBudget.Reservation::close);
            held.forEach(XdsBufferBudget.Reservation::close);
        }
        assertEquals(0, XdsBufferBudget.processBytes());
    }

    @Test
    void immutableMarkerHandoffIsChargedOnceAndReleasedOnlyAfterTheLastGate() throws Exception {
        PackableMethod packer = mock(PackableMethod.class);
        doAnswer(args -> {
                    ((java.io.OutputStream) args.getArgument(1)).write(new byte[(int) XdsBufferBudget.CALL_BYTES]);
                    return null;
                })
                .when(packer)
                .packRequest(any(), any());
        SerializedRequest encoded = SerializedRequest.encode(packer, "message");
        SerializedRequest different = SerializedRequest.encode(packer, "different");
        XdsBufferBudget.Reference reference = new XdsBufferBudget.Reference();
        XdsBufferBudget.Call call = reference.newCall();
        XdsBufferBudget.Reservation outer = call.reserve(encoded);
        XdsBufferBudget.Reservation inner = call.reserve(encoded);
        try {
            assertEquals(XdsBufferBudget.CALL_BYTES, call.bytes());
            assertEquals(XdsBufferBudget.CALL_BYTES, reference.bytes());
            assertEquals(XdsBufferBudget.CALL_BYTES, XdsBufferBudget.processBytes());
            exhausted(() -> call.reserve(different));
            outer.close();
            outer.close();
            assertEquals(XdsBufferBudget.CALL_BYTES, call.bytes());
        } finally {
            outer.close();
            inner.close();
        }
        assertEquals(0, call.bytes());
        assertEquals(0, reference.bytes());
        assertEquals(0, XdsBufferBudget.processBytes());
        try (XdsBufferBudget.Reservation again = call.reserve(encoded)) {
            assertEquals(XdsBufferBudget.CALL_BYTES, call.bytes(), "The last release must evict the retained identity");
        }
        assertEquals(0, XdsBufferBudget.processBytes());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 1, 2})
    void encodingAllocationsShareAllThreeLimitsBeforeTheNextChunkIsAllocated(int scope) throws Exception {
        List<XdsBufferBudget.Reservation> held = new ArrayList<>();
        XdsBufferBudget.Reference reference = new XdsBufferBudget.Reference();
        XdsBufferBudget.Call call = reference.newCall();
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        try {
            if (scope == 0) held.add(call.reserve((int) XdsBufferBudget.CALL_BYTES - 8192));
            else {
                int references = scope == 1 ? 1 : 4;
                for (int r = 0; r < references; r++) {
                    XdsBufferBudget.Reference owner = r == references - 1 ? reference : new XdsBufferBudget.Reference();
                    for (int c = 0; c < 4; c++)
                        held.add(owner.newCall()
                                .reserve(
                                        (int) XdsBufferBudget.CALL_BYTES - (r == references - 1 && c == 3 ? 8192 : 0)));
                }
            }
            long baseline = XdsBufferBudget.processBytes();
            PackableMethod method = mock(PackableMethod.class);
            doAnswer(args -> {
                        java.io.OutputStream output = args.getArgument(1);
                        byte[] chunk = new byte[8192];
                        for (int i = 0; i < 10000; i++) {
                            output.write(chunk);
                            writes.incrementAndGet();
                            peak.accumulateAndGet((int) (XdsBufferBudget.processBytes() - baseline), Math::max);
                        }
                        return null;
                    })
                    .when(method)
                    .packRequest(any(), any());
            assertEquals(
                    TriRpcStatus.Code.RESOURCE_EXHAUSTED,
                    TriRpcStatus.getStatus(assertThrows(
                                    RuntimeException.class, () -> call.encode(method, "message", () -> false)))
                            .code);
            assertEquals(1, writes.get());
            assertEquals(8192, peak.get());
            assertEquals(baseline, XdsBufferBudget.processBytes());
            verify(method, never()).packRequest(any());
        } finally {
            held.forEach(XdsBufferBudget.Reservation::close);
        }
        assertEquals(0, XdsBufferBudget.processBytes());
    }

    private static void exhausted(Runnable action) {
        assertEquals(
                TriRpcStatus.Code.RESOURCE_EXHAUSTED,
                TriRpcStatus.getStatus(assertThrows(RuntimeException.class, action::run)).code);
    }
}

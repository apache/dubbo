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

import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.TimeoutCountDown;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.protocol.tri.DeadlineFuture;
import org.apache.dubbo.rpc.protocol.tri.UnaryRetryState;
import org.apache.dubbo.rpc.protocol.tri.call.ClientCall;
import org.apache.dubbo.rpc.protocol.tri.call.UnaryClientCallListener;

import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RetryPolicy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class XdsRetryExecutorTest {
    @Test
    void referenceAdmissionIncludesUnstartedCallsAndCloseCancelsOnlyItsOwnCalls() throws Exception {
        try (XdsRetryExecutor first = new XdsRetryExecutor();
                XdsRetryExecutor second = new XdsRetryExecutor()) {
            java.util.List<XdsRetryExecutor.Call> held = new java.util.ArrayList<>();
            for (int i = 0; i < XdsExecutionPool.REFERENCE_CALLS; i++) {
                held.add(first.newCall(invocation(), policy(), attempt -> {
                    fail("Not started");
                    return null;
                }));
            }
            assertEquals(
                    TriRpcStatus.Code.RESOURCE_EXHAUSTED,
                    TriRpcStatus.getStatus(assertThrows(
                                    RuntimeException.class,
                                    () -> first.newCall(invocation(), policy(), attempt -> null)))
                            .code);
            XdsRetryExecutor.Call independent =
                    second.newCall(invocation(), policy(), attempt -> new AppResponse("independent"));
            first.close();
            held.forEach(call -> assertTrue(call.isCancelled()));
            independent.start();
            assertEquals("independent", independent.get(3, TimeUnit.SECONDS).getValue());
            XdsExecutionPoolTest.await(() -> first.snapshot().active == 0 && second.snapshot().active == 0);
        }
        XdsExecutionPoolTest.await(
                () -> XdsExecutionPool.snapshot().owners == 0 && XdsExecutionPool.snapshot().active == 0);
    }

    @Test
    void cancelRemovesQueuedAttemptsAndTimersButRetainsRunningWork() throws Exception {
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        try (XdsRetryExecutor executor = new XdsRetryExecutor()) {
            java.util.List<XdsRetryExecutor.Call> calls = new java.util.ArrayList<>();
            try {
                for (int i = 0; i < 10; i++) {
                    XdsRetryExecutor.Call call = executor.newCall(invocation(), policy(), attempt -> {
                        entered.countDown();
                        try {
                            assertTrue(release.await(3, TimeUnit.SECONDS));
                        } catch (InterruptedException error) {
                            throw new AssertionError(error);
                        }
                        return new AppResponse("late");
                    });
                    calls.add(call);
                    call.start();
                }
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertEquals(8, executor.snapshot().pending);
                calls.forEach(call -> assertTrue(call.cancel(false)));
                assertEquals(0, executor.snapshot().pending);
                assertEquals(0, executor.snapshot().timers);
                assertEquals(0, XdsExecutionPool.timerQueueSize());
                assertEquals(2, executor.snapshot().active);
                executor.close();
            } finally {
                release.countDown();
                calls.forEach(call -> call.cancel(false));
            }
            XdsExecutionPoolTest.await(() -> executor.snapshot().active == 0);
        }
    }

    @Test
    void blockedTerminalCallbackDoesNotOccupyTheSharedDeadlineTimer() throws Exception {
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        try (XdsRetryExecutor executor = new XdsRetryExecutor()) {
            try {
                RpcInvocation firstInvocation = invocation();
                firstInvocation.put(
                        TimeoutCountDown.CALL_ATTRIBUTE, TimeoutCountDown.newCountDown(20, TimeUnit.MILLISECONDS));
                XdsRetryExecutor.Call first = executor.newCall(
                        firstInvocation,
                        policy(),
                        attempt -> new org.apache.dubbo.rpc.AsyncRpcResult(
                                new java.util.concurrent.CompletableFuture<>(), attempt));
                first.whenComplete((response, error) -> {
                    entered.countDown();
                    try {
                        assertTrue(release.await(3, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        throw new AssertionError(interrupted);
                    }
                });
                first.start();
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                RpcInvocation secondInvocation = invocation();
                secondInvocation.put(
                        TimeoutCountDown.CALL_ATTRIBUTE, TimeoutCountDown.newCountDown(20, TimeUnit.MILLISECONDS));
                XdsRetryExecutor.Call second = executor.newCall(
                        secondInvocation,
                        policy(),
                        attempt -> new org.apache.dubbo.rpc.AsyncRpcResult(
                                new java.util.concurrent.CompletableFuture<>(), attempt));
                second.start();
                assertEquals(
                        TriRpcStatus.Code.DEADLINE_EXCEEDED,
                        TriRpcStatus.getStatus(second.get(1, TimeUnit.SECONDS).getException()).code);
            } finally {
                release.countDown();
            }
        }
        XdsExecutionPoolTest.await(() -> XdsExecutionPool.snapshot().active == 0);
    }

    @Test
    void deadlinePurgesQueuedAttemptsBeforeAReferenceWorkerBecomesAvailable() throws Exception {
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.List<XdsExecutionPool.Permit> blockers = new java.util.ArrayList<>();
        try (XdsExecutionPool.Lease lease = XdsExecutionPool.acquire();
                XdsRetryExecutor executor = new XdsRetryExecutor(lease)) {
            try {
                for (int i = 0; i < 2; i++) {
                    XdsExecutionPool.Permit permit = lease.admit();
                    blockers.add(permit);
                    permit.execute(() -> {
                        entered.countDown();
                        try {
                            assertTrue(release.await(3, TimeUnit.SECONDS));
                        } catch (InterruptedException error) {
                            throw new AssertionError(error);
                        }
                    });
                }
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                RpcInvocation invocation = invocation();
                invocation.put(
                        TimeoutCountDown.CALL_ATTRIBUTE, TimeoutCountDown.newCountDown(100, TimeUnit.MILLISECONDS));
                AtomicInteger dispatched = new AtomicInteger();
                XdsRetryExecutor.Call call = executor.newCall(invocation, policy(), attempt -> {
                    dispatched.incrementAndGet();
                    return new AppResponse("too late");
                });
                call.start();
                XdsExecutionPoolTest.await(() -> executor.snapshot().timers == 0);
                assertEquals(
                        1, executor.snapshot().pending, "Deadline removes the attempt, not the terminal notification");
                assertFalse(call.isDone());
                release.countDown();
                assertEquals(
                        TriRpcStatus.Code.DEADLINE_EXCEEDED,
                        TriRpcStatus.getStatus(call.get(3, TimeUnit.SECONDS).getException()).code);
                assertEquals(0, dispatched.get());
            } finally {
                release.countDown();
                blockers.forEach(XdsExecutionPool.Permit::close);
            }
            XdsExecutionPoolTest.await(() -> lease.snapshot().active == 0);
        }
    }

    @Test
    void sourceCancellationCallbacksRunOnWorkersAndRetainAdmissionUntilExit() throws Exception {
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> callbackThread =
                new java.util.concurrent.atomic.AtomicReference<>();
        try (XdsRetryExecutor executor = new XdsRetryExecutor()) {
            try {
                RpcInvocation invocation = invocation();
                invocation.put(
                        TimeoutCountDown.CALL_ATTRIBUTE, TimeoutCountDown.newCountDown(100, TimeUnit.MILLISECONDS));
                java.util.concurrent.CompletableFuture<AppResponse> source =
                        new java.util.concurrent.CompletableFuture<>();
                source.whenComplete((response, error) -> {
                    callbackThread.set(Thread.currentThread().getName());
                    entered.countDown();
                    try {
                        assertTrue(release.await(3, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        throw new AssertionError(interrupted);
                    }
                });
                XdsRetryExecutor.Call call =
                        executor.newCall(invocation, policy(), attempt -> new AsyncRpcResult(source, attempt));
                call.start();
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertTrue(callbackThread.get().startsWith("dubbo-xds-worker"));
                assertEquals(1, executor.snapshot().active);
                executor.close();
                assertEquals(1, executor.snapshot().active);
                RpcInvocation independent = invocation();
                independent.put(
                        TimeoutCountDown.CALL_ATTRIBUTE, TimeoutCountDown.newCountDown(20, TimeUnit.MILLISECONDS));
                try (XdsRetryExecutor other = new XdsRetryExecutor()) {
                    XdsRetryExecutor.Call second = other.newCall(
                            independent,
                            policy(),
                            attempt -> new AsyncRpcResult(new java.util.concurrent.CompletableFuture<>(), attempt));
                    second.start();
                    assertEquals(
                            TriRpcStatus.Code.DEADLINE_EXCEEDED,
                            TriRpcStatus.getStatus(
                                            second.get(1, TimeUnit.SECONDS).getException())
                                    .code);
                }
                release.countDown();
                assertEquals(
                        TriRpcStatus.Code.DEADLINE_EXCEEDED,
                        TriRpcStatus.getStatus(call.get(3, TimeUnit.SECONDS).getException()).code);
            } finally {
                release.countDown();
            }
        }
        XdsExecutionPoolTest.await(() -> XdsExecutionPool.snapshot().active == 0);
    }

    private static RpcInvocation invocation() {
        RpcInvocation invocation = new RpcInvocation();
        invocation.setMethodName("call");
        invocation.put(TimeoutCountDown.CALL_ATTRIBUTE, TimeoutCountDown.newCountDown(1, TimeUnit.DAYS));
        return invocation;
    }

    private static XdsRetryPolicy policy() {
        return XdsRetryPolicy.parse(
                RetryPolicy.newBuilder().setRetryOn("unavailable").build());
    }

    @Test
    void responseHeadersCommitUnaryButTrailersOnlyFailureCanRetry() throws Exception {
        for (boolean headers : new boolean[] {true, false}) {
            try (XdsRetryExecutor executor = new XdsRetryExecutor()) {
                RpcInvocation invocation = new RpcInvocation();
                invocation.setMethodName("call");
                invocation.put(TimeoutCountDown.CALL_ATTRIBUTE, TimeoutCountDown.newCountDown(2, TimeUnit.SECONDS));
                AtomicInteger attempts = new AtomicInteger();
                XdsRetryExecutor.Call call = executor.newCall(
                        invocation,
                        XdsRetryPolicy.parse(RetryPolicy.newBuilder()
                                .setRetryOn("unavailable")
                                .build()),
                        attempt -> {
                            int number = attempts.incrementAndGet();
                            UnaryRetryState.Attempt state =
                                    (UnaryRetryState.Attempt) attempt.get(UnaryRetryState.ATTRIBUTE);
                            state.getState().remember(new byte[] {1});
                            DeadlineFuture response = DeadlineFuture.newFuture("service", "call", "peer", 1000, null);
                            UnaryClientCallListener listener = new UnaryClientCallListener(response, state);
                            if (headers || number > 1) {
                                listener.onStart(mock(ClientCall.class));
                            }
                            if (number > 1) {
                                listener.onMessage("success", 7);
                            }
                            listener.onClose(
                                    number == 1 ? TriRpcStatus.UNAVAILABLE : TriRpcStatus.OK,
                                    Collections.emptyMap(),
                                    false);
                            return new AsyncRpcResult(response, attempt);
                        });
                call.start();
                AppResponse response = call.get(2, TimeUnit.SECONDS);
                assertEquals(headers ? 1 : 2, attempts.get());
                if (headers) {
                    assertEquals(TriRpcStatus.Code.UNAVAILABLE, TriRpcStatus.getStatus(response.getException()).code);
                } else {
                    assertFalse(response.hasException());
                    assertEquals("success", response.getValue());
                }
            }
        }
    }
}

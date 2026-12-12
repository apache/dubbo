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
package org.apache.dubbo.rpc.protocol.tri.call;

import org.apache.dubbo.rpc.TimeoutCountDown;
import org.apache.dubbo.rpc.TriRpcStatus;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DeadlineClientCallListenerTest {
    @Test
    void deadlineClosesStreamAfterAResponseMessageAndSuppressesLateCallbacks() throws Exception {
        ClientCall call = mock(ClientCall.class);
        ClientCall.Listener delegate = mock(ClientCall.Listener.class);
        CountDownLatch closed = new CountDownLatch(1);
        doAnswer(invocation -> {
                    closed.countDown();
                    return null;
                })
                .when(delegate)
                .onClose(any(), anyMap(), anyBoolean());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            DeadlineClientCallListener listener = new DeadlineClientCallListener(call, delegate);
            listener.onMessage("first", 5);
            listener.arm(TimeoutCountDown.newCountDown(100, TimeUnit.MILLISECONDS), executor);
            assertTrue(closed.await(2, TimeUnit.SECONDS));
            listener.onMessage("late", 4);
            listener.onClose(TriRpcStatus.OK, Collections.emptyMap(), false);
            verify(call).cancelByLocal(any());
            verify(delegate).onMessage("first", 5);
            verify(delegate, never()).onMessage("late", 4);
            verify(delegate)
                    .onClose(
                            argThat(status -> status.code == TriRpcStatus.Code.DEADLINE_EXCEEDED), anyMap(), eq(false));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aBlockedObserverDoesNotDelayTransportCancellationOrReceiveConcurrentClose() throws Exception {
        ClientCall call = mock(ClientCall.class);
        ClientCall.Listener delegate = mock(ClientCall.Listener.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        doAnswer(invocation -> {
                    entered.countDown();
                    release.await(2, TimeUnit.SECONDS);
                    return null;
                })
                .when(delegate)
                .onMessage("blocked", 7);
        doAnswer(invocation -> {
                    cancelled.countDown();
                    return null;
                })
                .when(call)
                .cancelByLocal(any());
        doAnswer(invocation -> {
                    finished.countDown();
                    return null;
                })
                .when(delegate)
                .onClose(any(), anyMap(), anyBoolean());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        DeadlineClientCallListener listener = new DeadlineClientCallListener(call, delegate);
        Thread message = new Thread(() -> listener.onMessage("blocked", 7));
        try {
            listener.arm(TimeoutCountDown.newCountDown(150, TimeUnit.MILLISECONDS), executor);
            message.start();
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            assertTrue(cancelled.await(1, TimeUnit.SECONDS));
            verify(delegate, never()).onClose(any(), anyMap(), anyBoolean());
            release.countDown();
            assertTrue(finished.await(1, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            message.join(2000);
            executor.shutdownNow();
        }
    }

    @Test
    void completionBeforeArmingAndExpiredBudgetDoNotProduceDuplicateClose() throws Exception {
        ClientCall call = mock(ClientCall.class);
        ClientCall.Listener delegate = mock(ClientCall.Listener.class);
        DeadlineClientCallListener complete = new DeadlineClientCallListener(call, delegate);
        complete.onClose(TriRpcStatus.OK, Collections.emptyMap(), false);
        complete.arm(TimeoutCountDown.newCountDown(0, TimeUnit.MILLISECONDS), null);
        verify(call, never()).cancelByLocal(any());
        verify(delegate).onClose(TriRpcStatus.OK, Collections.emptyMap(), false);
        DeadlineClientCallListener expired = new DeadlineClientCallListener(call, delegate);
        expired.arm(TimeoutCountDown.newCountDown(0, TimeUnit.MILLISECONDS), null);
        expired.onClose(TriRpcStatus.OK, Collections.emptyMap(), false);
        verify(call, timeout(1000)).cancelByLocal(any());
        verify(delegate, timeout(1000))
                .onClose(argThat(status -> status.code == TriRpcStatus.Code.DEADLINE_EXCEEDED), anyMap(), eq(false));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void realCancellationContextListenerCannotBlockAnotherDeadline(boolean streamLifecycle) throws Exception {
        org.apache.dubbo.rpc.CancellationContext blocked = new org.apache.dubbo.rpc.CancellationContext();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch firstClosed = new CountDownLatch(1);
        CountDownLatch secondClosed = new CountDownLatch(1);
        blocked.addListener(ignored -> {
            assertTrue(Thread.currentThread().getName().startsWith("dubbo-triple-cancellation"));
            entered.countDown();
            try {
                assertTrue(release.await(3, TimeUnit.SECONDS));
            } catch (InterruptedException error) {
                throw new AssertionError(error);
            }
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ClientCall.Listener firstDelegate = mock(ClientCall.Listener.class);
        doAnswer(args -> {
                    firstClosed.countDown();
                    return null;
                })
                .when(firstDelegate)
                .onClose(any(), any(), anyBoolean());
        ClientCall.Listener secondDelegate = mock(ClientCall.Listener.class);
        doAnswer(args -> {
                    secondClosed.countDown();
                    return null;
                })
                .when(secondDelegate)
                .onClose(any(), any(), anyBoolean());
        org.apache.dubbo.rpc.model.FrameworkModel framework = mock(org.apache.dubbo.rpc.model.FrameworkModel.class);
        org.apache.dubbo.rpc.protocol.tri.stream.ClientStreamFactory factory =
                mock(org.apache.dubbo.rpc.protocol.tri.stream.ClientStreamFactory.class);
        org.apache.dubbo.rpc.protocol.tri.stream.ClientStream transport =
                mock(org.apache.dubbo.rpc.protocol.tri.stream.ClientStream.class);
        when(framework.getActivateExtensions(org.apache.dubbo.rpc.protocol.tri.stream.ClientStreamFactory.class))
                .thenReturn(Collections.singletonList(factory));
        when(factory.createClientStream(any(), any(), any(), any(), any())).thenReturn(transport);
        TripleClientCall real = new TripleClientCall(
                mock(org.apache.dubbo.remoting.api.connection.AbstractConnectionClient.class),
                executor,
                framework,
                mock(org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue.class));
        org.apache.dubbo.rpc.protocol.tri.RequestMetadata metadata =
                new org.apache.dubbo.rpc.protocol.tri.RequestMetadata();
        if (streamLifecycle) metadata.streamCancellation = blocked;
        else metadata.cancellationContext = blocked;
        DeadlineClientCallListener first = new DeadlineClientCallListener(real, firstDelegate);
        ClientCall secondCall = mock(ClientCall.class);
        DeadlineClientCallListener second = new DeadlineClientCallListener(secondCall, secondDelegate);
        try {
            real.start(metadata, first);
            first.arm(TimeoutCountDown.newCountDown(50, TimeUnit.MILLISECONDS), executor);
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            verify(transport).cancelByLocal(any());
            assertTrue(admittedCallsHeld());
            second.arm(TimeoutCountDown.newCountDown(50, TimeUnit.MILLISECONDS), executor);
            assertTrue(
                    secondClosed.await(1, TimeUnit.SECONDS),
                    "Shared timeout thread must continue while real user cancellation blocks");
            verify(secondCall).cancelByLocal(any());
            release.countDown();
            assertTrue(firstClosed.await(1, TimeUnit.SECONDS));
            real.onComplete(TriRpcStatus.OK, null, null, false);
            verify(firstDelegate, times(1)).onClose(any(), any(), anyBoolean());
            verify(secondDelegate, times(1)).onClose(any(), any(), anyBoolean());
        } finally {
            release.countDown();
            first.onClose(TriRpcStatus.CANCELLED, Collections.emptyMap(), false);
            second.onClose(TriRpcStatus.CANCELLED, Collections.emptyMap(), false);
            executor.shutdown();
            assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    private static boolean admittedCallsHeld() {
        return DeadlineClientCallListener.admittedCalls() >= 1;
    }

    @Test
    void deadlineDeliveryAdmissionIsBoundedAndNormalCompletionRecyclesCapacity() {
        java.util.List<DeadlineClientCallListener> held = new java.util.ArrayList<>();
        try {
            int available = DeadlineClientCallListener.MAX_DEADLINE_CALLS - DeadlineClientCallListener.admittedCalls();
            for (int i = 0; i < available; i++)
                held.add(new DeadlineClientCallListener(mock(ClientCall.class), mock(ClientCall.Listener.class)));
            org.junit.jupiter.api.Assertions.assertEquals(
                    TriRpcStatus.Code.RESOURCE_EXHAUSTED,
                    TriRpcStatus.getStatus(org.junit.jupiter.api.Assertions.assertThrows(
                                    RuntimeException.class,
                                    () -> new DeadlineClientCallListener(
                                            mock(ClientCall.class), mock(ClientCall.Listener.class))))
                            .code);
        } finally {
            for (DeadlineClientCallListener listener : held)
                listener.onClose(TriRpcStatus.OK, Collections.emptyMap(), false);
        }
        DeadlineClientCallListener recycled =
                new DeadlineClientCallListener(mock(ClientCall.class), mock(ClientCall.Listener.class));
        recycled.onClose(TriRpcStatus.OK, Collections.emptyMap(), false);
    }
}

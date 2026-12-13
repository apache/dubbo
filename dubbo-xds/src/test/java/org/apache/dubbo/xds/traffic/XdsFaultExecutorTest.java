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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.stream.ClientResponseObserver;
import org.apache.dubbo.common.stream.StreamObserver;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.CancellationContext;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.RpcStatus;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.filter.ActiveLimitFilter;
import org.apache.dubbo.rpc.model.ConsumerModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.apache.dubbo.rpc.model.StubMethodDescriptor;
import org.apache.dubbo.rpc.protocol.tri.TripleInvoker;
import org.apache.dubbo.rpc.protocol.tri.call.SerializedRequest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.google.protobuf.ByteString;
import com.google.protobuf.BytesValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class XdsFaultExecutorTest {
    @Test
    void cancellingAnAttemptReleasesTheActiveWaitWithoutDispatchingOrBorrowingAnotherPermit() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        URL url = URL.valueOf(
                "tri://localhost/active-wait?actives=1&async=true&timeout=5000", framework.newApplication());
        Invoker<?> target = mock(Invoker.class);
        when(target.getUrl()).thenReturn(url);
        ActiveLimitFilter filter = new ActiveLimitFilter();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        RpcStatus.beginCount(url, "chat");
        try (XdsFaultExecutor executor = new XdsFaultExecutor()) {
            AsyncRpcResult result = (AsyncRpcResult) executor.invoke(
                    url,
                    invocation(MethodDescriptor.RpcType.UNARY, null),
                    Collections.emptyList(),
                    Collections.emptyMap(),
                    attempt -> {
                        entered.countDown();
                        try {
                            return filter.invoke(target, attempt);
                        } catch (RpcException failure) {
                            filter.onError(failure, target, attempt);
                            throw failure;
                        } finally {
                            exited.countDown();
                        }
                    });
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertFalse(exited.await(50, TimeUnit.MILLISECONDS));
            assertTrue(result.getResponseFuture().cancel(false));
            assertTrue(exited.await(2, TimeUnit.SECONDS));
            assertEquals(1, RpcStatus.getStatus(url, "chat").getActive());
            verify(target, never()).invoke(any());
        } finally {
            RpcStatus.endCount(url, "chat", 0, true);
            framework.destroy();
        }
    }

    @Test
    void readinessAdmissionIsBoundedAndOneReferenceCloseDoesNotCancelAnother() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        try (XdsFaultExecutor first = new XdsFaultExecutor();
                XdsFaultExecutor second = new XdsFaultExecutor()) {
            URL url = URL.valueOf("tri://localhost/test?async=true", framework.newApplication());
            List<CompletableFuture<AppResponse>> calls = new ArrayList<>();
            for (int i = 0; i < XdsExecutionPool.REFERENCE_CALLS; i++) {
                RpcInvocation invocation = invocation(MethodDescriptor.RpcType.UNARY, null);
                calls.add(((AsyncRpcResult) first.invoke(
                                url, invocation, Collections.emptyList(), Collections.emptyMap(), ignored -> null))
                        .getResponseFuture());
            }
            assertEquals(
                    TriRpcStatus.Code.RESOURCE_EXHAUSTED,
                    TriRpcStatus.getStatus(assertThrows(
                                    RuntimeException.class,
                                    () -> first.invoke(
                                            url,
                                            invocation(MethodDescriptor.RpcType.UNARY, null),
                                            Collections.emptyList(),
                                            Collections.emptyMap(),
                                            ignored -> null)))
                            .code);
            first.close();
            AsyncRpcResult independent = (AsyncRpcResult) second.invoke(
                    url,
                    invocation(MethodDescriptor.RpcType.UNARY, null),
                    Collections.emptyList(),
                    Collections.emptyMap(),
                    ignored -> new AppResponse("independent"));
            assertEquals(
                    "independent",
                    independent.getResponseFuture().get(3, TimeUnit.SECONDS).getValue());
            for (CompletableFuture<AppResponse> call : calls) {
                assertEquals(
                        TriRpcStatus.Code.CANCELLED,
                        TriRpcStatus.getStatus(call.get(3, TimeUnit.SECONDS).getException()).code);
            }
            XdsExecutionPoolTest.await(() -> first.snapshot().active == 0);
            assertEquals(0, first.snapshot().pending);
            assertEquals(0, first.snapshot().timers);
        } finally {
            framework.destroy();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void streamTerminationAndReferenceCloseShareOneCleanupTask(boolean closeFirst) throws Exception {
        FrameworkModel framework = new FrameworkModel();
        CountDownLatch entered = new CountDownLatch(XdsExecutionPool.REFERENCE_WORKERS);
        CountDownLatch resume = new CountDownLatch(1);
        try (XdsExecutionPool.Lease lease = XdsExecutionPool.acquire();
                XdsFaultExecutor executor = new XdsFaultExecutor(lease)) {
            URL url = URL.valueOf("tri://localhost/test?async=true", framework.newApplication());
            StreamObserver<Object> response = mock(StreamObserver.class);
            RpcInvocation invocation = invocation(MethodDescriptor.RpcType.SERVER_STREAM, response);
            CancellationContext lifecycle =
                    (CancellationContext) invocation.get(TripleInvoker.STREAM_CANCELLATION_ATTRIBUTE);
            executor.invoke(
                    url, invocation, Collections.emptyList(), Collections.emptyMap(), copy -> new AppResponse());
            XdsExecutionPoolTest.await(() -> {
                XdsExecutionPool.Snapshot snapshot = lease.snapshot();
                return snapshot.active == 1 && snapshot.timers == 0 && snapshot.workers == 0 && snapshot.pending == 0;
            });

            // Hold the workers so both termination sources see the same outstanding stream.
            try (XdsExecutionPool.Permit blocker = lease.admit()) {
                for (int i = 0; i < XdsExecutionPool.REFERENCE_WORKERS; i++) {
                    blocker.execute(() -> {
                        entered.countDown();
                        try {
                            resume.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
                }
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                if (closeFirst) executor.close();
                lifecycle.cancel(TriRpcStatus.UNAVAILABLE.asException());
                executor.close();
                assertEquals(1, lease.snapshot().pending);
                assertEquals(0, lease.snapshot().rejected);
            } finally {
                resume.countDown();
            }
            XdsExecutionPoolTest.await(() -> lease.snapshot().active == 0);
            TriRpcStatus.Code expected = closeFirst ? TriRpcStatus.Code.CANCELLED : TriRpcStatus.Code.UNAVAILABLE;
            verify(response).onError(argThat(error -> TriRpcStatus.getStatus(error).code == expected));
            verifyNoMoreInteractions(response);
        } finally {
            framework.destroy();
        }
    }

    @Test
    void serverStreamInitialRequestIsEncodedAndBudgetIsHeldUntilCancelledDispatchReallyExits() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch terminal = new CountDownLatch(1);
        try (XdsFaultExecutor executor = new XdsFaultExecutor()) {
            URL url = URL.valueOf("tri://localhost/test?async=true", framework.newApplication());
            StreamObserver<Object> response = mock(StreamObserver.class);
            doAnswer(ignored -> {
                        terminal.countDown();
                        return null;
                    })
                    .when(response)
                    .onError(any());
            RpcInvocation invocation = invocation(MethodDescriptor.RpcType.SERVER_STREAM, response);
            executor.invoke(url, invocation, Collections.emptyList(), Collections.emptyMap(), copy -> {
                assertInstanceOf(SerializedRequest.class, copy.getArguments()[0]);
                entered.countDown();
                try {
                    assertTrue(release.await(3, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                    throw new AssertionError(error);
                }
                return new AppResponse();
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertTrue(executor.snapshot().bytes >= 1024 * 1024);
            executor.close();
            assertTrue(terminal.await(3, TimeUnit.SECONDS));
            assertTrue(executor.snapshot().active > 0);
            assertTrue(
                    executor.snapshot().bytes >= 1024 * 1024,
                    "Running serialization/dispatch still retains the encoded request");
            release.countDown();
            XdsExecutionPoolTest.await(() -> executor.snapshot().active == 0 && executor.snapshot().bytes == 0);
            verify(response, times(1)).onError(any());
            verify(response, never()).onCompleted();
        } finally {
            release.countDown();
            framework.destroy();
        }
    }

    @Test
    void sharedFaultAndRetryExecutorsUseOneReferenceAdmissionAndByteBudget() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        try (XdsExecutionPool.Lease lease = XdsExecutionPool.acquire();
                XdsFaultExecutor faults = new XdsFaultExecutor(lease);
                XdsRetryExecutor retries = new XdsRetryExecutor(lease)) {
            URL url = URL.valueOf("tri://localhost/test?async=true", framework.newApplication());
            for (int i = 0; i < XdsExecutionPool.REFERENCE_CALLS - 1; i++) {
                retries.newCall(
                        invocation(MethodDescriptor.RpcType.UNARY, null),
                        XdsRetryPolicy.parse(
                                io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RetryPolicy.newBuilder()
                                        .setRetryOn("unavailable")
                                        .build()),
                        ignored -> null);
            }
            AsyncRpcResult held = (AsyncRpcResult) faults.invoke(
                    url,
                    invocation(MethodDescriptor.RpcType.UNARY, null),
                    Collections.emptyList(),
                    Collections.emptyMap(),
                    ignored -> null);
            assertEquals(1, XdsExecutionPool.snapshot().owners);
            assertEquals(XdsExecutionPool.REFERENCE_CALLS, faults.snapshot().active);
            assertEquals(faults.snapshot().active, retries.snapshot().active);
            assertEquals(
                    TriRpcStatus.Code.RESOURCE_EXHAUSTED,
                    TriRpcStatus.getStatus(assertThrows(
                                    RuntimeException.class,
                                    () -> faults.invoke(
                                            url,
                                            invocation(MethodDescriptor.RpcType.UNARY, null),
                                            Collections.emptyList(),
                                            Collections.emptyMap(),
                                            ignored -> null)))
                            .code);
            faults.close();
            assertEquals(
                    TriRpcStatus.Code.CANCELLED,
                    TriRpcStatus.getStatus(held.getResponseFuture()
                                    .get(3, TimeUnit.SECONDS)
                                    .getException())
                            .code);
            retries.close();
            XdsExecutionPoolTest.await(() -> lease.snapshot().active == 0);
        } finally {
            framework.destroy();
        }
    }

    @Test
    void deadlinePurgesDispatchAndEncodedBytesEvenWhenBothReferenceWorkersAreBlocked() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch terminal = new CountDownLatch(1);
        List<XdsExecutionPool.Permit> blockers = new ArrayList<>();
        try (XdsExecutionPool.Lease lease = XdsExecutionPool.acquire();
                XdsFaultExecutor executor = new XdsFaultExecutor(lease)) {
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
                URL url = URL.valueOf("tri://localhost/test?async=true", framework.newApplication());
                ClientResponseObserver<Object, Object> response = mock(ClientResponseObserver.class);
                doAnswer(ignored -> {
                            assertTrue(Thread.currentThread().getName().startsWith("dubbo-xds-worker"));
                            terminal.countDown();
                            return null;
                        })
                        .when(response)
                        .onError(any());
                RpcInvocation invocation = invocation(MethodDescriptor.RpcType.SERVER_STREAM, response);
                invocation.put(
                        org.apache.dubbo.rpc.TimeoutCountDown.CALL_ATTRIBUTE,
                        org.apache.dubbo.rpc.TimeoutCountDown.newCountDown(100, TimeUnit.MILLISECONDS));
                java.util.concurrent.atomic.AtomicInteger dispatched = new java.util.concurrent.atomic.AtomicInteger();
                executor.invoke(url, invocation, Collections.emptyList(), Collections.emptyMap(), copy -> {
                    dispatched.incrementAndGet();
                    return new AppResponse();
                });
                verify(response).beforeStart(any());
                assertEquals(0, executor.snapshot().bytes, "Queued encoding has not allocated any message bytes");
                XdsExecutionPoolTest.await(() -> executor.snapshot().timers == 0 && executor.snapshot().bytes == 0);
                assertEquals(1, executor.snapshot().pending, "Only terminal delivery remains queued");
                assertEquals(0, dispatched.get());
                assertEquals(1, terminal.getCount(), "The timer must not execute an application callback");
                release.countDown();
                assertTrue(terminal.await(3, TimeUnit.SECONDS));
                assertEquals(0, dispatched.get());
                verify(response)
                        .onError(argThat(
                                error -> TriRpcStatus.getStatus(error).code == TriRpcStatus.Code.DEADLINE_EXCEEDED));
            } finally {
                release.countDown();
                blockers.forEach(XdsExecutionPool.Permit::close);
            }
            XdsExecutionPoolTest.await(() -> lease.snapshot().active == 0);
        } finally {
            release.countDown();
            framework.destroy();
        }
    }

    @Test
    void sourceCancellationDoesNotRunApplicationCompletionOnTheSharedTimer() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> callbackThread =
                new java.util.concurrent.atomic.AtomicReference<>();
        try (XdsFaultExecutor executor = new XdsFaultExecutor();
                XdsFaultExecutor independent = new XdsFaultExecutor()) {
            try {
                URL url = URL.valueOf("tri://localhost/test?async=true", framework.newApplication());
                CompletableFuture<AppResponse> source = new CompletableFuture<>();
                source.whenComplete((response, error) -> {
                    callbackThread.set(Thread.currentThread().getName());
                    entered.countDown();
                    try {
                        assertTrue(release.await(3, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        throw new AssertionError(interrupted);
                    }
                });
                RpcInvocation invocation = invocation(MethodDescriptor.RpcType.UNARY, null);
                invocation.put(
                        org.apache.dubbo.rpc.TimeoutCountDown.CALL_ATTRIBUTE,
                        org.apache.dubbo.rpc.TimeoutCountDown.newCountDown(100, TimeUnit.MILLISECONDS));
                AsyncRpcResult first = (AsyncRpcResult) executor.invoke(
                        url,
                        invocation,
                        Collections.emptyList(),
                        Collections.emptyMap(),
                        copy -> new AsyncRpcResult(source, copy));
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertTrue(callbackThread.get().startsWith("dubbo-xds-worker"));
                executor.close();
                assertEquals(1, executor.snapshot().active);
                RpcInvocation secondInvocation = invocation(MethodDescriptor.RpcType.UNARY, null);
                secondInvocation.put(
                        org.apache.dubbo.rpc.TimeoutCountDown.CALL_ATTRIBUTE,
                        org.apache.dubbo.rpc.TimeoutCountDown.newCountDown(20, TimeUnit.MILLISECONDS));
                AsyncRpcResult second = (AsyncRpcResult) independent.invoke(
                        url, secondInvocation, Collections.emptyList(), Collections.emptyMap(), ignored -> null);
                assertEquals(
                        TriRpcStatus.Code.DEADLINE_EXCEEDED,
                        TriRpcStatus.getStatus(second.getResponseFuture()
                                        .get(1, TimeUnit.SECONDS)
                                        .getException())
                                .code);
                release.countDown();
                assertEquals(
                        TriRpcStatus.Code.DEADLINE_EXCEEDED,
                        TriRpcStatus.getStatus(first.getResponseFuture()
                                        .get(3, TimeUnit.SECONDS)
                                        .getException())
                                .code);
            } finally {
                release.countDown();
            }
            XdsExecutionPoolTest.await(() -> executor.snapshot().active == 0);
        } finally {
            release.countDown();
            framework.destroy();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void initialCodecIsTimedRegisteredAndDoesNotBlockReferenceCloseOrReleaseItsWorkerEarly(boolean expire)
            throws Exception {
        FrameworkModel framework = new FrameworkModel();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch terminal = new CountDownLatch(1);
        java.util.concurrent.ExecutorService caller = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (XdsFaultExecutor executor = new XdsFaultExecutor()) {
            URL url = URL.valueOf("tri://localhost/test?async=true", framework.newApplication());
            StreamObserver<Object> response = mock(StreamObserver.class);
            doAnswer(args -> {
                        assertTrue(Thread.currentThread().getName().startsWith("dubbo-xds-worker"));
                        terminal.countDown();
                        return null;
                    })
                    .when(response)
                    .onError(any());
            org.apache.dubbo.rpc.model.Pack pack = new org.apache.dubbo.rpc.model.Pack() {
                public byte[] pack(Object value) {
                    throw new AssertionError("Unbounded codec path");
                }

                public void pack(Object value, java.io.OutputStream out) throws Exception {
                    assertTrue(Thread.currentThread().getName().startsWith("dubbo-xds-worker"));
                    out.write(new byte[8192]);
                    entered.countDown();
                    assertTrue(release.await(3, TimeUnit.SECONDS));
                    out.write(1); // Cancellation must abort further allocation, not revive dispatch.
                }
            };
            RpcInvocation invocation = invocation(MethodDescriptor.RpcType.SERVER_STREAM, response, pack);
            java.util.concurrent.atomic.AtomicInteger dispatched = new java.util.concurrent.atomic.AtomicInteger();
            caller.submit(() -> {
                        invocation.put(
                                org.apache.dubbo.rpc.TimeoutCountDown.CALL_ATTRIBUTE,
                                org.apache.dubbo.rpc.TimeoutCountDown.newCountDown(
                                        expire ? 150 : 60000, TimeUnit.MILLISECONDS));
                        return executor.invoke(
                                url, invocation, Collections.emptyList(), Collections.emptyMap(), copy -> {
                                    dispatched.incrementAndGet();
                                    return new AppResponse();
                                });
                    })
                    .get(250, TimeUnit.MILLISECONDS);
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            if (!expire) {
                assertEquals(1, executor.snapshot().timers);
                caller.submit(executor::close).get(250, TimeUnit.MILLISECONDS);
            }
            assertTrue(terminal.await(1, TimeUnit.SECONDS), "Cancellation must not wait for the running codec");
            verify(response)
                    .onError(argThat(error -> TriRpcStatus.getStatus(error).code
                            == (expire ? TriRpcStatus.Code.DEADLINE_EXCEEDED : TriRpcStatus.Code.CANCELLED)));
            caller.submit(executor::close).get(250, TimeUnit.MILLISECONDS);
            XdsExecutionPoolTest.await(() -> executor.snapshot().pending == 0 && executor.snapshot().workers == 1);
            assertEquals(1, executor.snapshot().active);
            assertEquals(1, executor.snapshot().workers);
            assertEquals(8192, executor.snapshot().bytes);
            assertEquals(0, executor.snapshot().pending);
            assertEquals(0, executor.snapshot().timers);
            release.countDown();
            XdsExecutionPoolTest.await(() -> executor.snapshot().active == 0 && executor.snapshot().bytes == 0);
            assertEquals(0, dispatched.get());
            verify(response, times(1)).onError(any());
        } finally {
            release.countDown();
            caller.shutdownNow();
            assertTrue(caller.awaitTermination(3, TimeUnit.SECONDS));
            framework.destroy();
        }
    }

    @Test
    void initialOversizedEncodingStopsDuringWritesAndRecyclesCallSlot() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        CountDownLatch terminal = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger written = new java.util.concurrent.atomic.AtomicInteger();
        try (XdsFaultExecutor executor = new XdsFaultExecutor()) {
            URL url = URL.valueOf("tri://localhost/test?async=true", framework.newApplication());
            StreamObserver<Object> response = mock(StreamObserver.class);
            doAnswer(args -> {
                        terminal.countDown();
                        return null;
                    })
                    .when(response)
                    .onError(any());
            org.apache.dubbo.rpc.model.Pack pack = new org.apache.dubbo.rpc.model.Pack() {
                public byte[] pack(Object value) {
                    throw new AssertionError("Unbounded encoding");
                }

                public void pack(Object value, java.io.OutputStream out) throws Exception {
                    byte[] chunk = new byte[8192];
                    for (int i = 0; i < 10000; i++) {
                        out.write(chunk);
                        written.incrementAndGet();
                        assertTrue(executor.snapshot().bytes <= XdsBufferBudget.CALL_BYTES);
                    }
                }
            };
            executor.invoke(
                    url,
                    invocation(MethodDescriptor.RpcType.SERVER_STREAM, response, pack),
                    Collections.emptyList(),
                    Collections.emptyMap(),
                    copy -> {
                        throw new AssertionError("Oversized dispatch");
                    });
            assertTrue(terminal.await(3, TimeUnit.SECONDS));
            assertEquals(512, written.get());
            verify(response)
                    .onError(argThat(
                            error -> TriRpcStatus.getStatus(error).code == TriRpcStatus.Code.RESOURCE_EXHAUSTED));
            XdsExecutionPoolTest.await(() -> executor.snapshot().active == 0 && executor.snapshot().bytes == 0);
        } finally {
            framework.destroy();
        }
    }

    private static RpcInvocation invocation(MethodDescriptor.RpcType type, StreamObserver<?> response) {
        return invocation(type, response, value -> ((BytesValue) value).toByteArray());
    }

    private static RpcInvocation invocation(
            MethodDescriptor.RpcType type, StreamObserver<?> response, org.apache.dubbo.rpc.model.Pack requestPack) {
        Class<?>[] parameters = type == MethodDescriptor.RpcType.SERVER_STREAM
                ? new Class<?>[] {BytesValue.class, StreamObserver.class}
                : new Class<?>[] {BytesValue.class};
        Object[] arguments = type == MethodDescriptor.RpcType.SERVER_STREAM
                ? new Object[] {BytesValue.of(ByteString.copyFrom(new byte[1024 * 1024])), response}
                : new Object[] {BytesValue.getDefaultInstance()};
        RpcInvocation invocation = new RpcInvocation();
        invocation.setMethodName("chat");
        invocation.setParameterTypes(parameters);
        invocation.setArguments(arguments);
        ConsumerModel consumer = mock(ConsumerModel.class);
        ServiceDescriptor service = mock(ServiceDescriptor.class);
        when(consumer.getServiceModel()).thenReturn(service);
        StubMethodDescriptor descriptor = new StubMethodDescriptor(
                "chat",
                BytesValue.class,
                BytesValue.class,
                type,
                requestPack,
                value -> ((BytesValue) value).toByteArray(),
                BytesValue::parseFrom,
                BytesValue::parseFrom);
        when(service.getMethod(eq("chat"), any(Class[].class))).thenReturn(descriptor);
        invocation.setServiceModel(consumer);
        invocation.put(
                org.apache.dubbo.rpc.TimeoutCountDown.CALL_ATTRIBUTE,
                org.apache.dubbo.rpc.TimeoutCountDown.newCountDown(1, TimeUnit.DAYS));
        if (response != null) invocation.put(TripleInvoker.STREAM_CANCELLATION_ATTRIBUTE, new CancellationContext());
        return invocation;
    }
}

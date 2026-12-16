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
import org.apache.dubbo.common.stream.ClientCallStreamObserver;
import org.apache.dubbo.common.stream.StreamObserver;
import org.apache.dubbo.rpc.CancellationContext;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.ReflectionMethodDescriptor;
import org.apache.dubbo.rpc.model.StubMethodDescriptor;
import org.apache.dubbo.rpc.protocol.tri.TripleRequestPacker;
import org.apache.dubbo.rpc.protocol.tri.call.SerializedRequest;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.google.protobuf.ByteString;
import com.google.protobuf.BytesValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class XdsDeferredStreamTest {
    @Test
    void backpressureFlushesOneEncodedMessagePerReadyAndPreservesHalfCloseOrder() throws Exception {
        PackableMethod packer = mock(PackableMethod.class);
        doAnswer(args -> {
                    ((java.io.OutputStream) args.getArgument(1)).write(new byte[1024 * 1024]);
                    return null;
                })
                .when(packer)
                .packRequest(any(), any());
        Gate gate = new Gate(packer);
        gate.stream.writer.onNext(new Object());
        gate.stream.writer.request(2);
        gate.stream.writer.onNext(new Object());
        gate.stream.writer.onCompleted();
        assertEquals(2 * 1024 * 1024, gate.budget.bytes());
        gate.bind(false, true);
        gate.stream.startRequest();
        assertTrue(gate.sent.isEmpty());
        gate.ready();
        assertEquals(Arrays.asList("message", "request:2"), gate.sent);
        assertEquals(1024 * 1024, gate.budget.bytes());
        gate.ready();
        assertEquals(Arrays.asList("message", "request:2", "message", "halfClose"), gate.sent);
        assertEquals(0, gate.budget.bytes());
        verify(packer, times(2)).packRequest(any(), any());
        gate.stream.onCompleted();
        gate.stream.onError(new Exception());
        assertEquals(1, gate.terminals.get());
        assertEquals(0, XdsBufferBudget.processBytes());
    }

    @Test
    void halfCloseDuringCancellationDoesNotSendAnotherTerminal() {
        Gate gate = new Gate(mock(PackableMethod.class));
        ClientCallStreamObserver<Object> downstream = mock(ClientCallStreamObserver.class);
        // The bridge is closed before cancellation reaches the downstream writer. Force the
        // other terminal signal into that window, before the adapter marks itself terminated.
        doAnswer(ignored -> {
                    gate.stream.writer.onCompleted();
                    return null;
                })
                .when(downstream)
                .onError(any());
        gate.stream.beforeStart(downstream);
        gate.stream.startRequest();
        Throwable failure = TriRpcStatus.CANCELLED.asException();
        gate.stream.writer.onError(failure);

        verify(downstream).onError(failure);
        verify(downstream, never()).onCompleted();
        assertSame(failure, gate.error.get());
        assertEquals(1, gate.terminals.get());
    }

    @Test
    void remoteCompletionAllowsLateHalfCloseButRejectsNewMessages() {
        Gate gate = new Gate(mock(PackableMethod.class));
        gate.bind(true, false);
        gate.stream.startRequest();
        gate.stream.onCompleted();
        assertThrows(IllegalStateException.class, () -> gate.stream.writer.onNext("late"));
        gate.stream.writer.onCompleted();

        assertTrue(gate.sent.isEmpty());
        assertEquals(1, gate.terminals.get());
        assertNull(gate.error.get());
    }

    @Test
    void overflowAndCancellationClearBytesAndDeliverOnlyOneTerminal() throws Exception {
        for (int kind = 0; kind < 4; kind++) {
            PackableMethod packer = mock(PackableMethod.class);
            doAnswer(args -> {
                        ((java.io.OutputStream) args.getArgument(1)).write(new byte[2 * 1024 * 1024]);
                        return null;
                    })
                    .when(packer)
                    .packRequest(any(), any());
            Gate gate = new Gate(packer);
            gate.stream.writer.onNext(new Object());
            gate.stream.writer.onNext(new Object());
            assertEquals(XdsBufferBudget.CALL_BYTES, gate.budget.bytes());
            if (kind == 0) gate.stream.writer.onNext(new Object());
            else if (kind == 1) gate.stream.writer.onError(TriRpcStatus.CANCELLED.asException());
            else if (kind == 2) gate.stream.onError(TriRpcStatus.DEADLINE_EXCEEDED.asException());
            else gate.lifecycle.cancel(TriRpcStatus.CANCELLED.asException());
            assertEquals(0, gate.budget.bytes());
            if (kind != 3) {
                assertEquals(1, gate.terminals.get());
                assertEquals(
                        kind == 0
                                ? TriRpcStatus.Code.RESOURCE_EXHAUSTED
                                : kind == 2 ? TriRpcStatus.Code.DEADLINE_EXCEEDED : TriRpcStatus.Code.CANCELLED,
                        TriRpcStatus.getStatus(gate.error.get()).code);
            }
            gate.stream.onError(TriRpcStatus.CANCELLED.asException());
            gate.stream.onCompleted();
            gate.bind(true, false);
            gate.stream.startRequest();
            assertTrue(gate.sent.isEmpty());
            assertEquals(1, gate.terminals.get());
        }
        assertEquals(0, XdsBufferBudget.processBytes());
    }

    @Test
    void controlOperationsHaveTheirOwn128EntryBoundAndReadyWritesDoNotBuffer() throws Exception {
        PackableMethod packer = mock(PackableMethod.class);
        Gate gate = new Gate(packer);
        for (int i = 0; i < XdsDeferredStream.MAX_OPERATIONS; i++) gate.stream.writer.request(1);
        assertEquals(0, gate.terminals.get());
        gate.stream.writer.request(1);
        assertEquals(1, gate.terminals.get());
        assertEquals(TriRpcStatus.Code.RESOURCE_EXHAUSTED, TriRpcStatus.getStatus(gate.error.get()).code);
        verifyNoInteractions(packer);
        Gate ready = new Gate(packer);
        ready.bind(true, false);
        ready.stream.startRequest();
        ready.stream.writer.onNext(new Object());
        assertEquals(0, ready.budget.bytes());
        assertEquals(Arrays.asList("raw"), ready.sent);
        verifyNoInteractions(packer);
        ready.stream.onCompleted();
    }

    @ParameterizedTest
    @ValueSource(ints = {1024, 4 * 1024 * 1024})
    void doubleDeferredGateRebuffersTheMarkerWithoutSerializingAgain(int size) throws Exception {
        PackableMethod packer = mock(PackableMethod.class);
        doAnswer(args -> {
                    ((java.io.OutputStream) args.getArgument(1)).write(new byte[size]);
                    return null;
                })
                .when(packer)
                .packRequest(any(), any());
        Gate outer = new Gate(packer);
        XdsDeferredStream inner = new XdsDeferredStream(outer.stream, outer.lifecycle, packer, outer.budget);
        outer.stream.prepare();
        inner.prepare(); // Bind outer to inner's writer, just as the two xDS gates do.
        outer.stream.writer.onNext(new Object());
        assertEquals(size, outer.budget.bytes());
        ClientCallStreamObserver<Object> actual = mock(ClientCallStreamObserver.class);
        AtomicBoolean ready = new AtomicBoolean();
        AtomicInteger probes = new AtomicInteger();
        // Outer sees ready, then the inner gate observes a loss of readiness and queues the marker.
        when(actual.isReady()).thenAnswer(ignored -> ready.get() || probes.getAndIncrement() == 0);
        AtomicReference<Runnable> handler = new AtomicReference<>();
        doAnswer(args -> {
                    handler.set(args.getArgument(0));
                    return null;
                })
                .when(actual)
                .setOnReadyHandler(any());
        inner.beforeStart(actual);
        inner.startRequest();
        assertEquals(size, outer.budget.bytes());
        verify(actual, never()).onNext(any());
        verify(packer, times(1)).packRequest(any(), any());
        ready.set(true);
        handler.get().run();
        verify(actual).onNext(isA(SerializedRequest.class));
        verify(packer, times(1)).packRequest(any(), any());
        assertEquals(0, outer.budget.bytes());
        inner.onCompleted();
        assertEquals(1, outer.terminals.get());
    }

    @Test
    void actualPojoAndIdlCodecsRejectOversizedMessagesByEncodedLength() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        try {
            URL url = URL.valueOf("tri://localhost:50051/test?serialization=hessian2", framework.newApplication());
            // DefaultMultipleSerialization serializes with a null URL, so Hessian2 checks the default framework's
            // allow list, not the one of the framework above. Run alone, the framework above is the first live
            // FrameworkModel and therefore becomes the default one; once an earlier test in the same JVM has
            // created the default framework, it is a different instance and rejects Payload in STRICT mode.
            FrameworkModel.defaultModel()
                    .getBeanFactory()
                    .getBean(org.apache.dubbo.common.utils.SerializeSecurityManager.class)
                    .addToAllowed(Payload.class.getName());
            MethodDescriptor pojo =
                    new ReflectionMethodDescriptor(Service.class.getMethod("chat", StreamObserver.class));
            PackableMethod pojoPacker = TripleRequestPacker.create(url, pojo);
            Gate small = new Gate(pojoPacker);
            small.stream.writer.onNext(new Payload("small"));
            assertTrue(small.budget.bytes() > 0);
            small.stream.onCompleted();
            Gate large = new Gate(pojoPacker);
            large.stream.writer.onNext(
                    new Payload(new String(new char[(int) XdsBufferBudget.CALL_BYTES + 1024]).replace('\0', 'x')));
            assertEquals(TriRpcStatus.Code.RESOURCE_EXHAUSTED, TriRpcStatus.getStatus(large.error.get()).code);
            assertEquals(0, large.budget.bytes());
            StubMethodDescriptor idl = new StubMethodDescriptor(
                    "chat",
                    BytesValue.class,
                    BytesValue.class,
                    MethodDescriptor.RpcType.BI_STREAM,
                    value -> ((BytesValue) value).toByteArray(),
                    value -> ((BytesValue) value).toByteArray(),
                    BytesValue::parseFrom,
                    BytesValue::parseFrom);
            assertSame(idl, TripleRequestPacker.create(url, idl));
            Gate idlGate = new Gate(idl);
            idlGate.stream.writer.onNext(
                    BytesValue.of(ByteString.copyFrom(new byte[(int) XdsBufferBudget.CALL_BYTES])));
            assertEquals(TriRpcStatus.Code.RESOURCE_EXHAUSTED, TriRpcStatus.getStatus(idlGate.error.get()).code);
            assertEquals(0, XdsBufferBudget.processBytes());
            Gate opaque = new Gate(TripleRequestPacker.create(url.addParameter("serialization", "fastjson2"), pojo));
            opaque.stream.writer.onNext(new Payload("small"));
            assertEquals(
                    TriRpcStatus.Code.RESOURCE_EXHAUSTED,
                    TriRpcStatus.getStatus(opaque.error.get()).code,
                    "A byte-array JSONB serializer must be rejected before whole-object allocation");
            assertEquals(0, XdsBufferBudget.processBytes());
        } finally {
            framework.destroy();
        }
    }

    @Test
    void manualFlowCompressionAndReadinessArePreservedAcrossBinding() throws Exception {
        PackableMethod packer = mock(PackableMethod.class);
        doAnswer(args -> {
                    ((java.io.OutputStream) args.getArgument(1)).write(new byte[17]);
                    return null;
                })
                .when(packer)
                .packRequest(any(), any());
        Gate gate = new Gate(packer);
        gate.stream.writer.disableAutoRequestWithInitial(3);
        gate.stream.writer.setCompression("gzip");
        gate.stream.writer.onNext(new Object());
        gate.stream.writer.request(2);
        gate.stream.writer.onCompleted();
        AtomicInteger callbacks = new AtomicInteger();
        gate.stream.writer.setOnReadyHandler(callbacks::incrementAndGet);
        ClientCallStreamObserver<Object> actual = mock(ClientCallStreamObserver.class);
        when(actual.isReady()).thenReturn(true);
        AtomicReference<Runnable> ready = new AtomicReference<>();
        doAnswer(args -> {
                    ready.set(args.getArgument(0));
                    return null;
                })
                .when(actual)
                .setOnReadyHandler(any());
        gate.stream.beforeStart(actual);
        assertFalse(gate.stream.writer.isAutoRequestEnabled());
        verify(actual).disableAutoRequestWithInitial(3);
        verify(actual).setCompression("gzip");
        verify(actual, never()).onNext(any());
        ready.get().run();
        org.mockito.InOrder order = inOrder(actual);
        order.verify(actual).onNext(isA(SerializedRequest.class));
        order.verify(actual).request(2);
        order.verify(actual).onCompleted();
        assertEquals(1, callbacks.get());
        assertEquals(0, gate.budget.bytes());
        gate.stream.onCompleted();
        ready.get().run();
        assertEquals(1, callbacks.get());
        assertFalse(gate.stream.writer.isReady());
    }

    @Test
    void encodingAndDownstreamFailuresReleaseEveryQueuedReservation() throws Exception {
        PackableMethod broken = mock(PackableMethod.class);
        doThrow(new IllegalArgumentException("encoding failed")).when(broken).packRequest(any(), any());
        Gate encoding = new Gate(broken);
        encoding.stream.writer.onNext(new Object());
        assertEquals(1, encoding.terminals.get());
        assertEquals(0, encoding.budget.bytes());
        PackableMethod packer = mock(PackableMethod.class);
        doAnswer(args -> {
                    ((java.io.OutputStream) args.getArgument(1)).write(new byte[17]);
                    return null;
                })
                .when(packer)
                .packRequest(any(), any());
        Gate transport = new Gate(packer);
        transport.stream.writer.onNext(new Object());
        transport.stream.writer.onNext(new Object());
        ClientCallStreamObserver<Object> actual = mock(ClientCallStreamObserver.class);
        when(actual.isReady()).thenReturn(true);
        doThrow(new IllegalStateException("write failed")).when(actual).onNext(any());
        transport.stream.beforeStart(actual);
        transport.stream.startRequest();
        assertEquals(1, transport.terminals.get());
        assertEquals(0, transport.budget.bytes());
        verify(actual, times(1)).onNext(any());
        assertEquals(0, XdsBufferBudget.processBytes());
    }

    @Test
    void cancellationPurgesQueuedBytesButRetainsTheInFlightWriteUntilItExits() throws Exception {
        PackableMethod packer = mock(PackableMethod.class);
        doAnswer(args -> {
                    ((java.io.OutputStream) args.getArgument(1)).write(new byte[17]);
                    return null;
                })
                .when(packer)
                .packRequest(any(), any());
        Gate gate = new Gate(packer);
        gate.stream.writer.onNext(new Object());
        gate.stream.writer.onNext(new Object());
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        ClientCallStreamObserver<Object> actual = mock(ClientCallStreamObserver.class);
        when(actual.isReady()).thenReturn(true);
        doAnswer(ignored -> {
                    entered.countDown();
                    assertTrue(release.await(3, java.util.concurrent.TimeUnit.SECONDS));
                    return null;
                })
                .when(actual)
                .onNext(any());
        gate.stream.beforeStart(actual);
        try {
            java.util.concurrent.Future<?> drain = worker.submit(gate.stream::startRequest);
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
            gate.stream.writer.cancel(TriRpcStatus.CANCELLED.asException());
            assertEquals(17, gate.budget.bytes(), "Only the in-flight immutable request remains retained");
            assertEquals(1, gate.terminals.get());
            release.countDown();
            drain.get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(0, gate.budget.bytes());
            verify(actual, times(1)).onNext(any());
        } finally {
            release.countDown();
            gate.stream.onCompleted();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS));
        }
        assertEquals(0, XdsBufferBudget.processBytes());
    }

    @Test
    void cancellationRacingEncodingCannotLeaveAPojoOrReservationQueued() throws Exception {
        PackableMethod packer = mock(PackableMethod.class);
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        doAnswer(args -> {
                    entered.countDown();
                    assertTrue(release.await(3, java.util.concurrent.TimeUnit.SECONDS));
                    ((java.io.OutputStream) args.getArgument(1)).write(new byte[17]);
                    return null;
                })
                .when(packer)
                .packRequest(any(), any());
        Gate gate = new Gate(packer);
        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Future<?> encoding = workers.submit(() -> gate.stream.writer.onNext(new Object()));
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
            java.util.concurrent.Future<?> cancel =
                    workers.submit(() -> gate.lifecycle.cancel(TriRpcStatus.CANCELLED.asException()));
            cancel.get(1, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(0, gate.budget.bytes(), "Cancellation must not wait for the application encoder");
            assertFalse(encoding.isDone());
            release.countDown();
            encoding.get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(0, gate.budget.bytes());
            gate.bind(true, false);
            gate.stream.startRequest();
            assertTrue(gate.sent.isEmpty());
        } finally {
            release.countDown();
            gate.stream.onCompleted();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS));
        }
        assertEquals(0, XdsBufferBudget.processBytes());
    }

    @Test
    void productionDeferredEncodingUsesTheAdmittedWorkerAndRetainsQuotaThroughCancellation() throws Exception {
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService caller = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (XdsExecutionPool.Lease lease = XdsExecutionPool.acquire();
                XdsExecutionPool.Permit permit = lease.admit()) {
            PackableMethod method = mock(PackableMethod.class);
            doAnswer(args -> {
                        assertTrue(Thread.currentThread().getName().startsWith("dubbo-xds-worker"));
                        java.io.OutputStream out = args.getArgument(1);
                        out.write(new byte[8192]);
                        entered.countDown();
                        assertTrue(release.await(3, java.util.concurrent.TimeUnit.SECONDS));
                        out.write(1);
                        return null;
                    })
                    .when(method)
                    .packRequest(any(), any());
            CancellationContext lifecycle = new CancellationContext();
            XdsDeferredStream stream = new XdsDeferredStream(
                    mock(StreamObserver.class), lifecycle, () -> method, lease.buffers.newCall(), permit);
            try {
                java.util.concurrent.Future<?> encoding = caller.submit(() -> stream.writer.onNext(new Object()));
                assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
                lifecycle.cancel(TriRpcStatus.CANCELLED.asException());
                permit.close();
                assertEquals(8192, lease.snapshot().bytes);
                assertEquals(1, lease.snapshot().workers);
                assertEquals(1, lease.snapshot().active);
                assertFalse(encoding.isDone());
                release.countDown();
                encoding.get(3, java.util.concurrent.TimeUnit.SECONDS);
                XdsExecutionPoolTest.await(() -> lease.snapshot().active == 0 && lease.snapshot().bytes == 0);
                assertEquals(0, lease.snapshot().pending);
            } finally {
                release.countDown();
                stream.onCompleted();
            }
        } finally {
            release.countDown();
            caller.shutdownNow();
            assertTrue(caller.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void deferredBeforeStartCompressionSurvivesRealTripleStartAndManualReadyFlow() throws Exception {
        FrameworkModel owner = new FrameworkModel();
        FrameworkModel framework = mock(FrameworkModel.class);
        when(framework.getExtensionLoader(org.apache.dubbo.rpc.protocol.tri.compressor.Compressor.class))
                .thenReturn(owner.getExtensionLoader(org.apache.dubbo.rpc.protocol.tri.compressor.Compressor.class));
        try {
            PackableMethod packer = mock(PackableMethod.class);
            Gate gate = new Gate(packer);
            gate.stream.writer.setCompression("gzip");
            gate.stream.writer.disableAutoRequestWithInitial(3);
            AtomicInteger ready = new AtomicInteger();
            gate.stream.writer.setOnReadyHandler(ready::incrementAndGet);
            org.apache.dubbo.rpc.protocol.tri.stream.ClientStreamFactory factory =
                    mock(org.apache.dubbo.rpc.protocol.tri.stream.ClientStreamFactory.class);
            org.apache.dubbo.rpc.protocol.tri.stream.ClientStream transport =
                    mock(org.apache.dubbo.rpc.protocol.tri.stream.ClientStream.class);
            doReturn(java.util.Collections.singletonList(factory))
                    .when(framework)
                    .getActivateExtensions(org.apache.dubbo.rpc.protocol.tri.stream.ClientStreamFactory.class);
            when(factory.createClientStream(any(), any(), any(), any(), any())).thenReturn(transport);
            when(transport.isReady()).thenReturn(true);
            org.apache.dubbo.rpc.protocol.tri.call.TripleClientCall call =
                    new org.apache.dubbo.rpc.protocol.tri.call.TripleClientCall(
                            mock(org.apache.dubbo.remoting.api.connection.AbstractConnectionClient.class),
                            Runnable::run,
                            framework,
                            mock(org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue.class));
            org.apache.dubbo.rpc.protocol.tri.observer.ClientCallToObserverAdapter<Object> actual =
                    new org.apache.dubbo.rpc.protocol.tri.observer.ClientCallToObserverAdapter<>(call, true);
            org.apache.dubbo.rpc.protocol.tri.call.ObserverToClientCallListenerAdapter listener =
                    new org.apache.dubbo.rpc.protocol.tri.call.ObserverToClientCallListenerAdapter(gate.stream);
            listener.setRequestAdapter(actual);
            // This is TripleInvoker's actual order: beforeStart(adapter), then call.start(metadata, listener).
            gate.stream.beforeStart(actual);
            assertFalse(actual.isAutoRequestEnabled());
            org.apache.dubbo.rpc.protocol.tri.RequestMetadata metadata =
                    new org.apache.dubbo.rpc.protocol.tri.RequestMetadata();
            metadata.compressor = org.apache.dubbo.rpc.protocol.tri.compressor.Identity.IDENTITY;
            call.start(metadata, listener);
            assertEquals("gzip", metadata.compressor.getMessageEncoding());
            byte[] payload = new byte[] {1, 2, 3};
            byte[] decoded = new byte[3];
            try (java.util.zip.GZIPInputStream gzip = new java.util.zip.GZIPInputStream(
                    new java.io.ByteArrayInputStream(metadata.compressor.compress(payload)))) {
                assertEquals(3, gzip.read(decoded));
            }
            assertArrayEquals(payload, decoded);
            call.onStart();
            verify(transport).request(3);
            call.onReady();
            assertEquals(1, ready.get());
            assertTrue(gate.stream.writer.isReady());
            gate.stream.writer.request(2);
            verify(transport).request(2);
            call.onComplete(TriRpcStatus.OK, null, null, false);
            assertEquals(1, gate.terminals.get());
        } finally {
            owner.destroy();
        }
    }

    public interface Service {
        StreamObserver<Payload> chat(StreamObserver<Payload> response);
    }

    public static class Payload implements Serializable {
        private static final long serialVersionUID = 1L;
        public String value;

        public Payload() {}

        Payload(String value) {
            this.value = value;
        }
    }

    private static final class Gate {
        final CancellationContext lifecycle = new CancellationContext();
        final XdsBufferBudget.Call budget = new XdsBufferBudget.Reference().newCall();
        final AtomicInteger terminals = new AtomicInteger();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final AtomicBoolean ready = new AtomicBoolean();
        final AtomicReference<Runnable> onReady = new AtomicReference<>();
        final List<String> sent = new ArrayList<>();
        final XdsDeferredStream stream;

        Gate(PackableMethod packer) {
            stream = new XdsDeferredStream(
                    new StreamObserver<Object>() {
                        public void onNext(Object value) {}

                        public void onError(Throwable cause) {
                            error.set(cause);
                            terminals.incrementAndGet();
                        }

                        public void onCompleted() {
                            terminals.incrementAndGet();
                        }
                    },
                    lifecycle,
                    packer,
                    budget);
        }

        void bind(boolean initiallyReady, boolean stopAfterMessage) {
            ClientCallStreamObserver<Object> actual = mock(ClientCallStreamObserver.class);
            ready.set(initiallyReady);
            when(actual.isReady()).thenAnswer(ignored -> ready.get());
            doAnswer(args -> {
                        onReady.set(args.getArgument(0));
                        return null;
                    })
                    .when(actual)
                    .setOnReadyHandler(any());
            doAnswer(args -> {
                        sent.add(args.getArgument(0) instanceof SerializedRequest ? "message" : "raw");
                        if (stopAfterMessage) ready.set(false);
                        return null;
                    })
                    .when(actual)
                    .onNext(any());
            doAnswer(args -> {
                        sent.add("request:" + args.getArgument(0));
                        return null;
                    })
                    .when(actual)
                    .request(anyInt());
            doAnswer(args -> {
                        sent.add("halfClose");
                        return null;
                    })
                    .when(actual)
                    .onCompleted();
            stream.beforeStart(actual);
        }

        void ready() {
            ready.set(true);
            onReady.get().run();
        }
    }
}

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

import org.apache.dubbo.common.stream.ClientCallStreamObserver;
import org.apache.dubbo.common.stream.ClientResponseObserver;
import org.apache.dubbo.common.stream.StreamObserver;
import org.apache.dubbo.rpc.CancellationContext;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.protocol.tri.CancelableStreamObserver;
import org.apache.dubbo.rpc.protocol.tri.RequestMetadata;
import org.apache.dubbo.rpc.protocol.tri.call.ClientCall;
import org.apache.dubbo.rpc.protocol.tri.call.SerializedRequest;
import org.apache.dubbo.rpc.protocol.tri.observer.ClientCallToObserverAdapter;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Deferred writes retain only encoded bytes, bounded at call/reference/process scope. */
final class XdsDeferredStream extends CancelableStreamObserver<Object>
        implements ClientResponseObserver<Object, Object> {
    static final int MAX_OPERATIONS = 128;
    private final StreamObserver<Object> response;
    private final CancellationContext lifecycle;
    private final Supplier<PackableMethod> packer;
    private volatile PackableMethod requestPacker;
    private final XdsBufferBudget.Call budget;
    private final XdsExecutionPool.Permit execution;
    private final AtomicBoolean terminal = new AtomicBoolean();
    private final Object callbacks = new Object();
    private final Bridge bridge = new Bridge();
    final ClientCallToObserverAdapter<Object> writer = new ClientCallToObserverAdapter<>(bridge, true);

    XdsDeferredStream(
            StreamObserver<?> response,
            CancellationContext lifecycle,
            PackableMethod packer,
            XdsBufferBudget.Call budget) {
        this(response, lifecycle, () -> packer, budget, null);
    }

    @SuppressWarnings("unchecked")
    XdsDeferredStream(
            StreamObserver<?> response,
            CancellationContext lifecycle,
            Supplier<PackableMethod> packer,
            XdsBufferBudget.Call budget,
            XdsExecutionPool.Permit execution) {
        this.execution = execution;
        this.response = (StreamObserver<Object>) response;
        this.lifecycle = lifecycle;
        this.packer = packer;
        this.budget = budget;
        lifecycle.addListener(ignored -> bridge.close());
    }

    private PackableMethod packer() {
        if (requestPacker == null) requestPacker = packer.get();
        return requestPacker;
    }

    XdsBufferBudget.Reservation encodeInitial(Object message, BooleanSupplier cancelled) throws Exception {
        return budget.encode(packer(), message, cancelled);
    }

    @SuppressWarnings("unchecked")
    void prepare() {
        synchronized (callbacks) {
            if (terminal.get()) return;
            if (response instanceof CancelableStreamObserver) {
                ((CancelableStreamObserver<Object>) response).setCancellationContext(lifecycle);
            }
            if (response instanceof ClientResponseObserver) {
                ((ClientResponseObserver<Object, Object>) response).beforeStart(writer);
            } else if (response instanceof CancelableStreamObserver) {
                ((CancelableStreamObserver<Object>) response).beforeStart(writer);
            }
        }
    }

    @Override
    public void beforeStart(ClientCallToObserverAdapter<Object> actual) {
        beforeStart((ClientCallStreamObserver<Object>) actual);
    }

    @Override
    public void beforeStart(ClientCallStreamObserver<Object> actual) {
        bridge.bind(actual);
        actual.setOnReadyHandler(() -> {
            bridge.activate();
            Runnable handler = writer.getOnReadyHandler();
            if (!terminal.get() && writer.isReady() && handler != null) handler.run();
        });
    }

    @Override
    public void startRequest() {
        bridge.activate();
        if (!terminal.get() && response instanceof CancelableStreamObserver) {
            ((CancelableStreamObserver<?>) response).startRequest();
        }
    }

    @Override
    public void onNext(Object value) {
        synchronized (callbacks) {
            if (!terminal.get()) response.onNext(value);
        }
    }

    // State-only purge: safe on the shared timer, with terminal delivery left to a worker.
    void discardPending() {
        bridge.close();
    }

    @Override
    public void onError(Throwable error) {
        if (!terminal.compareAndSet(false, true)) return;
        bridge.close();
        try {
            synchronized (callbacks) {
                response.onError(error);
            }
        } finally {
            lifecycle.cancel(error);
        }
    }

    @Override
    public void onCompleted() {
        if (!terminal.compareAndSet(false, true)) return;
        bridge.close();
        try {
            synchronized (callbacks) {
                response.onCompleted();
            }
        } finally {
            lifecycle.cancel(null);
        }
    }

    private static final class Operation implements AutoCloseable {
        static final int MESSAGE = 0;
        static final int REQUEST = 1;
        static final int HALF_CLOSE = 2;
        final int kind;
        final Object value;
        final XdsBufferBudget.Reservation reservation;

        Operation(int kind, Object value, XdsBufferBudget.Reservation reservation) {
            this.kind = kind;
            this.value = value;
            this.reservation = reservation;
        }

        void send(ClientCallStreamObserver<Object> delegate) {
            if (kind == MESSAGE) delegate.onNext(value);
            else if (kind == REQUEST) delegate.request((Integer) value);
            else delegate.onCompleted();
        }

        public void close() {
            if (reservation != null) reservation.close();
        }
    }

    private final class Bridge implements ClientCall {
        private final Deque<Operation> pending = new ArrayDeque<>();
        // Preserve submission order without making cancellation wait for application serialization.
        private final Object submissions = new Object();
        private ClientCallStreamObserver<Object> actual;
        private boolean started;
        private boolean draining;
        private volatile boolean closed;
        private boolean auto = true;
        private Integer initial;
        private String compression;

        void bind(ClientCallStreamObserver<Object> delegate) {
            boolean cancelled;
            synchronized (this) {
                cancelled = closed || lifecycle.isCancelled();
                if (!cancelled) {
                    actual = delegate;
                    if (compression != null) delegate.setCompression(compression);
                    if (initial != null) delegate.disableAutoRequestWithInitial(initial);
                    else if (!auto) delegate.disableAutoFlowControl();
                }
            }
            if (cancelled) delegate.onError(TriRpcStatus.CANCELLED.asException());
        }

        void activate() {
            synchronized (this) {
                if (closed || actual == null) return;
                started = true;
            }
            drain();
        }

        synchronized void close() {
            closed = true;
            while (!pending.isEmpty()) pending.removeFirst().close();
            actual = null;
        }

        private void operation(int kind, Object value) {
            synchronized (this) {
                // Cancellation or a remote terminal can win the race with the last local half-close.
                if (closed && kind == Operation.HALF_CLOSE) return;
                if (closed) throw new IllegalStateException("Deferred Triple stream has terminated");
            }
            ClientCallStreamObserver<Object> direct = null;
            try {
                synchronized (submissions) {
                    synchronized (this) {
                        if (closed || lifecycle.isCancelled()) return;
                        // A direct write is never queued, even if readiness changes concurrently.
                        if (kind == Operation.MESSAGE
                                && started
                                && actual != null
                                && actual.isReady()
                                && !draining
                                && pending.isEmpty()) {
                            draining = true;
                            direct = actual;
                        } else if (pending.size() >= MAX_OPERATIONS) {
                            throw TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                                    .withDescription("xDS deferred stream pending operation limit reached")
                                    .asException();
                        }
                    }
                    if (direct == null) {
                        // The gate lock must never cover an application codec: deadline/cancel can purge now.
                        final Object message = value;
                        XdsBufferBudget.Reservation reservation = null;
                        if (kind == Operation.MESSAGE) {
                            reservation = execution == null || message instanceof SerializedRequest
                                    ? budget.encode(packer(), message, () -> closed || lifecycle.isCancelled())
                                    : execution.encode(() ->
                                            budget.encode(packer(), message, () -> closed || lifecycle.isCancelled()));
                        }
                        boolean retained = false;
                        try {
                            synchronized (this) {
                                if (closed || lifecycle.isCancelled()) return;
                                if (reservation != null) value = reservation.encoded();
                                pending.addLast(new Operation(kind, value, reservation));
                                retained = true;
                            }
                        } finally {
                            if (!retained && reservation != null) reservation.close();
                        }
                    }
                }
                if (direct != null) {
                    XdsBufferBudget.Reservation encoded = null;
                    try {
                        if (execution != null) {
                            final Object message = value;
                            encoded = execution.encode(
                                    () -> budget.encode(packer(), message, () -> closed || lifecycle.isCancelled()));
                            value = encoded.encoded();
                        }
                        if (!lifecycle.isCancelled()) direct.onNext(value);
                    } finally {
                        if (encoded != null) encoded.close();
                        synchronized (this) {
                            draining = false;
                        }
                    }
                }
                drain();
            } catch (Throwable error) {
                cancelByLocal(error);
            }
        }

        private void drain() {
            synchronized (this) {
                if (draining || closed || !started || actual == null) return;
                draining = true;
            }
            try {
                for (; ; ) {
                    Operation operation;
                    ClientCallStreamObserver<Object> delegate;
                    synchronized (this) {
                        if (closed
                                || pending.isEmpty()
                                || actual == null
                                || (pending.peekFirst().kind == Operation.MESSAGE && !actual.isReady())) {
                            draining = false;
                            return;
                        }
                        operation = pending.peekFirst();
                        pending.removeFirst();
                        delegate = actual;
                    }
                    // Do not hold the gate lock across downstream calls or lifecycle callbacks.
                    try {
                        if (!lifecycle.isCancelled()) operation.send(delegate);
                    } finally {
                        operation.close();
                    }
                }
            } catch (Throwable error) {
                synchronized (this) {
                    draining = false;
                }
                cancelByLocal(error);
            }
        }

        public synchronized boolean isReady() {
            return !closed && started && !draining && pending.isEmpty() && actual != null && actual.isReady();
        }

        public void cancelByLocal(Throwable error) {
            Throwable cause = error == null ? TriRpcStatus.CANCELLED.asException() : error;
            ClientCallStreamObserver<Object> delegate;
            synchronized (this) {
                delegate = actual;
                close();
            }
            try {
                if (delegate != null) delegate.onError(cause);
            } finally {
                onError(cause);
            }
        }

        public void request(int count) {
            if (count <= 0) throw new IllegalArgumentException("Request count must be positive");
            operation(Operation.REQUEST, count);
        }

        public void sendMessage(Object value) {
            operation(Operation.MESSAGE, value);
        }

        public void halfClose() {
            operation(Operation.HALF_CLOSE, null);
        }

        public synchronized boolean isAutoRequest() {
            return auto;
        }

        public synchronized void setAutoRequestWithInitial(int count) {
            if (count < 0) throw new IllegalArgumentException("Initial request count must be non-negative");
            auto = false;
            initial = count;
            if (actual != null) actual.disableAutoRequestWithInitial(count);
        }

        public synchronized void setAutoRequest(boolean enabled) {
            auto = enabled;
            initial = null;
            if (actual != null && !enabled) actual.disableAutoFlowControl();
        }

        public synchronized void setCompression(String value) {
            compression = value;
            if (actual != null) actual.setCompression(value);
        }

        public void start(RequestMetadata metadata, Listener listener) {
            throw new UnsupportedOperationException("Deferred stream is bound by Triple beforeStart");
        }
    }
}

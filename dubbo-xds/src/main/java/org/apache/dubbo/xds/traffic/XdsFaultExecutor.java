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
import org.apache.dubbo.common.stream.StreamObserver;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.CancellationContext;
import org.apache.dubbo.rpc.FutureContext;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.InvokeMode;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.TimeoutCountDown;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.MethodDescriptor.RpcType;
import org.apache.dubbo.rpc.protocol.dubbo.FutureAdapter;
import org.apache.dubbo.rpc.protocol.tri.TripleInvoker;
import org.apache.dubbo.rpc.protocol.tri.TripleRequestPacker;
import org.apache.dubbo.rpc.support.RpcUtils;
import org.apache.dubbo.xds.traffic.XdsFaultPolicy.Decision;

import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** Bounded fault and endpoint-readiness gate. No timer thread runs application callbacks. */
public final class XdsFaultExecutor implements AutoCloseable {
    static final String RESUME_ATTRIBUTE = "dubbo.xds.fault-resume";
    private final XdsExecutionPool.Lease resources;
    private final boolean ownsLease;
    private final Set<Call> calls = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public XdsFaultExecutor() {
        this(XdsExecutionPool.acquire(), true);
    }

    XdsFaultExecutor(XdsExecutionPool.Lease resources) {
        this(resources, false);
    }

    private XdsFaultExecutor(XdsExecutionPool.Lease resources, boolean ownsLease) {
        this.resources = resources;
        this.ownsLease = ownsLease;
    }

    public XdsExecutionPool.Snapshot snapshot() {
        return resources.snapshot();
    }

    public Result invoke(
            URL url,
            Invocation invocation,
            Collection<XdsFaultPolicy> policies,
            Map<String, String> headers,
            Function<RpcInvocation, Result> action) {
        Call call;
        synchronized (this) {
            if (closed)
                throw TriRpcStatus.CANCELLED
                        .withDescription("Native xDS fault executor has been closed")
                        .asException();
            XdsExecutionPool.Permit permit = resources.admit();
            try {
                if (invocation instanceof RpcInvocation)
                    ((RpcInvocation) invocation).setInvokeMode(RpcUtils.getInvokeMode(url, invocation));
                call = new Call(url, invocation, policies, headers, action, permit);
                calls.add(call);
            } catch (RuntimeException | Error error) {
                permit.close();
                throw error;
            }
        }
        try {
            call.attachLifecycle();
            call.start();
        } catch (Throwable error) {
            call.fail(TriRpcStatus.getStatus(error));
        }
        if (closed) call.fail(TriRpcStatus.CANCELLED.withDescription("Native xDS reference destroyed"));
        if (call.stream != null) {
            return new AsyncRpcResult(
                    CompletableFuture.completedFuture(
                            new AppResponse(call.type == RpcType.SERVER_STREAM ? null : call.stream.writer)),
                    invocation);
        }
        AsyncRpcResult result = new AsyncRpcResult(call, invocation);
        FutureContext.getContext().setCompatibleFuture(call);
        RpcContext.getServiceContext().setFuture(new FutureAdapter<>(call));
        if (invocation instanceof RpcInvocation && ((RpcInvocation) invocation).getInvokeMode() == InvokeMode.SYNC) {
            try {
                result.get();
            } catch (InterruptedException error) {
                call.cancel(true);
                Thread.currentThread().interrupt();
                throw TriRpcStatus.CANCELLED.withCause(error).asException();
            } catch (ExecutionException error) {
                throw TriRpcStatus.getStatus(error.getCause()).asException();
            } catch (CancellationException error) {
                throw TriRpcStatus.CANCELLED.withCause(error).asException();
            }
        }
        return result;
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
        }
        calls.forEach(Call::closeReference);
        if (ownsLease) resources.close();
    }

    private final class Call extends CompletableFuture<AppResponse> {
        private final AtomicBoolean finished = new AtomicBoolean();
        private final CancellationContext dispatchCancellation = new CancellationContext();
        private final AtomicBoolean released = new AtomicBoolean();
        private final XdsExecutionPool.Permit permit;
        private final RpcInvocation invocation;
        private final RpcType type;
        private final TimeoutCountDown deadline;
        private final Iterator<XdsFaultPolicy> policies;
        private final Map<String, String> headers;
        private final Function<RpcInvocation, Result> action;
        private final CancellationContext lifecycle;
        private final XdsDeferredStream stream;
        private XdsBufferBudget.Reservation initialRequest;
        private Decision decision;
        private ScheduledFuture<?> expiry;
        private ScheduledFuture<?> delayed;
        private FutureTask<Void> queued;
        private CompletableFuture<AppResponse> active;
        private int dispatching;
        private volatile boolean succeeded;

        Call(
                URL url,
                Invocation original,
                Collection<XdsFaultPolicy> policies,
                Map<String, String> headers,
                Function<RpcInvocation, Result> action,
                XdsExecutionPool.Permit permit) {
            this.permit = permit;
            this.policies = policies.iterator();
            this.headers = headers;
            this.action = action;
            type = TripleInvoker.resolveMethodDescriptor(url, original).getRpcType();
            deadline = (TimeoutCountDown) original.get(TimeoutCountDown.CALL_ATTRIBUTE);
            invocation = new RpcInvocation(
                    original.getTargetServiceUniqueName(),
                    original.getServiceModel(),
                    original.getMethodName(),
                    original.getServiceName(),
                    original.getProtocolServiceKey(),
                    original.getParameterTypes(),
                    original.getArguments().clone(),
                    original.copyObjectAttachments(),
                    original.getInvoker(),
                    new HashMap<>(original.getAttributes()),
                    InvokeMode.ASYNC);
            if (original instanceof RpcInvocation) invocation.setReturnType(((RpcInvocation) original).getReturnType());
            invocation.put(RESUME_ATTRIBUTE, Boolean.TRUE);
            invocation.put(CancellationContext.DISPATCH_ATTRIBUTE, dispatchCancellation);
            if (type == RpcType.UNARY) {
                lifecycle = null;
                stream = null;
            } else {
                lifecycle = (CancellationContext) original.get(TripleInvoker.STREAM_CANCELLATION_ATTRIBUTE);
                if (lifecycle == null) throw new IllegalArgumentException("Fault streaming call has no lifecycle");
                Object[] args = invocation.getArguments();
                XdsBufferBudget.Call budget = (XdsBufferBudget.Call) original.get(XdsBufferBudget.ATTRIBUTE);
                if (budget == null) budget = resources.buffers.newCall();
                invocation.put(XdsBufferBudget.ATTRIBUTE, budget);
                stream = new XdsDeferredStream(
                        (StreamObserver<?>) args[args.length - 1],
                        lifecycle,
                        () -> TripleRequestPacker.create(url, TripleInvoker.resolveMethodDescriptor(url, invocation)),
                        budget,
                        permit);
                args[args.length - 1] = stream;
            }
        }

        private void initialize() {
            try {
                if (finished.get()) return;
                if (stream != null) {
                    Object[] args = invocation.getArguments();
                    if (type == RpcType.SERVER_STREAM && args.length == 2) {
                        // Registered, cancellable and timed before entering any codec. No call/gate lock here.
                        XdsBufferBudget.Reservation encoded = stream.encodeInitial(args[0], finished::get);
                        synchronized (this) {
                            if (finished.get()) {
                                encoded.close();
                                args[0] = null;
                                return;
                            }
                            initialRequest = encoded;
                            args[0] = encoded.encoded();
                        }
                    }
                }
                step();
            } catch (Throwable error) {
                fail(error);
            } finally {
                synchronized (this) {
                    if (finished.get() && type == RpcType.SERVER_STREAM && initialRequest == null)
                        invocation.getArguments()[0] = null;
                }
                clearContexts();
            }
        }

        void attachLifecycle() {
            if (lifecycle != null)
                lifecycle.addListener(ignored -> {
                    if (!finished.get())
                        fail(
                                lifecycle.getCancellationCause() == null
                                        ? TriRpcStatus.CANCELLED
                                        : TriRpcStatus.getStatus(lifecycle.getCancellationCause()));
                    synchronized (this) {
                        // Success may race with cancellation; inspect both states under the call lock.
                        if (succeeded && !released.get()) {
                            permit.execute(() -> {
                                try {
                                    if (lifecycle.getCancellationCause() != null)
                                        stream.onError(lifecycle.getCancellationCause());
                                } finally {
                                    release();
                                }
                            });
                        }
                    }
                });
        }

        void start() {
            synchronized (this) {
                if (finished.get()) return;
                expiry = permit.schedule(
                        () -> fail(TriRpcStatus.DEADLINE_EXCEEDED.withDescription(
                                "Call deadline exceeded during xDS readiness or fault wait")),
                        Math.max(0, deadline.timeRemaining(TimeUnit.NANOSECONDS)),
                        TimeUnit.NANOSECONDS);
            }
            // Configure flow control before returning the writer. The deadline and cancellation
            // must remain able to retire the call while the application runs beforeStart.
            if (stream != null) stream.prepare();
            enqueue(this::initialize);
        }

        private synchronized void enqueue(Runnable task) {
            if (finished.get()) return;
            try {
                queued = permit.execute(task);
            } catch (RuntimeException error) {
                fail(error);
            }
        }

        private void step() {
            try {
                synchronized (this) {
                    if (finished.get()) return;
                    if (deadline.isExpired()) {
                        fail(TriRpcStatus.DEADLINE_EXCEEDED);
                        return;
                    }
                    while (policies.hasNext()) {
                        decision = policies.next().decide(headers);
                        if (decision.isInjected()) {
                            if (decision.getDelayNanos() > 0) {
                                delayed = permit.schedule(
                                        () -> enqueue(this::afterDelay),
                                        decision.getDelayNanos(),
                                        TimeUnit.NANOSECONDS);
                                return;
                            }
                            if (decision.getAbort() != null) {
                                fail(decision.getAbort());
                                return;
                            }
                        }
                        decision.close();
                        decision = null;
                    }
                }
                dispatch();
            } catch (Throwable error) {
                fail(TriRpcStatus.getStatus(error));
            }
        }

        private void afterDelay() {
            synchronized (this) {
                if (finished.get()) return;
                if (deadline.isExpired()) {
                    fail(TriRpcStatus.DEADLINE_EXCEEDED);
                    return;
                }
                if (decision.getAbort() != null) {
                    fail(decision.getAbort());
                    return;
                }
                decision.close();
                decision = null;
            }
            step();
        }

        private void dispatch() {
            boolean entered = false;
            try {
                synchronized (this) {
                    if (finished.get() || deadline.isExpired()) {
                        if (!finished.get()) fail(TriRpcStatus.DEADLINE_EXCEEDED);
                        return;
                    }
                    dispatching++;
                    entered = true;
                }
                Result result = action.apply(invocation);
                if (result == null) {
                    synchronized (this) {
                        if (!finished.get())
                            delayed = permit.schedule(() -> enqueue(this::dispatch), 25, TimeUnit.MILLISECONDS);
                    }
                    return;
                }
                CompletableFuture<AppResponse> source = result instanceof AsyncRpcResult
                        ? ((AsyncRpcResult) result).getResponseFuture()
                        : CompletableFuture.completedFuture(asResponse(result));
                synchronized (this) {
                    if (finished.get()) {
                        source.cancel(false);
                        return;
                    }
                    active = source;
                }
                source.whenComplete((response, error) -> enqueue(() -> {
                    if (error != null || (stream != null && response != null && response.hasException())) {
                        Throwable cause = error == null ? response.getException() : error;
                        fail(cause);
                    } else success(response);
                }));
            } catch (Throwable error) {
                fail(error);
            } finally {
                synchronized (this) {
                    if (entered) dispatching--;
                    releaseInitialIfIdle();
                }
                RpcContext.removeCancellationContext();
                RpcContext.removeContext();
                FutureContext.getContext().setCompatibleFuture(null);
                FutureContext.getContext().setFuture(null);
            }
        }

        private void releaseInitialIfIdle() {
            if (dispatching == 0 && finished.get() && initialRequest != null) {
                initialRequest.close();
                initialRequest = null;
                invocation.getArguments()[0] = null;
            }
        }

        private void success(AppResponse response) {
            synchronized (this) {
                if (!finished.compareAndSet(false, true)) return;
                succeeded = true;
                cleanup();
                active = null;
                if (stream == null) release();
            }
            complete(response);
        }

        private void fail(Throwable error) {
            Throwable cause = unwrap(error);
            fail(TriRpcStatus.getStatus(cause), cause);
        }

        private void fail(TriRpcStatus status) {
            fail(status, null);
        }

        private void fail(TriRpcStatus status, Throwable cause) {
            Decision faultPermit;
            CompletableFuture<AppResponse> source;
            synchronized (this) {
                if (!finished.compareAndSet(false, true)) return;
                faultPermit = decision;
                decision = null;
                source = active;
                active = null;
                cleanup();
            }
            // Claim the terminal state before waking a blocked filter. Both dispatch workers may
            // be waiting for slots, so cancellation cannot depend on a queued completion.
            if (status.code == TriRpcStatus.Code.CANCELLED) dispatchCancellation.cancel(status.asException());
            if (stream != null) stream.discardPending();
            Runnable notification = () -> {
                try {
                    // Future cancellation can run user completion handlers; never do it on the timer.
                    if (source != null) source.cancel(false);
                    if (stream == null) {
                        TriRpcStatus failure = status.code == TriRpcStatus.Code.OK
                                ? TriRpcStatus.INTERNAL.withDescription(
                                        "Fault-aborted unary RPC returned no response message")
                                : status;
                        // Preserve dispatch failures so the retry layer can distinguish a local drop.
                        complete(new AppResponse(cause == null ? failure.asException() : cause));
                    } else {
                        if (status.code == TriRpcStatus.Code.OK && type != RpcType.CLIENT_STREAM) stream.onCompleted();
                        else
                            stream.onError((status.code == TriRpcStatus.Code.OK
                                            ? TriRpcStatus.INTERNAL.withDescription(
                                                    "Fault-aborted client stream returned no response message")
                                            : status)
                                    .asException());
                        complete(new AppResponse());
                    }
                } finally {
                    if (faultPermit != null) faultPermit.close();
                    release();
                    clearContexts();
                }
            };
            // Admission reserves terminal capacity; retain the permit until callbacks and work exit.
            permit.execute(notification);
        }

        private void cleanup() {
            permit.cancelPending();
            releaseInitialIfIdle();
            if (expiry != null) expiry.cancel(false);
            if (delayed != null) delayed.cancel(false);
            if (queued != null) {
                queued.cancel(false);
            }
            if (decision != null) {
                decision.close();
                decision = null;
            }
        }

        private void release() {
            if (released.compareAndSet(false, true)) {
                calls.remove(this);
                permit.close();
            }
        }

        private void closeReference() {
            if (stream != null && succeeded) {
                synchronized (this) {
                    if (released.get()) return;
                    permit.execute(() -> {
                        try {
                            stream.onError(TriRpcStatus.CANCELLED
                                    .withDescription("Native xDS reference destroyed")
                                    .asException());
                        } finally {
                            release();
                            clearContexts();
                        }
                    });
                }
            } else {
                fail(TriRpcStatus.CANCELLED.withDescription("Native xDS reference destroyed"));
            }
        }

        @Override
        public boolean cancel(boolean interrupt) {
            if (stream != null) {
                if (finished.get()) return false;
                fail(TriRpcStatus.CANCELLED.withDescription("Native xDS fault call cancelled"));
                return super.cancel(interrupt);
            }
            CompletableFuture<AppResponse> source;
            synchronized (this) {
                if (!finished.compareAndSet(false, true)) return false;
                source = active;
                active = null;
                cleanup();
                release();
            }
            dispatchCancellation.cancel(null);
            if (source != null) source.cancel(false);
            return super.cancel(interrupt);
        }
    }

    private static void clearContexts() {
        RpcContext.removeCancellationContext();
        RpcContext.removeContext();
        FutureContext.getContext().setCompatibleFuture(null);
        FutureContext.getContext().setFuture(null);
    }

    private static AppResponse asResponse(Result result) {
        AppResponse response = new AppResponse(result.getValue());
        response.setException(result.getException());
        response.setObjectAttachments(result.getObjectAttachments());
        return response;
    }

    private static Throwable unwrap(Throwable error) {
        while ((error instanceof CompletionException || error instanceof ExecutionException)
                && error.getCause() != null) error = error.getCause();
        return error;
    }
}

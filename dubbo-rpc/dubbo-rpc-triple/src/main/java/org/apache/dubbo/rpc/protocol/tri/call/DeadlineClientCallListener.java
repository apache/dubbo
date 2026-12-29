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

import org.apache.dubbo.common.utils.NamedThreadFactory;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.TimeoutCountDown;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.protocol.tri.DeadlineFuture;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Locally enforces a streaming call deadline and serializes terminal delivery with response messages. */
public final class DeadlineClientCallListener implements ClientCall.Listener {
    // A slot reserves cancellation delivery before a stream starts. Never fall back onto the timer.
    static final int MAX_DEADLINE_CALLS = 1024;
    private static final Semaphore SLOTS = new Semaphore(MAX_DEADLINE_CALLS);
    private static final ThreadPoolExecutor CANCELLATIONS = new ThreadPoolExecutor(
            4,
            4,
            30,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(MAX_DEADLINE_CALLS),
            new NamedThreadFactory("dubbo-triple-cancellation", true));

    static {
        CANCELLATIONS.allowCoreThreadTimeOut(true);
    }

    private final ClientCall call;
    private final ClientCall.Listener delegate;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger remainingDelivery = new AtomicInteger(2);
    private final Object timerLock = new Object();
    private volatile ExecutorService deliveryExecutor;
    private DeadlineFuture timer;

    public DeadlineClientCallListener(ClientCall call, ClientCall.Listener delegate) {
        if (!SLOTS.tryAcquire()) {
            throw TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                    .withDescription("Triple streaming deadline delivery budget exhausted")
                    .asException();
        }
        this.call = call;
        this.delegate = delegate;
    }

    void startFailed() {
        if (closed.compareAndSet(false, true)) SLOTS.release();
    }

    static int admittedCalls() {
        return MAX_DEADLINE_CALLS - SLOTS.availablePermits();
    }

    /** Arm after start() has installed the stream; completion before arming creates no timer. */
    public void arm(TimeoutCountDown deadline, ExecutorService executor) {
        synchronized (timerLock) {
            if (closed.get()) return;
            deliveryExecutor = executor;
            long remaining = deadline.timeRemaining(TimeUnit.MILLISECONDS);
            if (remaining <= 0) {
                expire();
                return;
            }
            timer = DeadlineFuture.newFuture(
                    "stream", "stream", "", (int) Math.min(remaining, Integer.MAX_VALUE), null);
            timer.whenComplete((response, error) -> {
                if (error != null || (response != null && response.hasException())) expire();
            });
        }
    }

    private void expire() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        TriRpcStatus status = TriRpcStatus.DEADLINE_EXCEEDED.withDescription("Call deadline exceeded");
        // cancelByLocal includes synchronous CancellationContext listeners, not just transport state.
        CANCELLATIONS.execute(() -> {
            try {
                call.cancelByLocal(status.asException());
            } finally {
                Runnable terminal = () -> {
                    try {
                        synchronized (this) {
                            delegate.onClose(status, Collections.emptyMap(), false);
                        }
                    } finally {
                        deliveryFinished();
                    }
                };
                try {
                    // Transport cancellation is independent of the user's in-flight onNext lock.
                    if (deliveryExecutor == null) terminal.run();
                    else {
                        try {
                            deliveryExecutor.execute(terminal);
                        } catch (RejectedExecutionException rejected) {
                            terminal.run(); // Already on the bounded cancellation worker, never the timer.
                        }
                    }
                } finally {
                    deliveryFinished();
                }
            }
        });
    }

    private void deliveryFinished() {
        if (remainingDelivery.decrementAndGet() == 0) SLOTS.release();
    }

    @Override
    public boolean streamingResponse() {
        return delegate.streamingResponse();
    }

    @Override
    public synchronized void onStart(ClientCall call) {
        if (!closed.get()) {
            delegate.onStart(call);
        }
    }

    @Override
    public synchronized void onMessage(Object message, int length) {
        if (!closed.get()) {
            delegate.onMessage(message, length);
        }
    }

    @Override
    public void onClose(TriRpcStatus status, Map<String, Object> trailers, boolean triException) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            synchronized (timerLock) {
                if (timer != null) timer.received(TriRpcStatus.OK, new AppResponse());
            }
            synchronized (this) {
                delegate.onClose(status, trailers, triException);
            }
        } finally {
            SLOTS.release();
        }
    }

    @Override
    public synchronized void onReady() {
        if (!closed.get()) {
            delegate.onReady();
        }
    }
}

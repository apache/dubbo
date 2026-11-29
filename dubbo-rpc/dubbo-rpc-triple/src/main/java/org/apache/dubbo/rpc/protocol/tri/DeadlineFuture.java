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
package org.apache.dubbo.rpc.protocol.tri;

import org.apache.dubbo.common.diagnostics.DiagnosticSpan;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.resource.GlobalResourceInitializer;
import org.apache.dubbo.common.timer.HashedWheelTimer;
import org.apache.dubbo.common.timer.Timeout;
import org.apache.dubbo.common.timer.Timer;
import org.apache.dubbo.common.timer.TimerTask;
import org.apache.dubbo.common.utils.NamedThreadFactory;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.apache.dubbo.common.constants.LoggerCodeConstants.PROTOCOL_STREAM_LISTENER;

public class DeadlineFuture extends CompletableFuture<AppResponse> {

    private static final ErrorTypeAwareLogger LOGGER = LoggerFactory.getErrorTypeAwareLogger(DeadlineFuture.class);
    private final String serviceName;
    private final String methodName;
    private final String address;
    private final int timeout;
    private final long start = System.currentTimeMillis();
    private final long startNanos = System.nanoTime();
    private volatile DiagnosticSpan diagnosticSpan;
    private final List<Runnable> timeoutListeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean completionStarted = new AtomicBoolean();
    private volatile boolean cancelledOrTimedOut;
    private final Timeout timeoutTask;
    private ExecutorService executor;
    private static final GlobalResourceInitializer<Timer> TIME_OUT_TIMER = new GlobalResourceInitializer<>(
            () -> new HashedWheelTimer(new NamedThreadFactory("dubbo-future-timeout", true), 30, TimeUnit.MILLISECONDS),
            DeadlineFuture::destroy);

    private DeadlineFuture(
            String serviceName, String methodName, String address, int timeout, ExecutorService executor) {
        this.serviceName = serviceName;
        this.methodName = methodName;
        this.address = address;
        this.timeout = timeout;
        this.executor = executor;
        TimeoutCheckTask timeoutCheckTask = new TimeoutCheckTask();
        this.timeoutTask = TIME_OUT_TIMER.get().newTimeout(timeoutCheckTask, timeout, TimeUnit.MILLISECONDS);
    }

    public static void destroy() {
        TIME_OUT_TIMER.remove(Timer::stop);
    }

    /**
     * init a DeadlineFuture 1.init a DeadlineFuture 2.timeout check
     *
     * @param timeout timeout in Mills
     * @return a new DeadlineFuture
     */
    public static DeadlineFuture newFuture(
            String serviceName, String methodName, String address, int timeout, ExecutorService executor) {
        return new DeadlineFuture(serviceName, methodName, address, timeout, executor);
    }

    public void received(TriRpcStatus status, AppResponse appResponse) {
        DiagnosticSpan.observe(
                diagnosticSpan,
                isDone() ? "transport.lateResponse" : "transport.received",
                isDone() ? "failure" : "success",
                isDone() ? "LATE_RESPONSE" : "",
                RpcDiagnostics.fields(
                        "protocol",
                        "tri",
                        "elapsedMillis",
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)));
        if (!timeoutTask.isCancelled()) {
            timeoutTask.cancel();
        }
        ExecutorService callback = getExecutor();
        if (callback != null && !callback.isShutdown()) {
            try {
                callback.execute(() -> doReceived(status, appResponse));
            } catch (RejectedExecutionException error) {
                doReceived(status, appResponse);
            }
        } else {
            doReceived(status, appResponse);
        }
    }

    public void addTimeoutListener(Runnable runnable) {
        AtomicBoolean invoked = new AtomicBoolean();
        Runnable once = () -> {
            if (invoked.compareAndSet(false, true)) {
                runnable.run();
            }
        };
        timeoutListeners.add(once);
        if (cancelledOrTimedOut) {
            once.run();
        }
    }

    public void setDiagnosticSpan(DiagnosticSpan span) {
        diagnosticSpan = span;
    }

    public List<Runnable> getTimeoutListeners() {
        return timeoutListeners;
    }

    public ExecutorService getExecutor() {
        return executor;
    }

    public void setExecutor(ExecutorService executor) {
        this.executor = executor;
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        if (!isDone()) {
            DiagnosticSpan.observe(
                    diagnosticSpan,
                    "transport.cancel",
                    "failure",
                    "CANCELLED",
                    RpcDiagnostics.fields("protocol", "tri"));
        }
        timeoutTask.cancel();
        doReceived(TriRpcStatus.CANCELLED, new AppResponse(TriRpcStatus.CANCELLED.asException()));
        return true;
    }

    public void cancel() {
        this.cancel(true);
    }

    private void doReceived(TriRpcStatus status, AppResponse appResponse) {
        if (isDone() || !completionStarted.compareAndSet(false, true)) {
            return;
        }
        cancelledOrTimedOut =
                status.code == TriRpcStatus.Code.DEADLINE_EXCEEDED || status.code == TriRpcStatus.Code.CANCELLED;
        if (cancelledOrTimedOut) {
            for (Runnable listener : timeoutListeners) {
                try {
                    listener.run();
                } catch (Throwable error) {
                    LOGGER.warn(PROTOCOL_STREAM_LISTENER, "", "", "Failed to cancel an expired Triple call", error);
                }
            }
        }
        // Still needs to be discussed here, but for now, that's it
        // Remove the judgment of status is ok,
        // because the completelyExceptionally method will lead to the onError method in the filter,
        // but there are also exceptions in the onResponse in the filter,which is a bit confusing.
        // We recommend only handling onResponse in which onError is called for handling
        this.complete(appResponse);
    }

    private String getTimeoutMessage(long timerFiredNanos) {
        long nowTimestamp = System.currentTimeMillis();
        long timerElapsed = TimeUnit.NANOSECONDS.toMillis(timerFiredNanos - startNanos);
        long callbackWait = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - timerFiredNanos);
        return "Waiting for response timeout (client observed) by scan timer. start time: "
                + (new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date(start)))
                + ", end time: " + (new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date(nowTimestamp)))
                + ", timeout: " + timeout + " ms, timer elapsed: " + timerElapsed + " ms, timeout callback wait: "
                + callbackWait + " ms, service: " + serviceName
                + ", method: " + methodName;
    }

    private class TimeoutCheckTask implements TimerTask {

        @Override
        public void run(Timeout timeout) {
            long timerFiredNanos = System.nanoTime();
            if (DeadlineFuture.this.isDone()) {
                return;
            }

            ExecutorService executor = getExecutor();
            if (executor != null && !executor.isShutdown()) {
                try {
                    executor.execute(() -> notifyTimeout(timerFiredNanos));
                } catch (RejectedExecutionException error) {
                    notifyTimeout(timerFiredNanos);
                }
            } else {
                notifyTimeout(timerFiredNanos);
            }
        }

        private void notifyTimeout(long timerFiredNanos) {
            if (!DeadlineFuture.this.isDone()) {
                long now = System.nanoTime();
                DiagnosticSpan.observe(
                        diagnosticSpan,
                        "transport.timeout",
                        "failure",
                        "TIMEOUT",
                        RpcDiagnostics.fields(
                                "protocol",
                                "tri",
                                "timeoutMillis",
                                DeadlineFuture.this.timeout,
                                "elapsedMillis",
                                TimeUnit.NANOSECONDS.toMillis(now - startNanos),
                                "timerElapsedMillis",
                                TimeUnit.NANOSECONDS.toMillis(timerFiredNanos - startNanos),
                                "callbackWaitMillis",
                                TimeUnit.NANOSECONDS.toMillis(now - timerFiredNanos),
                                "serverExecutionObserved",
                                false));
            }
            final TriRpcStatus status =
                    TriRpcStatus.DEADLINE_EXCEEDED.withDescription(getTimeoutMessage(timerFiredNanos));
            AppResponse timeoutResponse = new AppResponse();
            timeoutResponse.setException(status.asException());
            DeadlineFuture.this.doReceived(status, timeoutResponse);
        }
    }
}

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
package org.apache.dubbo.remoting.exchange.support;

import org.apache.dubbo.common.diagnostics.DiagnosticSpan;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.resource.GlobalResourceInitializer;
import org.apache.dubbo.common.serialize.SerializationException;
import org.apache.dubbo.common.threadpool.ThreadlessExecutor;
import org.apache.dubbo.common.timer.HashedWheelTimer;
import org.apache.dubbo.common.timer.Timeout;
import org.apache.dubbo.common.timer.Timer;
import org.apache.dubbo.common.timer.TimerTask;
import org.apache.dubbo.common.utils.NamedThreadFactory;
import org.apache.dubbo.remoting.Channel;
import org.apache.dubbo.remoting.RemotingException;
import org.apache.dubbo.remoting.TimeoutException;
import org.apache.dubbo.remoting.exchange.Request;
import org.apache.dubbo.remoting.exchange.Response;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.apache.dubbo.common.constants.CommonConstants.DEFAULT_TIMEOUT;
import static org.apache.dubbo.common.constants.CommonConstants.TIMEOUT_KEY;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.PROTOCOL_TIMEOUT_SERVER;

/**
 * DefaultFuture.
 */
public class DefaultFuture extends CompletableFuture<Object> {

    private static final ErrorTypeAwareLogger logger = LoggerFactory.getErrorTypeAwareLogger(DefaultFuture.class);

    /**
     * in-flight channels
     */
    private static final Map<Long, Channel> CHANNELS = new ConcurrentHashMap<>();

    /**
     * in-flight requests
     */
    private static final Map<Long, DefaultFuture> FUTURES = new ConcurrentHashMap<>();

    private static final GlobalResourceInitializer<Timer> TIME_OUT_TIMER = new GlobalResourceInitializer<>(
            () -> new HashedWheelTimer(new NamedThreadFactory("dubbo-future-timeout", true), 30, TimeUnit.MILLISECONDS),
            DefaultFuture::destroy);

    // invoke id.
    private final Long id;

    private final Channel channel;

    private final Request request;

    private final int timeout;

    private final long start = System.currentTimeMillis();
    private final long startNanos = System.nanoTime();

    private volatile long sent;
    private volatile long sentNanos;
    private volatile boolean cancelledByCaller;
    private static final Map<Long, RecentRequest> RECENT_FAILURES = new LinkedHashMap<>();
    private static boolean recentPurgeScheduled;
    private static long recentGeneration;

    private Timeout timeoutCheckTask;

    private ExecutorService executor;

    public ExecutorService getExecutor() {
        return executor;
    }

    public void setExecutor(ExecutorService executor) {
        this.executor = executor;
    }

    private DefaultFuture(Channel channel, Request request, int timeout) {
        this.channel = channel;
        this.request = request;
        this.id = request.getId();
        this.timeout = timeout > 0 ? timeout : channel.getUrl().getPositiveParameter(TIMEOUT_KEY, DEFAULT_TIMEOUT);
        // put into waiting map.
        FUTURES.put(id, this);
        CHANNELS.put(id, channel);
        observe("transport.wait", "pending", "", false);
    }

    /**
     * check time out of the future
     */
    private static void timeoutCheck(DefaultFuture future) {
        TimeoutCheckTask task = new TimeoutCheckTask(future.getId());
        future.timeoutCheckTask = TIME_OUT_TIMER.get().newTimeout(task, future.getTimeout(), TimeUnit.MILLISECONDS);
    }

    public static void destroy() {
        TIME_OUT_TIMER.remove(Timer::stop);
        FUTURES.clear();
        synchronized (RECENT_FAILURES) {
            RECENT_FAILURES.clear();
            recentPurgeScheduled = false;
            recentGeneration++;
        }
        CHANNELS.clear();
    }

    /**
     * init a DefaultFuture
     * 1.init a DefaultFuture
     * 2.timeout check
     *
     * @param channel channel
     * @param request the request
     * @param timeout timeout
     * @return a new DefaultFuture
     */
    public static DefaultFuture newFuture(Channel channel, Request request, int timeout, ExecutorService executor) {
        final DefaultFuture future = new DefaultFuture(channel, request, timeout);
        future.setExecutor(executor);
        // timeout check
        timeoutCheck(future);
        return future;
    }

    public static DefaultFuture getFuture(long id) {
        return FUTURES.get(id);
    }

    public static boolean hasFuture(Channel channel) {
        return CHANNELS.containsValue(channel);
    }

    public static void sent(Channel channel, Request request) {
        DefaultFuture future = FUTURES.get(request.getId());
        if (future != null) {
            future.doSent();
        }
    }

    /**
     * close a channel when a channel is inactive
     * directly return the unfinished requests.
     *
     * @param channel channel to close
     */
    public static void closeChannel(Channel channel, long timeout) {
        long deadline = timeout > 0 ? System.currentTimeMillis() + timeout : 0;
        for (Map.Entry<Long, Channel> entry : CHANNELS.entrySet()) {
            if (channel.equals(entry.getValue())) {
                DefaultFuture future = getFuture(entry.getKey());
                if (future != null && !future.isDone()) {
                    long restTime = deadline - System.currentTimeMillis();
                    if (restTime > 0) {
                        try {
                            future.get(restTime, TimeUnit.MILLISECONDS);
                        } catch (java.util.concurrent.TimeoutException ignore) {
                            logger.warn(
                                    PROTOCOL_TIMEOUT_SERVER,
                                    "",
                                    "",
                                    "Trying to close channel " + channel + ", but response is not received in "
                                            + timeout + "ms, and the request id is " + future.id);
                        } catch (Throwable ignore) {
                        }
                    }
                    if (!future.isDone()) {
                        respInactive(channel, future);
                    }
                }
            }
        }
    }

    private static void respInactive(Channel channel, DefaultFuture future) {
        Response disconnectResponse = new Response(future.getId());
        disconnectResponse.setStatus(Response.CHANNEL_INACTIVE);
        disconnectResponse.setErrorMessage("Channel " + channel
                + " is inactive. Directly return the unFinished request : "
                + (logger.isDebugEnabled()
                        ? future.getRequest()
                        : future.getRequest().copyWithoutData()));
        DefaultFuture.received(channel, disconnectResponse);
    }

    public static void received(Channel channel, Response response) {
        received(channel, response, false);
    }

    public static void received(Channel channel, Response response, boolean timeout) {
        try {
            boolean localTimeout = timeout
                    && (response.getStatus() == Response.CLIENT_TIMEOUT
                            || response.getStatus() == Response.SERVER_TIMEOUT);
            DefaultFuture future =
                    localTimeout ? removeTimedOutFuture(response.getId()) : FUTURES.remove(response.getId());
            if (future != null) {
                Timeout t = future.timeoutCheckTask;
                if (!timeout) {
                    // decrease Time
                    if (t != null) {
                        t.cancel();
                    }
                }
                future.doReceived(response, localTimeout);
                shutdownExecutorIfNeeded(future);
            } else if (!timeout) {
                RecentRequest recent = takeRecent(response.getId());
                String reason = "No pending request for response " + response.getId();
                if (recent != null) {
                    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - recent.created);
                    reason = "Response " + response.getId() + " arrived " + elapsed
                            + (recent.localTimeout ? " ms after its local timeout" : " ms after request completion");
                    if (recent.span != null) {
                        Map<String, Object> details = new LinkedHashMap<>();
                        details.put("requestId", response.getId());
                        if (recent.localTimeout) {
                            details.put("afterTimeoutMillis", elapsed);
                        }
                        DiagnosticSpan.observe(
                                recent.span, "transport.lateResponse", "failure", "LATE_RESPONSE", details);
                    }
                }
                logger.warn(
                        PROTOCOL_TIMEOUT_SERVER,
                        "",
                        "",
                        reason + " at "
                                + (new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date()))
                                + ", response status is " + response.getStatus()
                                + (channel == null
                                        ? ""
                                        : ", channel: " + channel.getLocalAddress() + " -> "
                                                + channel.getRemoteAddress())
                                + ", please check provider side for detailed result.");
            }
        } finally {
            CHANNELS.remove(response.getId());
        }
    }

    private static DefaultFuture removeTimedOutFuture(long id) {
        AtomicReference<DefaultFuture> removed = new AtomicReference<>();
        FUTURES.computeIfPresent(id, (requestId, future) -> {
            future.rememberFailure(true);
            removed.set(future);
            return null;
        });
        return removed.get();
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        if (!FUTURES.remove(id, this)) {
            return false;
        }
        cancelledByCaller = true;
        observe("transport.cancel", "failure", "CANCELLED", true);
        rememberFailure(false);
        Response errorResult = new Response(id);
        errorResult.setStatus(Response.CLIENT_ERROR);
        errorResult.setErrorMessage("request future has been canceled.");
        this.doReceived(errorResult, false);
        shutdownExecutorIfNeeded(this);
        CHANNELS.remove(id);
        if (timeoutCheckTask != null) {
            timeoutCheckTask.cancel();
        }
        return true;
    }

    private static void shutdownExecutorIfNeeded(DefaultFuture future) {
        if (future == null) {
            return;
        }
        ExecutorService executor = future.getExecutor();
        if (executor instanceof ThreadlessExecutor && !executor.isShutdown()) {
            executor.shutdownNow();
        }
    }

    public void cancel() {
        this.cancel(true);
    }

    private void doReceived(Response res, boolean localTimeout) {
        if (res == null) {
            throw new IllegalStateException("response cannot be null");
        }
        if (res.getStatus() == Response.CLIENT_TIMEOUT || res.getStatus() == Response.SERVER_TIMEOUT) {
            observe("transport.timeout", "failure", isSent() ? "RESPONSE_WAIT_TIMEOUT" : "SEND_TIMEOUT", true);
            if (!localTimeout) {
                rememberFailure(false);
            }
        } else if (res.getStatus() == Response.CHANNEL_INACTIVE) {
            observe("transport.disconnect", "failure", "CHANNEL_INACTIVE", true);
            rememberFailure(false);
        } else if (!cancelledByCaller) {
            observe(
                    "transport.received",
                    res.getStatus() == Response.OK ? "success" : "failure",
                    res.getStatus() == Response.OK ? "" : "REMOTE_ERROR",
                    true);
        }
        if (res.getStatus() == Response.OK) {
            this.complete(res.getResult());
        } else if (res.getStatus() == Response.CLIENT_TIMEOUT || res.getStatus() == Response.SERVER_TIMEOUT) {
            this.completeExceptionally(
                    new TimeoutException(res.getStatus() == Response.SERVER_TIMEOUT, channel, res.getErrorMessage()));
        } else if (res.getStatus() == Response.SERIALIZATION_ERROR) {
            this.completeExceptionally(new SerializationException(res.getErrorMessage()));
        } else {
            this.completeExceptionally(new RemotingException(channel, res.getErrorMessage()));
        }
    }

    private long getId() {
        return id;
    }

    private Channel getChannel() {
        return channel;
    }

    private boolean isSent() {
        return sent > 0;
    }

    public Request getRequest() {
        return request;
    }

    private int getTimeout() {
        return timeout;
    }

    private void doSent() {
        sent = System.currentTimeMillis();
        sentNanos = System.nanoTime();
        observe("transport.sent", "success", "", false);
    }

    private void observe(String stage, String outcome, String reason, boolean elapsed) {
        DiagnosticSpan span = request.getDiagnosticSpan();
        if (span == null) {
            return;
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("requestId", id);
        details.put("timeoutMillis", timeout);
        details.put("sent", sentNanos != 0);
        details.put("serverExecutionObserved", false);
        if (elapsed) {
            long now = System.nanoTime();
            details.put("elapsedMillis", TimeUnit.NANOSECONDS.toMillis(now - startNanos));
            details.put("sendMillis", sentNanos == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(sentNanos - startNanos));
            details.put("responseWaitMillis", sentNanos == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(now - sentNanos));
        }
        DiagnosticSpan.observe(span, stage, outcome, reason, details);
    }

    private void rememberFailure(boolean localTimeout) {
        DiagnosticSpan span = request.getDiagnosticSpan();
        if (span == null && !localTimeout) {
            return;
        }
        synchronized (RECENT_FAILURES) {
            purgeRecent();
            RECENT_FAILURES.remove(id);
            RECENT_FAILURES.put(id, new RecentRequest(span, localTimeout));
            if (!recentPurgeScheduled) {
                try {
                    TIME_OUT_TIMER.get().newTimeout(new RecentPurgeTask(recentGeneration), 1, TimeUnit.MINUTES);
                    recentPurgeScheduled = true;
                } catch (RuntimeException ignored) {
                    /* Timer shutdown must not change the RPC failure. */
                }
            }
            if (RECENT_FAILURES.size() > 1024) {
                Iterator<Long> ids = RECENT_FAILURES.keySet().iterator();
                ids.next();
                ids.remove();
            }
        }
    }

    public static DiagnosticSpan findDiagnosticSpan(long id) {
        DefaultFuture future = FUTURES.get(id);
        if (future != null) {
            return future.request.getDiagnosticSpan();
        }
        synchronized (RECENT_FAILURES) {
            purgeRecent();
            RecentRequest recent = RECENT_FAILURES.get(id);
            return recent == null ? null : recent.span;
        }
    }

    private static RecentRequest takeRecent(long id) {
        synchronized (RECENT_FAILURES) {
            purgeRecent();
            return RECENT_FAILURES.remove(id);
        }
    }

    private static void purgeRecent() {
        long now = System.nanoTime();
        Iterator<RecentRequest> iterator = RECENT_FAILURES.values().iterator();
        while (iterator.hasNext()) {
            if (now - iterator.next().created < TimeUnit.MINUTES.toNanos(2)) {
                break;
            }
            iterator.remove();
        }
    }

    private static final class RecentPurgeTask implements TimerTask {
        private final long generation;

        private RecentPurgeTask(long generation) {
            this.generation = generation;
        }

        @Override
        public void run(Timeout timeout) {
            synchronized (RECENT_FAILURES) {
                if (generation != recentGeneration) {
                    return;
                }
                purgeRecent();
                if (RECENT_FAILURES.isEmpty() || timeout.timer().isStop()) {
                    recentPurgeScheduled = false;
                } else {
                    try {
                        timeout.timer().newTimeout(this, 1, TimeUnit.MINUTES);
                    } catch (RuntimeException ignored) {
                        recentPurgeScheduled = false;
                    }
                }
            }
        }
    }

    private static final class RecentRequest {
        private final DiagnosticSpan span;
        private final boolean localTimeout;
        private final long created = System.nanoTime();

        private RecentRequest(DiagnosticSpan span, boolean localTimeout) {
            this.span = span;
            this.localTimeout = localTimeout;
        }
    }

    private String getTimeoutMessage(long timerFiredNanos) {
        long nowTimestamp = System.currentTimeMillis();
        long timerElapsed = TimeUnit.NANOSECONDS.toMillis(timerFiredNanos - startNanos);
        long callbackWait = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - timerFiredNanos);
        return (sent > 0 && sent - start < timeout
                        ? "Waiting for response timeout after request was sent"
                        : "Sending request timeout in client-side")
                + " by scan timer. start time: "
                + (new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date(start))) + ", end time: "
                + (new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date(nowTimestamp))) + ","
                + (sent > 0
                        ? " client elapsed: " + (sent - start) + " ms, response wait elapsed (client observed): "
                                + (nowTimestamp - sent)
                        : " elapsed: " + (nowTimestamp - start))
                + " ms, timeout: "
                + timeout + " ms, timer elapsed: " + timerElapsed + " ms, timeout callback wait: " + callbackWait
                + " ms, request: " + (logger.isDebugEnabled() ? request : request.copyWithoutData())
                + ", channel: " + channel.getLocalAddress()
                + " -> " + channel.getRemoteAddress();
    }

    private static class TimeoutCheckTask implements TimerTask {

        private final Long requestID;

        TimeoutCheckTask(Long requestID) {
            this.requestID = requestID;
        }

        @Override
        public void run(Timeout timeout) {
            long timerFiredNanos = System.nanoTime();
            DefaultFuture future = DefaultFuture.getFuture(requestID);
            if (future == null || future.isDone()) {
                return;
            }

            ExecutorService executor = future.getExecutor();
            if (executor != null && !executor.isShutdown()) {
                try {
                    executor.execute(() -> notifyTimeout(future, timerFiredNanos));
                } catch (RejectedExecutionException e) {
                    if (executor instanceof ThreadlessExecutor && executor.isShutdown()) {
                        notifyTimeout(future, timerFiredNanos);
                        return;
                    }
                    notifyExecutionError(future, e);
                    throw e;
                }
            } else {
                notifyTimeout(future, timerFiredNanos);
            }
        }

        private void notifyTimeout(DefaultFuture future, long timerFiredNanos) {
            // create exception response.
            Response timeoutResponse = new Response(future.getId());
            // set timeout status.
            timeoutResponse.setStatus(future.isSent() ? Response.SERVER_TIMEOUT : Response.CLIENT_TIMEOUT);
            timeoutResponse.setErrorMessage(future.getTimeoutMessage(timerFiredNanos));
            // handle response.
            DefaultFuture.received(future.getChannel(), timeoutResponse, true);
        }

        private void notifyExecutionError(DefaultFuture future, Throwable e) {
            // create exception response.
            Response errorResponse = new Response(future.getId());
            // set error status
            errorResponse.setStatus(Response.SERVER_THREADPOOL_EXHAUSTED_ERROR);
            // set detailed error message
            errorResponse.setErrorMessage("Executor rejected the task for handling timeout notification: "
                    + e.getClass().getSimpleName() + " - " + e.getMessage());
            // handle response.
            DefaultFuture.received(future.getChannel(), errorResponse, true);
        }
    }
}

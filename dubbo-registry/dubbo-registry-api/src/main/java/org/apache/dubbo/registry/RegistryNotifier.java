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
package org.apache.dubbo.registry;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.diagnostics.RegistryPushTrace;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.threadpool.manager.FrameworkExecutorRepository;

import java.util.Collections;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.apache.dubbo.common.constants.CommonConstants.DEFAULT_DELAY_EXECUTE_TIMES;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.COMMON_FAILED_NOTIFY_EVENT;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.REGISTRY_FAILED_NOTIFY_EVENT;

public abstract class RegistryNotifier {

    private static final ErrorTypeAwareLogger logger = LoggerFactory.getErrorTypeAwareLogger(RegistryNotifier.class);
    private volatile long lastExecuteTime;
    private final URL url;
    private volatile PendingNotification pending;
    private long notificationId;
    private long delayTime;

    // should delay notify or not
    private final AtomicBoolean shouldDelay = new AtomicBoolean(false);
    // for the first 10 notification will be notified immediately
    private final AtomicInteger executeTime = new AtomicInteger(0);

    private ScheduledExecutorService scheduler;

    public RegistryNotifier(URL registryUrl, long delayTime) {
        this(registryUrl, delayTime, null);
    }

    public RegistryNotifier(URL registryUrl, long delayTime, ScheduledExecutorService scheduler) {
        this.url = registryUrl;
        this.delayTime = delayTime;
        if (scheduler == null) {
            this.scheduler = registryUrl
                    .getOrDefaultFrameworkModel()
                    .getBeanFactory()
                    .getBean(FrameworkExecutorRepository.class)
                    .getRegistryNotificationExecutor();
        } else {
            this.scheduler = scheduler;
        }
    }

    public synchronized void notify(Object rawAddresses) {
        long notifyTime = System.currentTimeMillis();
        long delta = (notifyTime - lastExecuteTime) - delayTime;

        // more than 10 calls && next execute time is in the future
        boolean delay = shouldDelay.get() && delta < 0;
        // when the scheduler is shutdown, no notification is sent
        if (scheduler.isShutdown()) {
            if (logger.isWarnEnabled()) {
                logger.warn(
                        COMMON_FAILED_NOTIFY_EVENT,
                        "",
                        "",
                        "Notification scheduler is off, no notifications are sent. Registry URL:  " + url);
            }
            return;
        }

        long requestedDelay = delay ? -delta : 0;
        PendingNotification current =
                new PendingNotification(++notificationId, rawAddresses, System.nanoTime(), requestedDelay);
        pending = current;
        NotificationTask task = new NotificationTask(this, current.id);
        try {
            if (delay) {
                scheduler.schedule(task, requestedDelay, TimeUnit.MILLISECONDS);
            } else {
                // check if more than 10 calls
                if (!shouldDelay.get() && executeTime.incrementAndGet() > DEFAULT_DELAY_EXECUTE_TIMES) {
                    shouldDelay.set(true);
                }
                scheduler.submit(task);
            }
        } catch (RuntimeException e) {
            clear(current);
            throw e;
        }
    }

    private synchronized void clear(PendingNotification notification) {
        if (pending == notification) {
            pending = null;
        }
    }

    public long getDelayTime() {
        return delayTime;
    }

    /**
     * notification of instance addresses (aka providers).
     *
     * @param rawAddresses data.
     */
    protected abstract void doNotify(Object rawAddresses);

    private static final class PendingNotification {
        private final long id;
        private final Object addresses;
        private final long queuedAtNanos;
        private final long requestedDelayMillis;
        private final RegistryPushTrace trace;

        private PendingNotification(long id, Object addresses, long queuedAtNanos, long requestedDelayMillis) {
            this.id = id;
            this.addresses = addresses;
            this.queuedAtNanos = queuedAtNanos;
            this.requestedDelayMillis = requestedDelayMillis;
            this.trace = RegistryPushTrace.current();
        }
    }

    public static class NotificationTask implements Runnable {
        private final RegistryNotifier listener;
        private final long notificationId;

        public NotificationTask(RegistryNotifier listener, long notificationId) {
            this.listener = listener;
            this.notificationId = notificationId;
        }

        @Override
        public void run() {
            PendingNotification notification = listener.pending;
            if (notification == null || notification.id != notificationId) {
                if (logger.isDebugEnabled()) {
                    logger.debug("Registry notification {} was superseded", notificationId);
                }
                return;
            }
            long started = System.nanoTime();
            boolean success = false;
            try {
                if (notification.trace != null) {
                    notification.trace.record(
                            "notification.dispatch",
                            "pending",
                            "",
                            Collections.singletonMap(
                                    "queueMicros",
                                    TimeUnit.NANOSECONDS.toMicros(started - notification.queuedAtNanos)));
                }
                RegistryPushTrace.run(notification.trace, () -> listener.doNotify(notification.addresses));
                listener.lastExecuteTime = System.currentTimeMillis();
                success = true;
            } catch (Throwable t) {
                logger.error(REGISTRY_FAILED_NOTIFY_EVENT, "", "", "Error occurred when notify directory. ", t);
            } finally {
                listener.clear(notification);
                if (notification.trace != null) {
                    notification.trace.record(
                            "notification.complete",
                            success ? "success" : "failure",
                            success ? "" : "NOTIFICATION_FAILED",
                            Collections.emptyMap());
                }
                if (logger.isDebugEnabled()) {
                    logger.debug(
                            "Registry notification {} at {} completed. Queue wait={} ms, scheduled delay={} ms, "
                                    + "refresh={} ms, success={}",
                            notificationId,
                            listener.url.getAddress(),
                            TimeUnit.NANOSECONDS.toMillis(started - notification.queuedAtNanos),
                            notification.requestedDelayMillis,
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                            success);
                }
            }
        }
    }
}

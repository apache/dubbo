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
package org.apache.dubbo.common.threadpool;

import org.apache.dubbo.common.logger.Logger;
import org.apache.dubbo.common.logger.LoggerFactory;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * The most important difference between this Executor and other normal Executor is that this one doesn't manage
 * any thread.
 * <p>
 * Tasks submitted to this executor through {@link #execute(Runnable)} will not get scheduled to a specific thread, though normal executors always do the schedule.
 * Those tasks are stored in a non-blocking queue and are executed on the calling thread of
 * {@link #waitAndDrain(long)} or {@link #shutdownNow()} (also invoked by {@link #shutdown()}).
 */
public class ThreadlessExecutor extends AbstractExecutorService {
    private static final Logger logger = LoggerFactory.getLogger(ThreadlessExecutor.class.getName());

    private static final Object SHUTDOWN = new Object();

    private final Queue<Runnable> queue = new ConcurrentLinkedQueue<>();
    private final Queue<RunnableWrapper> shutdownHooks = new ConcurrentLinkedQueue<>();
    private volatile boolean shutdownHooksExecuted;

    /**
     * Holds the single thread waiting in {@link #waitAndDrain(long)}, {@code null} when idle,
     * or the {@code SHUTDOWN} sentinel once shutdown begins.
     */
    private final AtomicReference<Object> waiter = new AtomicReference<>();

    /**
     * Drains queued tasks on the calling thread, waiting until a task is available if the queue is empty.
     * <p>
     * Only one thread can wait at a time. If the queue is empty and another thread is already waiting,
     * or if this executor has been shut down, this method does not wait; it drains any tasks currently
     * in the queue and returns.
     * <p>
     * If the current thread becomes the waiter and no task arrives before {@code deadline} (compared
     * against {@link System#nanoTime()}), this method returns without running a task. If shutdown begins
     * while waiting, it stops waiting, drains any remaining queued tasks, and returns.
     *
     * @param deadline absolute deadline in nanoseconds (from {@link System#nanoTime()})
     * @throws InterruptedException if the current thread is interrupted before entering or while waiting
     */
    public void waitAndDrain(long deadline) throws InterruptedException {
        throwIfInterrupted();
        Runnable runnable = queue.poll();
        if (runnable == null) {
            if (waiter.compareAndSet(null, Thread.currentThread())) {
                try {
                    while ((runnable = queue.poll()) == null && waiter.get() == Thread.currentThread()) {
                        long restTime = deadline - System.nanoTime();
                        if (restTime <= 0) {
                            return;
                        }
                        LockSupport.parkNanos(this, restTime);
                        throwIfInterrupted();
                    }
                } finally {
                    waiter.compareAndSet(Thread.currentThread(), null);
                }
            }
        }
        do {
            if (runnable != null) {
                runnable.run();
            }
        } while ((runnable = queue.poll()) != null);
    }

    private static void throwIfInterrupted() throws InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
    }

    /**
     * Adds the task to the non-blocking queue and unparks the current waiter (if any) if not shut down.
     * If shutdown has already started, attempts to remove the task and throws {@link RejectedExecutionException}
     * if removal succeeds.
     *
     * @param runnable the task to execute
     */
    @Override
    public void execute(Runnable runnable) {
        RunnableWrapper run = new RunnableWrapper(runnable);
        queue.add(run);
        Object waiter = this.waiter.get();
        if (waiter != SHUTDOWN) {
            LockSupport.unpark((Thread) waiter);
        } else if (queue.remove(run)) {
            throw new RejectedExecutionException();
        }
    }

    /**
     * Registers cleanup to run once after shutdown drains the queued tasks.
     * If shutdown has already drained the queue, runs the cleanup immediately.
     */
    public void addShutdownHook(Runnable hook) {
        RunnableWrapper wrapped = new RunnableWrapper(Objects.requireNonNull(hook, "hook"));
        if (shutdownHooksExecuted) {
            wrapped.run();
            return;
        }
        shutdownHooks.add(wrapped);
        if (shutdownHooksExecuted && shutdownHooks.remove(wrapped)) {
            wrapped.run();
        }
    }

    @Override
    public void shutdown() {
        shutdownNow();
    }

    @Override
    public List<Runnable> shutdownNow() {
        Object previousWaiter = waiter.getAndSet(SHUTDOWN);
        if (previousWaiter == SHUTDOWN) {
            return Collections.emptyList();
        }
        LockSupport.unpark((Thread) previousWaiter);
        Runnable runnable;
        while ((runnable = queue.poll()) != null) {
            runnable.run();
        }
        shutdownHooksExecuted = true;
        while ((runnable = shutdownHooks.poll()) != null) {
            runnable.run();
        }
        return Collections.emptyList();
    }

    @Override
    public boolean isShutdown() {
        return waiter.get() == SHUTDOWN;
    }

    @Override
    public boolean isTerminated() {
        return isShutdown();
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
        return false;
    }

    private static class RunnableWrapper implements Runnable {
        private final Runnable runnable;

        public RunnableWrapper(Runnable runnable) {
            this.runnable = runnable;
        }

        @Override
        public void run() {
            try {
                runnable.run();
            } catch (Throwable t) {
                logger.info(t);
            }
        }
    }
}

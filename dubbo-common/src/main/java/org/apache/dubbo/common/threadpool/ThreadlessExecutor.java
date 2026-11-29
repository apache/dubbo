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
 * Those tasks are stored in a blocking queue and will only be executed when a thread calls {@link #waitAndDrain()}, the thread executing the task
 * is exactly the same as the one calling waitAndDrain.
 */
public class ThreadlessExecutor extends AbstractExecutorService {
    private static final Logger logger = LoggerFactory.getLogger(ThreadlessExecutor.class.getName());

    private static final Object SHUTDOWN = new Object();

    private final Queue<Runnable> queue = new ConcurrentLinkedQueue<>();
    private final Queue<RunnableWrapper> shutdownHooks = new ConcurrentLinkedQueue<>();

    private volatile boolean shutdownHooksExecuted;

    /**
     * Wait thread. It must be visible to other threads and does not need to be thread-safe
     */
    private final AtomicReference<Object> waiter = new AtomicReference<>();

    /**
     * Waits until there is a task, executes the task and all queued tasks (if there're any). The task is either a normal
     * response or a timeout response.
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
     * If the calling thread is still waiting for a callback task, add the task into the blocking queue to wait for schedule.
     * Otherwise, submit to shared callback executor directly.
     *
     * @param runnable
     */
    @Override
    public void execute(Runnable runnable) {
        RunnableWrapper run = new RunnableWrapper(runnable);
        queue.add(run);
        Object currentWaiter = waiter.get();
        if (currentWaiter != SHUTDOWN) {
            LockSupport.unpark((Thread) currentWaiter);
        } else if (queue.remove(run)) {
            throw new RejectedExecutionException();
        }
    }

    /**
     * Registers cleanup that runs once during shutdown, after tasks remaining in the queue have been drained.
     */
    public void addShutdownHook(Runnable hook) {
        Objects.requireNonNull(hook, "hook");
        RunnableWrapper wrappedHook = new RunnableWrapper(hook);
        if (shutdownHooksExecuted) {
            wrappedHook.run();
            return;
        }
        shutdownHooks.add(wrappedHook);
        if (shutdownHooksExecuted && shutdownHooks.remove(wrappedHook)) {
            wrappedHook.run();
        }
    }

    /**
     * The following methods are still not supported
     */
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

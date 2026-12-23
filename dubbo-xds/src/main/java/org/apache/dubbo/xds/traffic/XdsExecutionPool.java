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

import org.apache.dubbo.common.utils.NamedThreadFactory;
import org.apache.dubbo.rpc.TriRpcStatus;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/** Process-wide, reference-leased execution. Admission reserves capacity for terminal delivery too. */
public final class XdsExecutionPool {
    public static final int WORKERS = 4;
    public static final int REFERENCE_WORKERS = 2;
    public static final int PROCESS_CALLS = 1024;
    public static final int REFERENCE_CALLS = 128;
    // Four work items and four timers per admitted call, including running/cancelled work.
    private static final int ITEMS_PER_CALL = 4;
    private static final Object LOCK = new Object();
    private static final ThreadLocal<Permit> WORKER_PERMIT = new ThreadLocal<>();
    private static Pool current;
    private static long rejected;

    private XdsExecutionPool() {}

    static Lease acquire() {
        synchronized (LOCK) {
            boolean interrupted = false;
            while (current != null && current.stopping) {
                try {
                    LOCK.wait();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
            if (current == null) current = new Pool();
            current.owners++;
            return new Lease(current);
        }
    }

    static void buffersReleased() {
        synchronized (LOCK) {
            if (current != null) current.stopIfIdle();
        }
    }

    static int timerQueueSize() {
        synchronized (LOCK) {
            return current == null ? 0 : current.timer.getQueue().size();
        }
    }

    public static Snapshot snapshot() {
        synchronized (LOCK) {
            Pool p = current;
            return new Snapshot(
                    p == null ? 0 : p.calls,
                    p == null ? 0 : p.pending,
                    p == null ? 0 : p.running,
                    p == null ? 0 : p.timers,
                    p == null ? 0 : p.owners,
                    XdsBufferBudget.processBytes(),
                    rejected + XdsBufferBudget.rejected());
        }
    }

    public static final class Snapshot {
        public final int active;
        public final int pending;
        public final int workers;
        public final int timers;
        public final int owners;
        public final long bytes;
        public final long rejected;

        Snapshot(int active, int pending, int workers, int timers, int owners, long bytes, long rejected) {
            this.active = active;
            this.pending = pending;
            this.workers = workers;
            this.timers = timers;
            this.owners = owners;
            this.bytes = bytes;
            this.rejected = rejected;
        }
    }

    static final class Lease implements AutoCloseable {
        final XdsBufferBudget.Reference buffers = new XdsBufferBudget.Reference();
        private final Pool pool;
        private final Deque<Job> queue = new ArrayDeque<>();
        private int calls;
        private int running;
        private int timers;
        private long rejected;
        private boolean closed;

        private Lease(Pool pool) {
            this.pool = pool;
        }

        Permit admit() {
            synchronized (LOCK) {
                if (closed || calls == REFERENCE_CALLS || pool.calls == PROCESS_CALLS) {
                    rejected++;
                    XdsExecutionPool.rejected++;
                    throw TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                            .withDescription("xDS reference/process execution budget exhausted or closed")
                            .asException();
                }
                calls++;
                pool.calls++;
                return new Permit(this);
            }
        }

        Snapshot snapshot() {
            synchronized (LOCK) {
                return new Snapshot(
                        calls,
                        queue.size(),
                        running,
                        timers,
                        closed ? 0 : 1,
                        buffers.bytes(),
                        rejected + buffers.rejected());
            }
        }

        @Override
        public void close() {
            synchronized (LOCK) {
                if (closed) return;
                closed = true;
                pool.owners--;
                pool.stopIfIdle();
            }
        }
    }

    static final class Permit implements AutoCloseable {
        private final Lease lease;
        private final Set<Job> jobs = new HashSet<>();
        private final Set<Alarm> alarms = new HashSet<>();
        private int work;
        private int timers;
        private boolean closed;
        private boolean released;

        private Permit(Lease lease) {
            this.lease = lease;
        }

        XdsBufferBudget.Reservation encode(Callable<XdsBufferBudget.Reservation> codec) throws Exception {
            if (WORKER_PERMIT.get() == this) return codec.call();
            Object handoff = new Object();
            AtomicReference<XdsBufferBudget.Reservation> result = new AtomicReference<>();
            AtomicReference<Exception> failure = new AtomicReference<>();
            boolean[] abandoned = {false};
            FutureTask<Void> job = execute(() -> {
                try {
                    XdsBufferBudget.Reservation encoded = codec.call();
                    synchronized (handoff) {
                        if (abandoned[0]) encoded.close();
                        else result.set(encoded);
                    }
                } catch (Exception error) {
                    failure.set(error);
                }
            });
            boolean received = false;
            try {
                job.get();
                if (failure.get() != null) throw failure.get();
                received = true;
                return result.get();
            } finally {
                if (!received) {
                    synchronized (handoff) {
                        abandoned[0] = true;
                        XdsBufferBudget.Reservation encoded = result.getAndSet(null);
                        if (encoded != null) encoded.close();
                    }
                    job.cancel(false);
                }
            }
        }

        FutureTask<Void> execute(Runnable action) {
            synchronized (LOCK) {
                check(work);
                work++;
                Job job = new Job(this, action);
                jobs.add(job);
                if (lease.queue.isEmpty()) lease.pool.ready.addLast(lease);
                lease.queue.addLast(job);
                lease.pool.pending++;
                lease.pool.startWorkers();
                LOCK.notifyAll();
                return job;
            }
        }

        ScheduledFuture<?> schedule(Runnable action, long delay, TimeUnit unit) {
            synchronized (LOCK) {
                check(timers);
                timers++;
                lease.timers++;
                lease.pool.timers++;
                Alarm alarm = new Alarm(this, action);
                alarms.add(alarm);
                alarm.future = lease.pool.timer.schedule(alarm, Math.max(0, delay), unit);
                return alarm;
            }
        }

        private void check(int items) {
            if (closed || items >= ITEMS_PER_CALL) {
                lease.rejected++;
                rejected++;
                throw TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                        .withDescription("xDS admitted call work item budget exhausted")
                        .asException();
            }
        }

        void cancelPending() {
            synchronized (LOCK) {
                for (Job job : new ArrayList<>(jobs)) {
                    if (!job.started) job.cancel(false);
                }
                for (Alarm alarm : new ArrayList<>(alarms)) alarm.cancel(false);
            }
        }

        @Override
        public void close() {
            synchronized (LOCK) {
                closed = true;
                cancelPending();
                releaseIfIdle();
            }
        }

        private void releaseIfIdle() {
            if (!closed || released || work != 0 || timers != 0) return;
            released = true;
            lease.calls--;
            lease.pool.calls--;
            lease.pool.stopIfIdle();
        }
    }

    private static final class Job extends FutureTask<Void> {
        private final Permit permit;
        private boolean started;
        private boolean released;

        Job(Permit permit, Runnable action) {
            super(action, null);
            this.permit = permit;
        }

        @Override
        public boolean cancel(boolean interrupt) {
            synchronized (LOCK) {
                boolean cancelled = super.cancel(false);
                if (cancelled && !started && !released) {
                    Lease lease = permit.lease;
                    lease.queue.remove(this);
                    if (lease.queue.isEmpty()) lease.pool.ready.remove(lease);
                    lease.pool.pending--;
                    release();
                }
                return cancelled;
            }
        }

        private void release() {
            if (released) return;
            released = true;
            permit.jobs.remove(this);
            permit.work--;
            permit.releaseIfIdle();
        }
    }

    private static final class Alarm implements ScheduledFuture<Object>, Runnable {
        private final Permit permit;
        private Runnable action;
        private ScheduledFuture<?> future;
        private boolean started;
        private boolean released;

        Alarm(Permit permit, Runnable action) {
            this.permit = permit;
            this.action = action;
        }

        @Override
        public void run() {
            Runnable task;
            synchronized (LOCK) {
                if (released) return;
                started = true;
                task = action;
            }
            try {
                // Only state transitions/enqueue belong here, never application callbacks.
                task.run();
            } finally {
                synchronized (LOCK) {
                    release();
                }
            }
        }

        private void release() {
            if (released) return;
            released = true;
            action = null;
            permit.alarms.remove(this);
            permit.timers--;
            permit.lease.timers--;
            permit.lease.pool.timers--;
            permit.releaseIfIdle();
        }

        public boolean cancel(boolean interrupt) {
            synchronized (LOCK) {
                boolean cancelled = future.cancel(false);
                if (cancelled && !started) release();
                return cancelled;
            }
        }

        public boolean isCancelled() {
            return future.isCancelled();
        }

        public boolean isDone() {
            return future.isDone();
        }

        public Object get() throws InterruptedException, ExecutionException {
            return future.get();
        }

        public Object get(long timeout, TimeUnit unit)
                throws InterruptedException, ExecutionException, TimeoutException {
            return future.get(timeout, unit);
        }

        public long getDelay(TimeUnit unit) {
            return future.getDelay(unit);
        }

        public int compareTo(Delayed other) {
            return future.compareTo(other);
        }
    }

    private static final class Pool {
        private final Deque<Lease> ready = new ArrayDeque<>();
        private final ScheduledThreadPoolExecutor timer =
                new ScheduledThreadPoolExecutor(1, new NamedThreadFactory("dubbo-xds-timer", true));
        private int owners;
        private int calls;
        private int pending;
        private int running;
        private int timers;
        private int threads;
        private boolean started;
        private boolean stopping;

        Pool() {
            timer.setRemoveOnCancelPolicy(true);
            timer.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            timer.setKeepAliveTime(30, TimeUnit.SECONDS);
            timer.allowCoreThreadTimeOut(true);
        }

        void startWorkers() {
            if (started) return;
            started = true;
            NamedThreadFactory factory = new NamedThreadFactory("dubbo-xds-worker", true);
            for (int i = 0; i < WORKERS; i++) {
                threads++;
                factory.newThread(this::work).start();
            }
        }

        private Job take() throws InterruptedException {
            for (; ; ) {
                if (stopping) return null;
                int size = ready.size();
                for (int i = 0; i < size; i++) {
                    Lease lease = ready.removeFirst();
                    if (lease.running >= REFERENCE_WORKERS) {
                        ready.addLast(lease);
                        continue;
                    }
                    Job job = lease.queue.removeFirst();
                    if (!lease.queue.isEmpty()) ready.addLast(lease);
                    pending--;
                    running++;
                    lease.running++;
                    job.started = true;
                    return job;
                }
                LOCK.wait();
            }
        }

        private void work() {
            try {
                for (; ; ) {
                    Job job;
                    synchronized (LOCK) {
                        job = take();
                    }
                    if (job == null) return;
                    try {
                        WORKER_PERMIT.set(job.permit);
                        job.run();
                    } finally {
                        WORKER_PERMIT.remove();
                        synchronized (LOCK) {
                            running--;
                            job.permit.lease.running--;
                            job.release();
                            LOCK.notifyAll();
                        }
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                synchronized (LOCK) {
                    threads--;
                    if (threads == 0 && stopping) retire();
                }
            }
        }

        void stopIfIdle() {
            if (owners != 0
                    || calls != 0
                    || pending != 0
                    || running != 0
                    || timers != 0
                    || XdsBufferBudget.processBytes() != 0
                    || stopping) return;
            stopping = true;
            timer.shutdown();
            LOCK.notifyAll();
            if (threads == 0) retire();
        }

        private void retire() {
            // The timer has no live alarms; shutdown removes its final idle thread.
            if (current == this) current = null;
            LOCK.notifyAll();
        }
    }
}

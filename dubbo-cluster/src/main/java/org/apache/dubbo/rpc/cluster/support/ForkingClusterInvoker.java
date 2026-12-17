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
package org.apache.dubbo.rpc.cluster.support;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.threadlocal.NamedInternalThreadFactory;
import org.apache.dubbo.common.threadpool.manager.FrameworkExecutorRepository;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.LoadBalance;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.apache.dubbo.common.constants.CommonConstants.DEFAULT_TIMEOUT;
import static org.apache.dubbo.common.constants.CommonConstants.FORKS_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.TIMEOUT_KEY;
import static org.apache.dubbo.rpc.cluster.Constants.DEFAULT_FORKS;

/**
 * NOTICE! This implementation does not work well with async call.
 * <p>
 * Invoke a specific number of invokers concurrently, usually used for demanding real-time operations, but need to waste more service resources.
 *
 * <a href="http://en.wikipedia.org/wiki/Fork_(topology)">Fork</a>
 */
public class ForkingClusterInvoker<T> extends AbstractClusterInvoker<T> {

    /**
     * Use {@link NamedInternalThreadFactory} to produce {@link org.apache.dubbo.common.threadlocal.InternalThread}
     * which with the use of {@link org.apache.dubbo.common.threadlocal.InternalThreadLocal} in {@link RpcContext}.
     */
    private final ExecutorService executor;

    public ForkingClusterInvoker(Directory<T> directory) {
        super(directory);
        executor = directory
                .getUrl()
                .getOrDefaultFrameworkModel()
                .getBeanFactory()
                .getBean(FrameworkExecutorRepository.class)
                .getSharedExecutor();
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public Result doInvoke(final Invocation invocation, List<Invoker<T>> invokers, LoadBalance loadbalance)
            throws RpcException {
        try {
            final List<Invoker<T>> selected;
            final int forks = getUrl().getParameter(FORKS_KEY, DEFAULT_FORKS);
            final int timeout = getUrl().getParameter(TIMEOUT_KEY, DEFAULT_TIMEOUT);
            if (forks <= 0 || forks >= invokers.size()) {
                selected = invokers;
            } else {
                selected = new ArrayList<>(forks);
                while (selected.size() < forks) {
                    Invoker<T> invoker = select(loadbalance, invocation, invokers, selected);
                    if (selected.contains(invoker)) {
                        invoker = selectRemaining(loadbalance, invocation, invokers, selected);
                        if (invoker == null) {
                            break;
                        }
                    }
                    selected.add(invoker);
                }
            }
            RpcContext.getServiceContext().setInvokers((List) selected);
            final AtomicInteger count = new AtomicInteger();
            final BlockingQueue<Object> ref = new LinkedBlockingQueue<>(1);
            selected.forEach(invoker -> {
                URL consumerUrl = RpcContext.getServiceContext().getConsumerUrl();
                Invocation subInvocation = RpcDiagnostics.copyForAttempt(invocation);
                CompletableFuture.<Object>supplyAsync(
                                () -> {
                                    if (ref.size() > 0) {
                                        return null;
                                    }
                                    return invokeWithContextAsync(invoker, subInvocation, consumerUrl);
                                },
                                executor)
                        .whenComplete((v, t) -> {
                            if (t == null) {
                                ref.offer(v);
                            } else {
                                int value = count.incrementAndGet();
                                if (value >= selected.size()) {
                                    ref.offer(t);
                                }
                            }
                        });
            });
            try {
                Object ret = ref.poll(timeout, TimeUnit.MILLISECONDS);
                if (ret == null) {
                    throw new RpcException(
                            RpcException.TIMEOUT_EXCEPTION,
                            "Failed to forking invoke provider " + selected
                                    + ", but no luck to perform the invocation. Timeout: " + timeout + "ms elapsed.");
                }
                if (ret instanceof Throwable) {
                    Throwable e = ret instanceof CompletionException
                            ? ((CompletionException) ret).getCause()
                            : (Throwable) ret;
                    throw new RpcException(
                            e instanceof RpcException ? ((RpcException) e).getCode() : RpcException.UNKNOWN_EXCEPTION,
                            "Failed to forking invoke provider " + selected
                                    + ", but no luck to perform the invocation. " + "Last error is: " + e.getMessage(),
                            e.getCause() != null ? e.getCause() : e);
                }
                return (Result) ret;
            } catch (InterruptedException e) {
                throw new RpcException(
                        "Failed to forking invoke provider " + selected + ", "
                                + "but no luck to perform the invocation. Last error is: " + e.getMessage(),
                        e);
            }
        } finally {
            // clear attachments which is binding to current thread.
            RpcContext.getClientAttachment().clearAttachments();
        }
    }

    // Reselection can return a previous provider when its sample misses every other available peer.
    // Give the load balancer one pass over the remaining peers before reducing the fan-out.
    private Invoker<T> selectRemaining(
            LoadBalance loadbalance, Invocation invocation, List<Invoker<T>> invokers, List<Invoker<T>> selected) {
        List<Invoker<T>> remaining = new ArrayList<>();
        for (Invoker<T> candidate : invokers) {
            if (!selected.contains(candidate) && (!availableCheck || candidate.isAvailable())) {
                remaining.add(candidate);
            }
        }
        if (remaining.isEmpty()) {
            return null;
        }
        Invoker<T> invoker = select(loadbalance, invocation, remaining, selected);
        return remaining.contains(invoker) ? invoker : null;
    }
}

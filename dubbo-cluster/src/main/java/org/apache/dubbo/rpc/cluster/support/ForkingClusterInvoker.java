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
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.InvokeMode;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.LoadBalance;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;
import org.apache.dubbo.rpc.support.RpcUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.apache.dubbo.common.constants.CommonConstants.DEFAULT_TIMEOUT;
import static org.apache.dubbo.common.constants.CommonConstants.FORKS_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.TIMEOUT_KEY;
import static org.apache.dubbo.rpc.cluster.Constants.DEFAULT_FORKS;

/**
 * The first fork to complete wins. A fork whose result future completes
 * exceptionally (for example on timeout or a broken connection) counts as a
 * failed fork, just like a fork that throws, so a fast failure does not beat
 * a slower success. In async invoke mode (derived from the invocation and
 * consumer URL, since nobody preselects it before the cluster layer) the
 * returned result future is completed by that first success, exceptionally
 * once every fork failed, or exceptionally when the fork timeout elapses
 * with no fork completed.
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

    private final ScheduledExecutorService scheduledExecutor;

    public ForkingClusterInvoker(Directory<T> directory) {
        super(directory);
        FrameworkExecutorRepository executorRepository = directory
                .getUrl()
                .getOrDefaultFrameworkModel()
                .getBeanFactory()
                .getBean(FrameworkExecutorRepository.class);
        executor = executorRepository.getSharedExecutor();
        scheduledExecutor = executorRepository.getSharedScheduledExecutor();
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
                    if (!selected.contains(invoker)) {
                        // Avoid add the same invoker several times.
                        selected.add(invoker);
                    }
                }
            }
            RpcContext.getServiceContext().setInvokers((List) selected);
            // Nobody preselects the invoke mode before the cluster layer in
            // the normal proxy path, so derive it the same way
            // MockClusterInvoker does: a preselected mode wins, otherwise a
            // CompletableFuture return type means FUTURE and the async
            // attachment/URL parameter means ASYNC.
            final InvokeMode invokeMode = RpcUtils.getInvokeMode(getUrl(), invocation);
            if (invocation instanceof RpcInvocation) {
                ((RpcInvocation) invocation).setInvokeMode(invokeMode);
            }
            final boolean asyncMode = invokeMode == InvokeMode.ASYNC || invokeMode == InvokeMode.FUTURE;
            final CompletableFuture<AppResponse> combined = asyncMode ? new CompletableFuture<>() : null;
            if (combined != null) {
                // Keep the fork timeout in async mode too: if no fork
                // completes in time, finish the returned future
                // exceptionally instead of leaving the caller waiting
                // forever. The caller thread itself never blocks.
                ScheduledFuture<?> timeoutFuture = scheduledExecutor.schedule(
                        () -> combined.completeExceptionally(new RpcException(
                                RpcException.TIMEOUT_EXCEPTION,
                                "Failed to forking invoke provider " + selected
                                        + ", but no luck to perform the invocation. Timeout: " + timeout
                                        + "ms elapsed.")),
                        Math.max(timeout, 0),
                        TimeUnit.MILLISECONDS);
                combined.whenComplete((response, error) -> timeoutFuture.cancel(false));
            }
            final AtomicInteger count = new AtomicInteger();
            final BlockingQueue<Object> ref = new LinkedBlockingQueue<>(1);
            selected.forEach(invoker -> {
                URL consumerUrl = RpcContext.getServiceContext().getConsumerUrl();
                Invocation subInvocation = RpcDiagnostics.copyForAttempt(invocation);
                CompletableFuture.<Object>supplyAsync(
                                () -> {
                                    if (ref.size() > 0 || (combined != null && combined.isDone())) {
                                        return null;
                                    }
                                    return invokeWithContextAsync(invoker, subInvocation, consumerUrl);
                                },
                                executor)
                        .whenComplete((v, t) -> {
                            if (t != null) {
                                recordFailure(t, selected, count, ref, combined);
                            } else if (v instanceof AsyncRpcResult) {
                                // The protocol invoker returns before the call
                                // completes, so winning must wait for the result
                                // future: offering the result here would let the
                                // first dispatched fork win however it ends.
                                ((AsyncRpcResult) v).getResponseFuture().whenComplete((response, error) -> {
                                    if (error == null) {
                                        recordSuccess((Result) v, response, invocation, ref, combined);
                                    } else {
                                        recordFailure(error, selected, count, ref, combined);
                                    }
                                });
                            } else if (v != null) {
                                recordSuccess((Result) v, null, invocation, ref, combined);
                            }
                            // v == null: this fork was skipped because another
                            // fork already won, so it is neither success nor failure.
                        });
            });
            if (asyncMode) {
                return new AsyncRpcResult(combined, invocation);
            }
            try {
                Object ret = ref.poll(timeout, TimeUnit.MILLISECONDS);
                if (ret == null) {
                    throw new RpcException(
                            RpcException.TIMEOUT_EXCEPTION,
                            "Failed to forking invoke provider " + selected
                                    + ", but no luck to perform the invocation. Timeout: " + timeout + "ms elapsed.");
                }
                if (ret instanceof Throwable) {
                    throw toRpcException((Throwable) ret, selected);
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

    private void recordSuccess(
            Result result,
            AppResponse response,
            Invocation invocation,
            BlockingQueue<Object> ref,
            CompletableFuture<AppResponse> combined) {
        if (combined != null) {
            combined.complete(response != null ? response : toAppResponse(result, invocation));
        } else {
            ref.offer(result);
        }
    }

    private void recordFailure(
            Throwable error,
            List<Invoker<T>> selected,
            AtomicInteger count,
            BlockingQueue<Object> ref,
            CompletableFuture<AppResponse> combined) {
        if (count.incrementAndGet() >= selected.size()) {
            if (combined != null) {
                // Same contract as the blocking path: unwrap the
                // CompletionException a throwing fork surfaces as and
                // complete with an RpcException, not the raw wrapper.
                combined.completeExceptionally(toRpcException(error, selected));
            } else {
                ref.offer(error);
            }
        }
    }

    private RpcException toRpcException(Throwable error, List<Invoker<T>> selected) {
        Throwable e = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        return new RpcException(
                e instanceof RpcException ? ((RpcException) e).getCode() : RpcException.UNKNOWN_EXCEPTION,
                "Failed to forking invoke provider " + selected + ", but no luck to perform the invocation. "
                        + "Last error is: " + e.getMessage(),
                e.getCause() != null ? e.getCause() : e);
    }

    private AppResponse toAppResponse(Result result, Invocation invocation) {
        if (result instanceof AppResponse) {
            return (AppResponse) result;
        }
        AppResponse response = new AppResponse(invocation);
        response.setValue(result.getValue());
        if (result.hasException()) {
            response.setException(result.getException());
        }
        response.addObjectAttachments(result.getObjectAttachments());
        return response;
    }
}

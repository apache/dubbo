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
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.FutureContext;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.LoadBalance;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

import static org.apache.dubbo.common.constants.LoggerCodeConstants.CLUSTER_ERROR_RESPONSE;

/**
 * BroadcastClusterInvoker
 */
public class BroadcastClusterInvoker<T> extends AbstractClusterInvoker<T> {

    private static final ErrorTypeAwareLogger logger =
            LoggerFactory.getErrorTypeAwareLogger(BroadcastClusterInvoker.class);
    private static final String BROADCAST_FAIL_PERCENT_KEY = "broadcast.fail.percent";
    private static final int MAX_BROADCAST_FAIL_PERCENT = 100;
    private static final int MIN_BROADCAST_FAIL_PERCENT = 0;

    public BroadcastClusterInvoker(Directory<T> directory) {
        super(directory);
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public Result doInvoke(final Invocation invocation, List<Invoker<T>> invokers, LoadBalance loadbalance)
            throws RpcException {
        RpcContext.getServiceContext().setInvokers((List) invokers);
        RpcException exception = null;
        Result result = null;
        URL url = getUrl();
        // The value range of broadcast.fail.percent must be 0～100.
        // 100 means that an exception will be thrown last, and 0 means that as long as an exception occurs, it will be
        // thrown.
        // see https://github.com/apache/dubbo/pull/7174
        int broadcastFailPercent = url.getParameter(BROADCAST_FAIL_PERCENT_KEY, MAX_BROADCAST_FAIL_PERCENT);

        if (broadcastFailPercent < MIN_BROADCAST_FAIL_PERCENT || broadcastFailPercent > MAX_BROADCAST_FAIL_PERCENT) {
            logger.info(String.format(
                    "The value corresponding to the broadcast.fail.percent parameter must be between 0 and 100. "
                            + "The current setting is %s, which is reset to 100.",
                    broadcastFailPercent));
            broadcastFailPercent = MAX_BROADCAST_FAIL_PERCENT;
        }

        int failThresholdIndex = invokers.size() * broadcastFailPercent / MAX_BROADCAST_FAIL_PERCENT;
        int failIndex = 0;
        // One entry per invoked provider, in invocation order: a Result, or the RpcException of a
        // failure that is already known synchronously. Async failures only become known when the
        // provider future completes, so they are evaluated from the Result entries afterwards.
        List<Object> outcomes = new ArrayList<>(invokers.size());
        boolean hasPendingResult = false;
        for (int i = 0, invokersSize = invokers.size(); i < invokersSize; i++) {
            Invoker<T> invoker = invokers.get(i);
            RpcContext.RestoreContext restoreContext = new RpcContext.RestoreContext();
            boolean recorded = false;
            try {
                RpcInvocation subInvocation = new RpcInvocation(
                        invocation.getTargetServiceUniqueName(),
                        invocation.getServiceModel(),
                        invocation.getMethodName(),
                        invocation.getServiceName(),
                        invocation.getProtocolServiceKey(),
                        invocation.getParameterTypes(),
                        invocation.getArguments(),
                        invocation.copyObjectAttachments(),
                        invocation.getInvoker(),
                        Collections.synchronizedMap(new HashMap<>(invocation.getAttributes())),
                        invocation instanceof RpcInvocation ? ((RpcInvocation) invocation).getInvokeMode() : null);
                result = invokeWithContext(invoker, subInvocation);
                if (result instanceof AsyncRpcResult
                        && !((AsyncRpcResult) result).getResponseFuture().isDone()) {
                    // Still in flight: hasException() cannot see its eventual failure yet.
                    hasPendingResult = true;
                    outcomes.add(result);
                    recorded = true;
                } else if (null != result && result.hasException()) {
                    Throwable resultException = result.getException();
                    if (null != resultException) {
                        exception = getRpcException(result.getException());
                        outcomes.add(exception);
                        recorded = true;
                        logger.warn(
                                CLUSTER_ERROR_RESPONSE,
                                "provider return error response",
                                "",
                                exception.getMessage(),
                                exception);
                        failIndex++;
                        if (failIndex >= failThresholdIndex) {
                            break;
                        }
                    } else {
                        outcomes.add(result);
                        recorded = true;
                    }
                } else {
                    outcomes.add(result);
                    recorded = true;
                }
            } catch (Throwable e) {
                exception = getRpcException(e);
                if (!recorded) {
                    outcomes.add(exception);
                }
                logger.warn(
                        CLUSTER_ERROR_RESPONSE,
                        "provider return error response",
                        "",
                        exception.getMessage(),
                        exception);
                failIndex++;
                if (failIndex >= failThresholdIndex) {
                    break;
                }
            } finally {
                if (i != invokersSize - 1) {
                    restoreContext.restore();
                }
            }
        }

        if (hasPendingResult) {
            // At least one provider is still in flight. Returning the last provider's result here
            // would silently drop every other provider's async failure (and report success as soon
            // as the last provider answers), so complete only once all of them have answered.
            return combineAsyncResults(invocation, outcomes);
        }

        if (exception != null) {
            if (failIndex >= failThresholdIndex) {
                if (logger.isDebugEnabled()) {
                    logger.debug(String.format(
                            "The number of BroadcastCluster call failures has reached the threshold %s",
                            failThresholdIndex));
                }
            } else {
                if (logger.isDebugEnabled()) {
                    logger.debug(String.format(
                            "The number of BroadcastCluster call failures has not reached the threshold %s, fail size is %s",
                            failThresholdIndex, failIndex));
                }
            }
            throw exception;
        }

        return result;
    }

    /**
     * Combine the per-provider outcomes into a single result that completes when every provider
     * has answered, with the same semantics as the synchronous path: if any provider failed, the
     * broadcast fails with the last failure in invocation order; otherwise it completes with the
     * last provider's response. Cancelling the combined future cancels every pending provider.
     */
    private Result combineAsyncResults(Invocation invocation, List<Object> outcomes) {
        List<CompletableFuture<AppResponse>> providerFutures = new ArrayList<>(outcomes.size());
        for (Object outcome : outcomes) {
            if (outcome instanceof Result) {
                providerFutures.add(toResponseFuture((Result) outcome, invocation));
            }
        }
        CompletableFuture<AppResponse> combined = new CompletableFuture<AppResponse>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                if (isDone()) {
                    return false;
                }
                // CompletionStage dependents do not propagate cancellation to their sources.
                boolean cancelled = false;
                for (CompletableFuture<AppResponse> providerFuture : providerFutures) {
                    cancelled |= providerFuture.cancel(mayInterruptIfRunning);
                }
                return super.cancel(mayInterruptIfRunning) || cancelled;
            }
        };
        CompletableFuture<?>[] settled = providerFutures.stream()
                .map(future -> future.handle((response, error) -> null))
                .toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(settled).whenComplete((ignored, error) -> {
            RpcException failure = null;
            CancellationException cancellation = null;
            AppResponse lastResponse = null;
            for (Object outcome : outcomes) {
                if (outcome instanceof RpcException) {
                    failure = (RpcException) outcome;
                } else if (outcome instanceof Result) {
                    try {
                        AppResponse response =
                                toResponseFuture((Result) outcome, invocation).get();
                        if (response != null && response.hasException() && response.getException() != null) {
                            failure = getRpcException(response.getException());
                            logger.warn(
                                    CLUSTER_ERROR_RESPONSE,
                                    "provider return error response",
                                    "",
                                    failure.getMessage(),
                                    failure);
                        } else {
                            lastResponse = response;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        failure = getRpcException(e);
                    } catch (ExecutionException | CancellationException e) {
                        Throwable cause = unwrap(e);
                        if (cause instanceof CancellationException) {
                            cancellation = (CancellationException) cause;
                        } else {
                            failure = getRpcException(cause);
                            logger.warn(
                                    CLUSTER_ERROR_RESPONSE,
                                    "provider return error response",
                                    "",
                                    failure.getMessage(),
                                    failure);
                        }
                    }
                }
            }
            if (cancellation != null) {
                combined.completeExceptionally(cancellation);
            } else if (failure != null) {
                combined.completeExceptionally(failure);
            } else {
                combined.complete(lastResponse);
            }
        });
        Result combinedResult = new AsyncRpcResult(combined, invocation);
        // RpcContext must expose the combined broadcast future, not the last provider's future;
        // setCompatibleFuture also updates the context future.
        FutureContext.getContext().setCompatibleFuture(combined);
        return combinedResult;
    }

    private CompletableFuture<AppResponse> toResponseFuture(Result result, Invocation invocation) {
        if (result instanceof AsyncRpcResult) {
            return ((AsyncRpcResult) result).getResponseFuture();
        }
        if (result instanceof AppResponse) {
            return CompletableFuture.completedFuture((AppResponse) result);
        }
        AppResponse response = new AppResponse(invocation);
        if (result != null) {
            if (result.hasException()) {
                response.setException(result.getException());
            } else {
                response.setValue(result.getValue());
                response.setObjectAttachments(result.getObjectAttachments());
            }
        }
        return CompletableFuture.completedFuture(response);
    }

    private static Throwable unwrap(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    private RpcException getRpcException(Throwable throwable) {
        RpcException rpcException;
        if (throwable instanceof RpcException) {
            rpcException = (RpcException) throwable;
        } else {
            rpcException = new RpcException(throwable.getMessage(), throwable);
        }
        return rpcException;
    }
}

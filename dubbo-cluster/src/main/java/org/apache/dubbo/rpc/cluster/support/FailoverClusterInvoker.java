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

import org.apache.dubbo.common.Version;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.LoadBalance;
import org.apache.dubbo.rpc.support.RpcUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

import static org.apache.dubbo.common.constants.CommonConstants.DEFAULT_RETRIES;
import static org.apache.dubbo.common.constants.CommonConstants.RETRIES_KEY;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.CLUSTER_FAILED_MULTIPLE_RETRIES;

/**
 * When invoke fails, log the initial error and retry other invokers (retry n times, which means at most n different invokers will be invoked)
 * Note that retry causes latency.
 * <p>
 * <a href="http://en.wikipedia.org/wiki/Failover">Failover</a>
 *
 */
public class FailoverClusterInvoker<T> extends AbstractClusterInvoker<T> {

    private static final ErrorTypeAwareLogger logger =
            LoggerFactory.getErrorTypeAwareLogger(FailoverClusterInvoker.class);

    public FailoverClusterInvoker(Directory<T> directory) {
        super(directory);
    }

    @Override
    public Result doInvoke(Invocation invocation, final List<Invoker<T>> invokers, LoadBalance loadbalance)
            throws RpcException {
        String methodName = RpcUtils.getMethodName(invocation);
        int len = calculateInvokeTimes(methodName);
        List<Invoker<T>> invoked = new ArrayList<>(invokers.size()); // invoked invokers.
        Set<String> providers = new HashSet<>(len);
        return invokeAttempt(0, len, invocation, invokers, loadbalance, methodName, invoked, providers, null);
    }

    /**
     * One failover attempt. A synchronous failure is retried immediately, exactly as the original
     * retry loop did. In async mode the protocol invoker does not throw on failure: the result
     * future completes exceptionally instead (for example on timeout or a broken connection), so
     * the retry is chained onto that completion and the caller only sees the outcome of the last
     * attempt. A business exception returned inside the response is passed through untouched,
     * matching the synchronous behaviour, and an explicitly cancelled call stays cancelled.
     * <p>
     * Note on threading: an async retry runs on the thread that completes the previous
     * attempt's future (usually a transport I/O thread), including reselection from the
     * directory and dispatching the next attempt. This matches how other completion-chained
     * cluster logic in Dubbo behaves; the next attempt itself is still dispatched through the
     * protocol invoker, which hands the actual call to its own executor/transport as usual.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private Result invokeAttempt(
            int attempt,
            int len,
            Invocation invocation,
            List<Invoker<T>> copyInvokers,
            LoadBalance loadbalance,
            String methodName,
            List<Invoker<T>> invoked,
            Set<String> providers,
            RpcException lastException) {
        // Reselect before retry to avoid a change of candidate `invokers`.
        // NOTE: if `invokers` changed, then `invoked` also lose accuracy.
        if (attempt > 0) {
            checkWhetherDestroyed();
            copyInvokers = list(invocation);
            // check again
            checkInvokers(copyInvokers, invocation);
        }
        final List<Invoker<T>> currentInvokers = copyInvokers;
        Invoker<T> invoker = select(loadbalance, invocation, currentInvokers, invoked);
        invoked.add(invoker);
        RpcContext.getServiceContext().setInvokers((List) invoked);
        Result result;
        try {
            result = invokeWithContext(invoker, invocation);
        } catch (RpcException e) {
            if (e.isBiz()) { // biz exception.
                throw e;
            }
            providers.add(invoker.getUrl().getAddress());
            return retryOrThrow(
                    attempt, len, invocation, currentInvokers, loadbalance, methodName, invoked, providers, e);
        } catch (Throwable e) {
            providers.add(invoker.getUrl().getAddress());
            return retryOrThrow(
                    attempt,
                    len,
                    invocation,
                    currentInvokers,
                    loadbalance,
                    methodName,
                    invoked,
                    providers,
                    new RpcException(e.getMessage(), e));
        }

        if (result instanceof AsyncRpcResult) {
            AsyncRpcResult asyncResult = (AsyncRpcResult) result;
            CompletableFuture<AppResponse> future = asyncResult.getResponseFuture();
            if (future.isDone()) {
                if (!future.isCompletedExceptionally()) {
                    // Already completed normally: a successful sync call, or a business exception
                    // carried inside the response. Nothing to recover, do not wrap the future.
                    logSuccessAfterFailure(invoker, methodName, currentInvokers, providers, lastException);
                    return result;
                }
                Throwable cause = completedExceptionallyCause(future);
                if (cause instanceof CancellationException) {
                    return result;
                }
                RpcException rpcException = toRpcException(cause);
                if (rpcException.isBiz()) { // biz exception.
                    throw rpcException;
                }
                providers.add(invoker.getUrl().getAddress());
                return retryOrThrow(
                        attempt,
                        len,
                        invocation,
                        currentInvokers,
                        loadbalance,
                        methodName,
                        invoked,
                        providers,
                        rpcException);
            }
            asyncResult.composeWithContext((response, error) -> {
                if (error == null) {
                    logSuccessAfterFailure(invoker, methodName, currentInvokers, providers, lastException);
                    return CompletableFuture.completedFuture(response);
                }
                Throwable cause = unwrap(error);
                if (cause instanceof CancellationException) {
                    // An explicitly cancelled call must stay cancelled: no retry, and the caller
                    // keeps seeing CancellationException instead of a retry outcome.
                    throw (CancellationException) cause;
                }
                RpcException rpcException = toRpcException(cause);
                if (rpcException.isBiz()) { // biz exception.
                    throw rpcException;
                }
                providers.add(invoker.getUrl().getAddress());
                Result retryResult = retryOrThrow(
                        attempt,
                        len,
                        invocation,
                        currentInvokers,
                        loadbalance,
                        methodName,
                        invoked,
                        providers,
                        rpcException);
                return toResponseFuture(retryResult, invocation);
            });
            return asyncResult;
        }

        logSuccessAfterFailure(invoker, methodName, currentInvokers, providers, lastException);
        return result;
    }

    private Result retryOrThrow(
            int attempt,
            int len,
            Invocation invocation,
            List<Invoker<T>> copyInvokers,
            LoadBalance loadbalance,
            String methodName,
            List<Invoker<T>> invoked,
            Set<String> providers,
            RpcException lastException) {
        if (attempt + 1 < len) {
            return invokeAttempt(
                    attempt + 1,
                    len,
                    invocation,
                    copyInvokers,
                    loadbalance,
                    methodName,
                    invoked,
                    providers,
                    lastException);
        }
        throw new RpcException(
                lastException.getCode(),
                "Failed to invoke the method "
                        + methodName + " in the service " + getInterface().getName()
                        + ". Tried " + len + " times of the providers " + providers
                        + " (" + providers.size() + "/" + copyInvokers.size()
                        + ") from the registry " + directory.getUrl().getAddress()
                        + " on the consumer " + NetUtils.getLocalHost() + " using the dubbo version "
                        + Version.getVersion() + ". Last error is: "
                        + lastException.getMessage(),
                lastException.getCause() != null ? lastException.getCause() : lastException);
    }

    private void logSuccessAfterFailure(
            Invoker<T> invoker,
            String methodName,
            List<Invoker<T>> copyInvokers,
            Set<String> providers,
            RpcException lastException) {
        if (lastException != null && logger.isWarnEnabled()) {
            logger.warn(
                    CLUSTER_FAILED_MULTIPLE_RETRIES,
                    "failed to retry do invoke",
                    "",
                    "Although retry the method " + methodName
                            + " in the service " + getInterface().getName()
                            + " was successful by the provider "
                            + invoker.getUrl().getAddress()
                            + ", but there have been failed providers " + providers
                            + " (" + providers.size() + "/" + copyInvokers.size()
                            + ") from the registry "
                            + directory.getUrl().getAddress()
                            + " on the consumer " + NetUtils.getLocalHost()
                            + " using the dubbo version " + Version.getVersion() + ". Last error is: "
                            + lastException.getMessage(),
                    lastException);
        }
    }

    private CompletableFuture<AppResponse> toResponseFuture(Result result, Invocation invocation) {
        if (result instanceof AsyncRpcResult) {
            return ((AsyncRpcResult) result).getResponseFuture();
        }
        AppResponse response = result instanceof AppResponse ? (AppResponse) result : new AppResponse(invocation);
        if (!(result instanceof AppResponse)) {
            response.setValue(result.getValue());
            response.setException(result.getException());
            response.addObjectAttachments(result.getObjectAttachments());
        }
        return CompletableFuture.completedFuture(response);
    }

    private static Throwable completedExceptionallyCause(CompletableFuture<AppResponse> future) {
        try {
            future.join();
            return null;
        } catch (Throwable e) {
            return unwrap(e);
        }
    }

    private static RpcException toRpcException(Throwable cause) {
        return cause instanceof RpcException ? (RpcException) cause : new RpcException(cause.getMessage(), cause);
    }

    private static Throwable unwrap(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    private int calculateInvokeTimes(String methodName) {
        int len = getUrl().getMethodParameter(methodName, RETRIES_KEY, DEFAULT_RETRIES) + 1;
        RpcContext rpcContext = RpcContext.getClientAttachment();
        Object retry = rpcContext.getObjectAttachment(RETRIES_KEY);
        if (retry instanceof Number) {
            len = ((Number) retry).intValue() + 1;
            rpcContext.removeAttachment(RETRIES_KEY);
        }
        if (len <= 0) {
            len = 1;
        }

        return len;
    }
}

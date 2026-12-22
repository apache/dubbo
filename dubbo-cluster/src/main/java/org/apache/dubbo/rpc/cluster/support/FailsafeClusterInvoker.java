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

import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.LoadBalance;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

import static org.apache.dubbo.common.constants.LoggerCodeConstants.CLUSTER_ERROR_RESPONSE;

/**
 * When invoke fails, log the error message and ignore this error by returning an empty Result.
 * Usually used to write audit logs and other operations
 *
 * <a href="http://en.wikipedia.org/wiki/Fail-safe">Fail-safe</a>
 *
 */
public class FailsafeClusterInvoker<T> extends AbstractClusterInvoker<T> {
    private static final ErrorTypeAwareLogger logger =
            LoggerFactory.getErrorTypeAwareLogger(FailsafeClusterInvoker.class);

    public FailsafeClusterInvoker(Directory<T> directory) {
        super(directory);
    }

    @Override
    public Result doInvoke(Invocation invocation, List<Invoker<T>> invokers, LoadBalance loadbalance)
            throws RpcException {
        try {
            Invoker<T> invoker = select(loadbalance, invocation, invokers, null);
            Result result = invokeWithContext(invoker, invocation);
            return handleAsyncFailure(result, invocation);
        } catch (Throwable e) {
            logger.error(
                    CLUSTER_ERROR_RESPONSE,
                    "Failsafe for provider exception",
                    "",
                    "Failsafe ignore exception: " + e.getMessage(),
                    e);
            return AsyncRpcResult.newDefaultAsyncResult(null, null, invocation); // ignore
        }
    }

    /**
     * In async mode the protocol invoker does not throw on failure: the result future completes
     * exceptionally instead (for example on timeout or a broken connection). Without handling that
     * completion, the caller would see the exception instead of the empty result the synchronous
     * failsafe path returns. A business exception returned inside the response is passed through
     * untouched, matching the synchronous behaviour, and cancellation stays cancelled.
     */
    private Result handleAsyncFailure(Result result, Invocation invocation) {
        if (!(result instanceof AsyncRpcResult)) {
            return result;
        }
        AsyncRpcResult asyncResult = (AsyncRpcResult) result;
        CompletableFuture<AppResponse> future = asyncResult.getResponseFuture();
        if (future.isDone() && !future.isCompletedExceptionally()) {
            // Already completed normally: a successful sync call, or a business exception carried
            // inside the response. Nothing to recover, so do not wrap the future at all.
            return result;
        }
        asyncResult.recoverWithContext((response, error) -> {
            if (error == null) {
                return response;
            }
            Throwable cause = unwrap(error);
            if (cause instanceof CancellationException) {
                throw (CancellationException) cause;
            }
            logger.error(
                    CLUSTER_ERROR_RESPONSE,
                    "Failsafe for provider exception",
                    "",
                    "Failsafe ignore exception: " + cause.getMessage(),
                    cause);
            return new AppResponse(invocation); // ignore
        });
        return asyncResult;
    }

    private static Throwable unwrap(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }
}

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
package org.apache.dubbo.rpc.filter;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.rpc.CancellationContext;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcStatus;
import org.apache.dubbo.rpc.TimeoutCountDown;
import org.apache.dubbo.rpc.support.RpcUtils;

import java.util.concurrent.TimeUnit;

import static org.apache.dubbo.common.constants.CommonConstants.CONSUMER;
import static org.apache.dubbo.common.constants.CommonConstants.TIMEOUT_KEY;
import static org.apache.dubbo.rpc.Constants.ACTIVES_KEY;

/**
 * ActiveLimitFilter restrict the concurrent client invocation for a service or service's method from client side.
 * To use active limit filter, configured url with <b>actives</b> and provide valid >0 integer value.
 * <pre>
 *     e.g. <dubbo:reference id="demoService" check="false" interface="org.apache.dubbo.demo.DemoService" "actives"="2"/>
 *      In the above example maximum 2 concurrent invocation is allowed.
 *      If there are more than configured (in this example 2) is trying to invoke remote method, then rest of invocation
 *      will wait for configured timeout(default is 0 second) before invocation gets kill by dubbo.
 * </pre>
 *
 * @see Filter
 */
@Activate(group = CONSUMER, value = ACTIVES_KEY)
public class ActiveLimitFilter implements Filter, Filter.Listener {

    private static final String ACTIVE_LIMIT_FILTER_START_TIME = "active_limit_filter_start_time";

    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) throws RpcException {
        URL url = invoker.getUrl();
        String methodName = RpcUtils.getMethodName(invocation);
        int max = url.getMethodParameter(methodName, ACTIVES_KEY, 0);
        TimeoutCountDown deadline = (TimeoutCountDown) invocation.get(TimeoutCountDown.CALL_ATTRIBUTE);
        CancellationContext cancellation = (CancellationContext) invocation.get(CancellationContext.DISPATCH_ATTRIBUTE);
        checkDispatch(deadline, cancellation);
        if (!RpcStatus.beginCount(url, methodName, max)) {
            awaitSlot(invoker, methodName, max, deadline, cancellation);
        }
        invocation.put(ACTIVE_LIMIT_FILTER_START_TIME, System.currentTimeMillis());

        return invoker.invoke(invocation);
    }

    private void awaitSlot(
            Invoker<?> invoker,
            String methodName,
            int max,
            TimeoutCountDown deadline,
            CancellationContext cancellation) {
        URL url = invoker.getUrl();
        RpcStatus status = RpcStatus.getStatus(url, methodName);
        long timeout = url.getMethodParameter(methodName, TIMEOUT_KEY, 0);
        long start = System.nanoTime();
        if (cancellation != null) {
            cancellation.addListener(ignored -> notifyFinish(status, max));
        }
        boolean legacy = deadline == null && cancellation == null;
        boolean waited = false;
        synchronized (status) {
            for (; ; ) {
                long remaining = checkDispatch(deadline, cancellation);
                long elapsed = System.nanoTime() - start;
                // With no call budget the legacy zero timeout waits for the first notification.
                if (timeout > 0 || (legacy && waited)) {
                    long methodRemaining = TimeUnit.MILLISECONDS.toNanos(timeout) - elapsed;
                    if (methodRemaining <= 0) {
                        throw new RpcException(
                                RpcException.LIMIT_EXCEEDED_EXCEPTION,
                                "Waiting concurrent invoke timeout in client-side for service:  "
                                        + invoker.getInterface().getName()
                                        + ", method: " + methodName + ", elapsed: "
                                        + TimeUnit.NANOSECONDS.toMillis(elapsed) + ", timeout: " + timeout
                                        + ". concurrent invokes: " + status.getActive()
                                        + ". max concurrent invoke limit: " + max);
                    }
                    remaining = Math.min(remaining, methodRemaining);
                }
                if (RpcStatus.beginCount(url, methodName, max)) {
                    return;
                }
                try {
                    waited = true;
                    if (remaining == Long.MAX_VALUE) status.wait();
                    else TimeUnit.NANOSECONDS.timedWait(status, remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    // The interrupted caller has not acquired a slot. Keep onError from releasing the owner's slot.
                    throw new RpcException(
                            RpcException.LIMIT_EXCEEDED_EXCEPTION,
                            "Interrupted while waiting for a free concurrent invoke slot, service: "
                                    + invoker.getInterface().getName()
                                    + ", method: " + methodName,
                            e);
                }
            }
        }
    }

    private static long checkDispatch(TimeoutCountDown deadline, CancellationContext cancellation) {
        long remaining = deadline == null ? Long.MAX_VALUE : deadline.timeRemaining(TimeUnit.NANOSECONDS);
        if (remaining <= 0) {
            throw new RpcException(RpcException.TIMEOUT_EXCEPTION, "Call deadline expired waiting for an active slot");
        }
        if (cancellation != null && cancellation.isCancelled()) {
            throw new RpcException("Call cancelled waiting for an active slot", cancellation.getCancellationCause());
        }
        return remaining;
    }

    @Override
    public void onResponse(Result appResponse, Invoker<?> invoker, Invocation invocation) {
        finish(invoker, invocation, null);
    }

    @Override
    public void onError(Throwable t, Invoker<?> invoker, Invocation invocation) {
        finish(invoker, invocation, t);
    }

    private void finish(Invoker<?> invoker, Invocation invocation, Throwable failure) {
        Object start;
        if (invocation.get(TimeoutCountDown.CALL_ATTRIBUTE) != null
                || invocation.get(CancellationContext.DISPATCH_ATTRIBUTE) != null) {
            // Admission failure and duplicate terminal callbacks own no active slot.
            start = invocation.getAttributes().remove(ACTIVE_LIMIT_FILTER_START_TIME);
            if (start == null) return;
        } else {
            if (failure instanceof RpcException && ((RpcException) failure).isLimitExceed()) return;
            start = invocation.get(ACTIVE_LIMIT_FILTER_START_TIME);
        }
        String methodName = RpcUtils.getMethodName(invocation);
        URL url = invoker.getUrl();
        long elapsed = start == null ? 0 : System.currentTimeMillis() - (Long) start;
        RpcStatus.endCount(url, methodName, elapsed, failure == null);
        notifyFinish(RpcStatus.getStatus(url, methodName), url.getMethodParameter(methodName, ACTIVES_KEY, 0));
    }

    private void notifyFinish(final RpcStatus rpcStatus, int max) {
        if (max > 0) {
            synchronized (rpcStatus) {
                rpcStatus.notifyAll();
            }
        }
    }
}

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
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcStatus;
import org.apache.dubbo.rpc.support.MockInvocation;
import org.apache.dubbo.rpc.support.MyInvoker;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * An interrupted caller must stop waiting for an actives slot instead of blocking until the
 * timeout, and the interrupt must not be swallowed.
 */
class ActiveLimitFilterInterruptTest {

    private final ActiveLimitFilter activeLimitFilter = new ActiveLimitFilter();

    private URL url;

    private String methodName;

    @AfterEach
    void cleanup() {
        if (url != null) {
            RpcStatus.removeStatus(url, methodName);
            RpcStatus.removeStatus(url);
        }
    }

    @Test
    void testInterruptWhileWaitingForActiveSlotIsHonoured() throws Exception {
        url = URL.valueOf("test://test:11/test?accesslog=true&group=dubbo&version=1.1&actives=1&timeout=30000");
        Invoker<ActiveLimitFilterInterruptTest> invoker = new MyInvoker<>(url);
        Invocation invocation = new MockInvocation();
        methodName = invocation.getMethodName();

        // Take the only slot so that the caller below has to queue.
        Assertions.assertTrue(RpcStatus.beginCount(url, methodName, 1));

        AtomicReference<Throwable> thrown = new AtomicReference<>();
        AtomicBoolean interruptPreserved = new AtomicBoolean(false);
        Thread caller = new Thread(
                () -> {
                    try {
                        activeLimitFilter.invoke(invoker, invocation);
                    } catch (Throwable t) {
                        thrown.set(t);
                        // No one has cleared the flag at this point, so this observes what the filter left behind.
                        interruptPreserved.set(Thread.currentThread().isInterrupted());
                    }
                },
                "active-limit-waiting-caller");
        caller.setDaemon(true);
        caller.start();

        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(5);
        while (caller.getState() != Thread.State.TIMED_WAITING && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        Assertions.assertEquals(Thread.State.TIMED_WAITING, caller.getState(), "caller should be waiting for a slot");

        caller.interrupt();
        caller.join(TimeUnit.SECONDS.toMillis(5));

        Assertions.assertFalse(caller.isAlive(), "caller must stop waiting once it is interrupted");
        Assertions.assertTrue(thrown.get() instanceof RpcException, "interrupted wait must fail the call");
        RpcException exception = (RpcException) thrown.get();
        Assertions.assertEquals(
                RpcException.LIMIT_EXCEEDED_EXCEPTION,
                exception.getCode(),
                "the error code keeps the listener from releasing a slot that was never acquired");
        Assertions.assertTrue(interruptPreserved.get(), "the interrupt flag must survive the filter");

        // onError is what the filter chain calls for this failure; it must not decrement the
        // counter, otherwise the still-running invocation would free the slot twice.
        activeLimitFilter.onError(exception, invoker, invocation);
        Assertions.assertEquals(
                1,
                RpcStatus.getStatus(url, methodName).getActive(),
                "a failed wait must not release a slot it never acquired");
    }
}

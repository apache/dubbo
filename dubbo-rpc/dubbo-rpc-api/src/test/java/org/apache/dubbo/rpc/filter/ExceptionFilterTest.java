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

import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.Logger;
import org.apache.dubbo.common.logger.support.FailsafeErrorTypeAwareLogger;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.support.DemoService;
import org.apache.dubbo.rpc.support.LocalException;

import com.alibaba.com.caucho.hessian.HessianException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.common.constants.LoggerCodeConstants.CONFIG_FILTER_VALIDATION_EXCEPTION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExceptionFilterTest {

    @SuppressWarnings("unchecked")
    @Test
    void testRpcException() {
        Logger failLogger = mock(Logger.class);
        FailsafeErrorTypeAwareLogger failsafeLogger = new FailsafeErrorTypeAwareLogger(failLogger);
        RpcContext.getServiceContext().setRemoteAddress("127.0.0.1", 1234);
        RpcException exception = new RpcException("TestRpcException");

        ExceptionFilter exceptionFilter = new ExceptionFilter();
        RpcInvocation invocation = new RpcInvocation(
                "sayHello", DemoService.class.getName(), "", new Class<?>[] {String.class}, new Object[] {"world"});
        Invoker<DemoService> invoker = mock(Invoker.class);
        given(invoker.getInterface()).willReturn(DemoService.class);
        given(invoker.invoke(eq(invocation))).willThrow(exception);

        try {
            exceptionFilter.invoke(invoker, invocation);
        } catch (RpcException e) {
            assertEquals("TestRpcException", e.getMessage());
            exceptionFilter.mockLogger(failsafeLogger);
            exceptionFilter.onError(e, invoker, invocation);
        }

        failsafeLogger.error(
                CONFIG_FILTER_VALIDATION_EXCEPTION,
                "",
                "",
                eq("Got unchecked and undeclared exception which called by 127.0.0.1. service: "
                        + DemoService.class.getName() + ", method: sayHello, exception: "
                        + RpcException.class.getName() + ": TestRpcException"),
                eq(exception));
        RpcContext.removeContext();
    }

    @SuppressWarnings("unchecked")
    @Test
    void testJavaException() {

        ExceptionFilter exceptionFilter = new ExceptionFilter();
        RpcInvocation invocation = new RpcInvocation(
                "sayHello", DemoService.class.getName(), "", new Class<?>[] {String.class}, new Object[] {"world"});

        AppResponse appResponse = new AppResponse();
        appResponse.setException(new IllegalArgumentException("java"));

        Invoker<DemoService> invoker = mock(Invoker.class);
        when(invoker.invoke(invocation)).thenReturn(appResponse);
        when(invoker.getInterface()).thenReturn(DemoService.class);

        Result newResult = exceptionFilter.invoke(invoker, invocation);

        Assertions.assertEquals(appResponse.getException(), newResult.getException());
    }

    @SuppressWarnings("unchecked")
    @Test
    void testRuntimeException() {

        ExceptionFilter exceptionFilter = new ExceptionFilter();
        RpcInvocation invocation = new RpcInvocation(
                "sayHello", DemoService.class.getName(), "", new Class<?>[] {String.class}, new Object[] {"world"});

        AppResponse appResponse = new AppResponse();
        appResponse.setException(new LocalException("localException"));

        Invoker<DemoService> invoker = mock(Invoker.class);
        when(invoker.invoke(invocation)).thenReturn(appResponse);
        when(invoker.getInterface()).thenReturn(DemoService.class);

        Result newResult = exceptionFilter.invoke(invoker, invocation);

        Assertions.assertEquals(appResponse.getException(), newResult.getException());
    }

    @SuppressWarnings("unchecked")
    @Test
    void testConvertToRunTimeException() throws Exception {

        ExceptionFilter exceptionFilter = new ExceptionFilter();
        RpcInvocation invocation = new RpcInvocation(
                "sayHello", DemoService.class.getName(), "", new Class<?>[] {String.class}, new Object[] {"world"});

        AppResponse mockRpcResult = new AppResponse();
        mockRpcResult.setException(new HessianException("hessian"));
        Result mockAsyncResult = AsyncRpcResult.newDefaultAsyncResult(mockRpcResult, invocation);

        Invoker<DemoService> invoker = mock(Invoker.class);
        when(invoker.invoke(invocation)).thenReturn(mockAsyncResult);
        when(invoker.getInterface()).thenReturn(DemoService.class);

        Result asyncResult = exceptionFilter.invoke(invoker, invocation);

        AppResponse appResponse = (AppResponse) asyncResult.get();
        exceptionFilter.onResponse(appResponse, invoker, invocation);

        Assertions.assertFalse(appResponse.getException() instanceof HessianException);

        Assertions.assertEquals(appResponse.getException().getClass(), RuntimeException.class);
    }

    interface OrderService {
        void placeOrder(String orderId) throws OrderException;
    }

    static class OrderException extends RuntimeException {
        OrderException(String message) {
            super(message);
        }
    }

    static class OrderNotFoundException extends OrderException {
        OrderNotFoundException(String message) {
            super(message);
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void testDeclaredExceptionSubclassIsNotTreatedAsUndeclared() {
        ExceptionFilter exceptionFilter = new ExceptionFilter();
        ErrorTypeAwareLogger logger = mock(ErrorTypeAwareLogger.class);
        exceptionFilter.mockLogger(logger);
        RpcContext.getServiceContext().setRemoteAddress("127.0.0.1", 1234);

        OrderNotFoundException exception = new OrderNotFoundException("order not found");
        AppResponse appResponse = new AppResponse();
        appResponse.setException(exception);

        RpcInvocation invocation = new RpcInvocation(
                "placeOrder", OrderService.class.getName(), "", new Class<?>[] {String.class}, new Object[] {"1"});
        Invoker<OrderService> invoker = mock(Invoker.class);
        when(invoker.getInterface()).thenReturn(OrderService.class);

        exceptionFilter.onResponse(appResponse, invoker, invocation);

        // A subclass of an exception declared in the method signature is a declared
        // exception, so it must be passed through untouched and must not be logged
        // as an unchecked and undeclared exception.
        Assertions.assertSame(exception, appResponse.getException());
        verify(logger, never()).error(anyString(), anyString(), anyString(), anyString(), any(Throwable.class));
        RpcContext.removeContext();
    }
}

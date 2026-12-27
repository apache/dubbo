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
package org.apache.dubbo.rpc.diagnostics;

import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;
import org.apache.dubbo.common.diagnostics.DiagnosticSpan;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.protocol.InvokerWrapper;

/** Starts evidence before Filters and observes asynchronous completion without changing the result. */
public class DiagnosticInvoker<T> extends InvokerWrapper<T> {
    private final String side;
    private final DiagnosticRecorder recorder;
    private final String service;

    public DiagnosticInvoker(Invoker<T> invoker, String side) {
        super(invoker, invoker.getUrl());
        this.side = side;
        this.recorder = DiagnosticRecorder.get(invoker.getUrl().getOrDefaultApplicationModel());
        this.service = invoker.getUrl().getServiceKey();
    }

    public Invoker<T> getDelegate() {
        return invoker;
    }

    protected boolean createAttempt() {
        return side.equals("consumer");
    }

    @Override
    public Result invoke(Invocation invocation) throws RpcException {
        RpcDiagnostics.Call previous = RpcDiagnostics.call(invocation);
        RpcDiagnostics.Call call = RpcDiagnostics.start(recorder, service, invocation, side);
        RpcDiagnostics.Attempt attempt =
                call != null && createAttempt() ? RpcDiagnostics.beginAttempt(getUrl(), invocation) : null;
        DiagnosticSpan.observe(invocation.getDiagnosticSpan(), "filter.enter", "pending", "", RpcDiagnostics.fields());
        try {
            Result result = invoker.invoke(invocation);
            if (call != null) {
                RpcDiagnostics.whenComplete(result, (response, error) -> {
                    Throwable failure = error != null ? error : response == null ? null : response.getException();
                    if (attempt != null) {
                        attempt.complete(failure);
                    }
                    call.complete(failure);
                });
            }
            return result;
        } catch (RuntimeException | Error error) {
            if (attempt != null) {
                attempt.complete(error);
            }
            if (call != null) {
                call.complete(error);
            }
            throw error;
        } finally {
            if (previous != null && call != null) {
                RpcDiagnostics.restore(invocation, previous);
            }
        }
    }
}

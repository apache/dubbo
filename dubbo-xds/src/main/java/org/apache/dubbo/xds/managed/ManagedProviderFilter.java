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
package org.apache.dubbo.xds.managed;

import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.metadata.MetadataService;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.ServiceModel;

import java.util.HashMap;
import java.util.Map;

/** Aggregate service executions per Pod. No caller-controlled label or payload is collected. */
@Activate(group = CommonConstants.PROVIDER, order = 10000)
public final class ManagedProviderFilter implements Filter {
    @Override
    public Result invoke(Invoker<?> invoker, Invocation invocation) {
        if (invoker.getInterface() == MetadataService.class
                || !"tri".equals(invoker.getUrl().getProtocol())) {
            return invoker.invoke(invocation);
        }
        ManagedWorkload workload = ManagedWorkload.get(invoker.getUrl().getOrDefaultApplicationModel());
        ServiceModel model = invocation.getServiceModel();
        if (workload == null || model == null || model.getServiceModel() == null) return invoker.invoke(invocation);
        MethodDescriptor method =
                model.getServiceModel().getMethod(invocation.getMethodName(), invocation.getParameterTypes());
        if (method == null || method.getRpcType() != MethodDescriptor.RpcType.UNARY) return invoker.invoke(invocation);
        if (!workload.tryEnter()) {
            throw new RpcException(RpcException.FORBIDDEN_EXCEPTION, "Managed Triple provider is draining");
        }
        long start = System.nanoTime();
        try {
            Result result = invoker.invoke(invocation);
            result.whenCompleteWithContext((response, error) -> {
                try {
                    Throwable outcome = error == null && response != null ? response.getException() : error;
                    workload.served.finish(start, outcome);
                    if (outcome == null && response != null) {
                        Map<String, Object> copy = new HashMap<>();
                        if (response.getObjectAttachments() != null) copy.putAll(response.getObjectAttachments());
                        copy.put(WorkloadReport.RECEIPT, workload.incarnation + ":" + workload.served.completed());
                        response.setObjectAttachments(copy);
                    }
                } finally {
                    workload.leave();
                }
            });
            return result;
        } catch (RuntimeException | Error failure) {
            workload.leave();
            workload.served.finish(start, failure);
            throw failure;
        }
    }
}

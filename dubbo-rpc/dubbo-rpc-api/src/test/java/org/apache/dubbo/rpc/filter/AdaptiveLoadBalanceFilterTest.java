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
import org.apache.dubbo.common.constants.LoadbalanceRules;
import org.apache.dubbo.rpc.AdaptiveMetrics;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.Constants;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.model.ApplicationModel;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.common.constants.CommonConstants.LOADBALANCE_KEY;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdaptiveLoadBalanceFilterTest {

    private static final String FAILED_KEY = "10.0.0.1:20880:demo";

    private final AdaptiveMetrics metrics = mock(AdaptiveMetrics.class);
    private final Invoker<?> failed = invoker("10.0.0.1");
    private final Invoker<?> retried = invoker("10.0.0.2");
    private final RpcInvocation invocation = new RpcInvocation("hello", "demo", "demo", new Class<?>[0], new Object[0]);
    private AdaptiveLoadBalanceFilter filter;

    @BeforeEach
    void setUp() {
        ApplicationModel applicationModel = mock(ApplicationModel.class, RETURNS_DEEP_STUBS);
        when(applicationModel.getBeanFactory().getBean(AdaptiveMetrics.class)).thenReturn(metrics);
        filter = new AdaptiveLoadBalanceFilter(applicationModel);

        invocation.getAttributes().put(LOADBALANCE_KEY, LoadbalanceRules.ADAPTIVE);
        // A retry reuses the invocation and changes its invoker before the metrics of the first attempt are recorded
        invocation.setInvoker(retried);
    }

    @Test
    void countsRequestForInvokedProvider() {
        filter.invoke(failed, invocation);

        verify(metrics).addConsumerReq(FAILED_KEY);
        verify(failed).invoke(invocation);
    }

    @Test
    void ignoresRequestOfOtherLoadBalance() {
        invocation.getAttributes().put(LOADBALANCE_KEY, LoadbalanceRules.RANDOM);

        filter.invoke(failed, invocation);

        verify(metrics, never()).addConsumerReq(anyString());
    }

    @Test
    void recordsErrorForFailedProvider() {
        filter.onError(new RpcException("failed"), failed, invocation);

        verify(metrics, timeout(5000)).addErrorReq(FAILED_KEY);
    }

    @Test
    void recordsResponseForRespondingProvider() {
        AppResponse response = new AppResponse("ok");
        response.setAttachment(Constants.ADAPTIVE_LOADBALANCE_ATTACHMENT_KEY, "curTime:1,load:1");

        filter.onResponse(response, failed, invocation);

        verify(metrics).addConsumerSuccess(FAILED_KEY);
        verify(metrics, timeout(5000)).setProviderMetrics(eq(FAILED_KEY), any());
    }

    private static Invoker<?> invoker(String host) {
        Invoker<?> invoker = mock(Invoker.class);
        when(invoker.getUrl()).thenReturn(URL.valueOf("dubbo://" + host + ":20880/demo"));
        return invoker;
    }
}

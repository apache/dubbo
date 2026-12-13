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
package org.apache.dubbo.registry.integration;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.url.component.ServiceConfigURL;
import org.apache.dubbo.registry.Registry;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.PreRoutingRouter.RoutingConflictException;
import org.apache.dubbo.rpc.cluster.Router;
import org.apache.dubbo.rpc.cluster.RouterChain;
import org.apache.dubbo.rpc.cluster.SingleRouterChain;
import org.apache.dubbo.rpc.cluster.router.AbstractRouter;
import org.apache.dubbo.rpc.cluster.router.RouterSnapshotSwitcher;
import org.apache.dubbo.rpc.cluster.router.state.BitList;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.common.constants.CommonConstants.INTERFACE_KEY;
import static org.apache.dubbo.common.constants.RegistryConstants.CATEGORY_KEY;
import static org.apache.dubbo.common.constants.RegistryConstants.CONSUMERS_CATEGORY;
import static org.apache.dubbo.registry.Constants.REGISTER_IP_KEY;
import static org.apache.dubbo.registry.Constants.SIMPLIFIED_KEY;
import static org.apache.dubbo.registry.integration.RegistryProtocol.DEFAULT_REGISTER_CONSUMER_KEYS;
import static org.apache.dubbo.remoting.Constants.CHECK_KEY;
import static org.apache.dubbo.rpc.cluster.Constants.REFER_KEY;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DynamicDirectoryTest {

    /**
     * verify simplified consumer url information that needs to be registered
     */
    @Test
    void testSimplifiedUrl() {

        // verify that the consumer url information that needs to be registered is not simplified by default
        Map<String, String> parameters = new HashMap<>();
        parameters.put(INTERFACE_KEY, DemoService.class.getName());
        parameters.put("registry", "zookeeper");
        parameters.put("register", "true");
        parameters.put(REGISTER_IP_KEY, "172.23.236.180");

        Map<String, Object> attributes = new HashMap<>();
        ServiceConfigURL serviceConfigURLWithoutSimplified = new ServiceConfigURL(
                "registry", "127.0.0.1", 2181, "org.apache.dubbo.registry.RegistryService", parameters);
        Map<String, String> refer = new HashMap<>();
        attributes.put(REFER_KEY, refer);
        attributes.put("key1", "value1");
        URL urlWithoutSimplified = serviceConfigURLWithoutSimplified.addAttributes(attributes);

        DemoDynamicDirectory<DemoService> dynamicDirectoryWithoutSimplified =
                new DemoDynamicDirectory<>(DemoService.class, urlWithoutSimplified);

        URL registeredConsumerUrlWithoutSimplified =
                new ServiceConfigURL("dubbo", "127.0.0.1", 2181, DemoService.class.getName(), parameters);

        dynamicDirectoryWithoutSimplified.setRegisteredConsumerUrl(registeredConsumerUrlWithoutSimplified);

        URL urlForNotSimplified = registeredConsumerUrlWithoutSimplified.addParameters(
                CATEGORY_KEY, CONSUMERS_CATEGORY, CHECK_KEY, String.valueOf(false));

        Assertions.assertEquals(urlForNotSimplified, dynamicDirectoryWithoutSimplified.getRegisteredConsumerUrl());

        // verify simplified consumer url information that needs to be registered
        parameters.put(SIMPLIFIED_KEY, "true");
        ServiceConfigURL serviceConfigURLWithSimplified = new ServiceConfigURL(
                "registry", "127.0.0.1", 2181, "org.apache.dubbo.registry.RegistryService", parameters);
        URL urlWithSimplified = serviceConfigURLWithSimplified.addAttributes(attributes);
        DemoDynamicDirectory<DemoService> dynamicDirectoryWithSimplified =
                new DemoDynamicDirectory<>(DemoService.class, urlWithSimplified);

        URL registeredConsumerUrlWithSimplified =
                new ServiceConfigURL("dubbo", "127.0.0.1", 2181, DemoService.class.getName(), parameters);

        dynamicDirectoryWithSimplified.setRegisteredConsumerUrl(registeredConsumerUrlWithSimplified);

        URL urlForSimplified = URL.valueOf(registeredConsumerUrlWithSimplified, DEFAULT_REGISTER_CONSUMER_KEYS, null)
                .addParameters(CATEGORY_KEY, CONSUMERS_CATEGORY, CHECK_KEY, String.valueOf(false));

        Assertions.assertEquals(urlForSimplified, dynamicDirectoryWithSimplified.getRegisteredConsumerUrl());
    }

    @Test
    void testSubscribe() {

        Map<String, String> parameters = new HashMap<>();
        parameters.put(INTERFACE_KEY, DemoService.class.getName());
        parameters.put("registry", "zookeeper");
        parameters.put("register", "true");
        parameters.put(REGISTER_IP_KEY, "172.23.236.180");

        Map<String, Object> attributes = new HashMap<>();
        ServiceConfigURL serviceConfigUrl = new ServiceConfigURL(
                "registry", "127.0.0.1", 2181, "org.apache.dubbo.registry.RegistryService", parameters);
        Map<String, String> refer = new HashMap<>();
        attributes.put(REFER_KEY, refer);
        attributes.put("key1", "value1");
        URL url = serviceConfigUrl.addAttributes(attributes);

        DemoDynamicDirectory<DemoService> demoDynamicDirectory = new DemoDynamicDirectory<>(DemoService.class, url);

        URL subscribeUrl = new ServiceConfigURL("dubbo", "127.0.0.1", 20881, DemoService.class.getName(), parameters);

        Registry registry = mock(Registry.class);
        demoDynamicDirectory.setRegistry(registry);

        demoDynamicDirectory.subscribe(subscribeUrl);

        verify(registry, times(1)).subscribe(subscribeUrl, demoDynamicDirectory);
        Assertions.assertEquals(subscribeUrl, demoDynamicDirectory.getSubscribeUrl());
    }

    @Test
    void routingConflictPreservesItsIdentityAtThePublicDirectoryBoundary() {
        FrameworkModel framework = new FrameworkModel();
        try {
            URL reference = URL.valueOf("tri://localhost/" + DemoService.class.getName())
                    .setScopeModel(framework.newApplication().getDefaultModule());
            RoutingConflictException conflict = new RoutingConflictException("Conflicting governance");
            Router router = new AbstractRouter(reference) {
                private boolean first = true;

                @Override
                public <T> List<Invoker<T>> route(List<Invoker<T>> invokers, URL url, Invocation invocation) {
                    if (first) {
                        first = false;
                        throw conflict;
                    }
                    return invokers;
                }
            };
            DemoDynamicDirectory<DemoService> directory = routingDirectory(reference, router);
            try {
                Assertions.assertSame(
                        conflict,
                        Assertions.assertThrows(
                                RoutingConflictException.class, () -> directory.list(new RpcInvocation())));
                Assertions.assertEquals(
                        1, directory.list(new RpcInvocation()).size(), "A fresh call may route normally");
            } finally {
                directory.destroy();
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void ordinaryRouterFailuresIncludingRpcExceptionsStillRecoverAsEmpty() {
        FrameworkModel framework = new FrameworkModel();
        try {
            URL reference = URL.valueOf("tri://localhost/" + DemoService.class.getName())
                    .setScopeModel(framework.newApplication().getDefaultModule());
            for (RuntimeException failure : new RuntimeException[] {
                new IllegalStateException("Ordinary router failure"),
                new RpcException("Ordinary RPC router failure"),
                new RpcException(RpcException.FORBIDDEN_EXCEPTION, "Ordinary forbidden router failure")
            }) {
                Router router = new AbstractRouter(reference) {
                    @Override
                    public <T> List<Invoker<T>> route(List<Invoker<T>> invokers, URL url, Invocation invocation) {
                        throw failure;
                    }
                };
                DemoDynamicDirectory<DemoService> directory = routingDirectory(reference, router);
                try {
                    Assertions.assertTrue(directory.list(new RpcInvocation()).isEmpty());
                } finally {
                    directory.destroy();
                }
            }
        } finally {
            framework.destroy();
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private DemoDynamicDirectory<DemoService> routingDirectory(URL reference, Router router) {
        DemoDynamicDirectory<DemoService> directory = new DemoDynamicDirectory<>(DemoService.class, reference);
        SingleRouterChain<DemoService> main = new SingleRouterChain<>(
                Collections.singletonList(router), Collections.emptyList(), true, new RouterSnapshotSwitcher());
        SingleRouterChain<DemoService> backup = new SingleRouterChain<>(
                Collections.singletonList(router), Collections.emptyList(), true, new RouterSnapshotSwitcher());
        RouterChain<DemoService> chain = new RouterChain<>(new SingleRouterChain[] {main, backup});
        directory.setRouterChain(chain);
        Invoker<DemoService> provider = mock(Invoker.class);
        when(provider.getUrl()).thenReturn(reference);
        BitList<Invoker<DemoService>> available = new BitList<>(Collections.singletonList(provider));
        chain.setInvokers(available, () -> directory.install(available));
        return directory;
    }

    static class DemoDynamicDirectory<T> extends DynamicDirectory<T> {

        public DemoDynamicDirectory(Class<T> serviceType, URL url) {
            super(serviceType, url);
        }

        void install(BitList<Invoker<T>> invokers) {
            setInvokers(invokers);
        }

        @Override
        protected void destroyAllInvokers() {}

        @Override
        protected void refreshOverrideAndInvoker(List<URL> urls) {}

        @Override
        public boolean isAvailable() {
            return false;
        }

        @Override
        public void notify(List<URL> urls) {}
    }
}

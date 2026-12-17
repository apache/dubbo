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
package org.apache.dubbo.registry.client;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.metadata.MetadataInfo;
import org.apache.dubbo.registry.Registry;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ServiceDiscoveryRegistryDirectoryTest {

    private FrameworkModel framework;
    private ApplicationModel application;
    private ServiceDiscoveryRegistryDirectory<Runnable> directory;
    private Protocol protocol;
    private List<Invoker<Runnable>> referredInvokers;
    private InstanceAddressURL instanceUrl;

    @BeforeEach
    void setUp() {
        framework = new FrameworkModel();
        application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("directory-test"));

        URL reference = URL.valueOf("tri://localhost/" + Runnable.class.getName())
                .addParameter("interface", Runnable.class.getName())
                .addParameter("protocol", "tri");
        URL registryUrl = URL.valueOf("registry://localhost/" + Runnable.class.getName())
                .addParameterAndEncoded("refer", reference.toParameterString())
                .setScopeModel(application.getInternalModule());

        directory = new ServiceDiscoveryRegistryDirectory<>(Runnable.class, registryUrl);
        referredInvokers = new ArrayList<>();
        protocol = mock(Protocol.class);
        when(protocol.refer(any(), any(URL.class))).thenAnswer(invocation -> {
            URL url = invocation.getArgument(1);
            Invoker<Runnable> invoker = mock(Invoker.class);
            when(invoker.getUrl()).thenReturn(url);
            when(invoker.isAvailable()).thenReturn(true);
            referredInvokers.add(invoker);
            return invoker;
        });
        directory.setProtocol(protocol);
        URL consumer = reference.setScopeModel(application.getInternalModule());
        directory.buildRouterChain(consumer);
        Registry registry = mock(Registry.class);
        when(registry.getUrl()).thenReturn(registryUrl);
        directory.setRegistry(registry);
        directory.subscribe(consumer);

        DefaultServiceInstance instance = new DefaultServiceInstance("demo-provider", "127.0.0.1", 20880, application);
        MetadataInfo metadataInfo = new MetadataInfo("demo-provider");
        metadataInfo.addService(URL.valueOf("tri://127.0.0.1:20880/" + Runnable.class.getName() + "?interface="
                + Runnable.class.getName() + "&side=provider"));
        instanceUrl = new InstanceAddressURL(instance, metadataInfo, "tri");
    }

    @AfterEach
    void tearDown() {
        if (directory != null) {
            directory.destroy();
        }
        application.destroy();
        framework.destroy();
    }

    @Test
    void disabledInstanceIsRemovedAndItsInvokerDestroyedOnce() {
        directory.notify(Collections.singletonList(instanceUrl));
        assertEquals(1, directory.getAllInvokers().size());
        Invoker<Runnable> invoker = referredInvokers.get(0);

        URL disabledUrl = new OverrideInstanceAddressURL(instanceUrl).addParameter("disabled", "true");
        directory.notify(Collections.singletonList(disabledUrl));

        assertTrue(directory.getAllInvokers().isEmpty(), "disabled instance must not stay routable");
        verify(invoker, times(1)).destroy();
        RpcException error = assertThrows(RpcException.class, () -> directory.doList(null, null, null));
        assertEquals(RpcException.FORBIDDEN_EXCEPTION, error.getCode());
    }

    @Test
    void invokerKeptAsFallbackWhenReReferFailsIsNotDestroyed() {
        directory.notify(Collections.singletonList(instanceUrl));
        assertEquals(1, directory.getAllInvokers().size());
        Invoker<Runnable> invoker = referredInvokers.get(0);

        when(protocol.refer(any(), any(URL.class))).thenThrow(new RpcException("refer failed"));
        URL changedUrl = new OverrideInstanceAddressURL(instanceUrl).addParameter("timeout", "2000");
        directory.notify(Collections.singletonList(changedUrl));

        assertEquals(1, directory.getAllInvokers().size());
        assertEquals(invoker, directory.getAllInvokers().get(0));
        verify(invoker, never()).destroy();
    }
}

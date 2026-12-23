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
package org.apache.dubbo.config;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.constants.RegisterTypeEnum;
import org.apache.dubbo.common.extension.ExtensionLoader;
import org.apache.dubbo.config.api.DemoService;
import org.apache.dubbo.config.api.Greeting;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;
import org.apache.dubbo.config.mock.MockProtocol2;
import org.apache.dubbo.config.mock.MockRegistryFactory2;
import org.apache.dubbo.config.mock.MockServiceListener;
import org.apache.dubbo.config.mock.TestProxyFactory;
import org.apache.dubbo.config.provider.impl.DemoServiceImpl;
import org.apache.dubbo.metadata.MappingListener;
import org.apache.dubbo.metadata.ServiceNameMapping;
import org.apache.dubbo.registry.Registry;
import org.apache.dubbo.rpc.Exporter;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.service.GenericService;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.common.collect.Lists;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.apache.dubbo.common.constants.CommonConstants.ANYHOST_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.APPLICATION_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.GENERIC_SERIALIZATION_BEAN;
import static org.apache.dubbo.common.constants.CommonConstants.GENERIC_SERIALIZATION_DEFAULT;
import static org.apache.dubbo.common.constants.CommonConstants.GENERIC_SERIALIZATION_NATIVE_JAVA;
import static org.apache.dubbo.common.constants.CommonConstants.INTERFACE_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.METHODS_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.PROVIDER;
import static org.apache.dubbo.common.constants.CommonConstants.SHUTDOWN_WAIT_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.SIDE_KEY;
import static org.apache.dubbo.config.Constants.DUBBO_PORT_TO_BIND;
import static org.apache.dubbo.config.Constants.SHUTDOWN_TIMEOUT_KEY;
import static org.apache.dubbo.remoting.Constants.BIND_IP_KEY;
import static org.apache.dubbo.remoting.Constants.BIND_PORT_KEY;
import static org.apache.dubbo.rpc.Constants.GENERIC_KEY;
import static org.apache.dubbo.rpc.cluster.Constants.EXPORT_KEY;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.equalTo;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

class ServiceConfigTest {

    private Protocol protocolDelegate = Mockito.mock(Protocol.class);
    private Registry registryDelegate = Mockito.mock(Registry.class);
    private Exporter exporter = Mockito.mock(Exporter.class);
    private ServiceConfig<DemoServiceImpl> service;
    private ServiceConfig<DemoServiceImpl> service2;
    private ServiceConfig<DemoServiceImpl> serviceWithoutRegistryConfig;
    private ServiceConfig<DemoServiceImpl> delayService;

    @BeforeEach
    public void setUp() throws Exception {
        DubboBootstrap.reset();

        SysProps.setProperty("dubbo.metrics.enabled", "false");
        SysProps.setProperty("dubbo.metrics.protocol", "disabled");

        service = new ServiceConfig<>();
        service2 = new ServiceConfig<>();
        serviceWithoutRegistryConfig = new ServiceConfig<>();
        delayService = new ServiceConfig<>();

        MockProtocol2.delegate = protocolDelegate;
        MockRegistryFactory2.registry = registryDelegate;
        Mockito.when(protocolDelegate.export(Mockito.any(Invoker.class))).thenReturn(exporter);

        ApplicationConfig app = new ApplicationConfig("app");

        ProtocolConfig protocolConfig = new ProtocolConfig();
        protocolConfig.setName("mockprotocol2");

        ProviderConfig provider = new ProviderConfig();
        provider.setExport(true);
        provider.setProtocol(protocolConfig);

        RegistryConfig registry = new RegistryConfig();
        registry.setProtocol("mockprotocol2");
        registry.setAddress("N/A");

        ArgumentConfig argument = new ArgumentConfig();
        argument.setIndex(0);
        argument.setCallback(false);

        MethodConfig method = new MethodConfig();
        method.setName("echo");
        method.setArguments(Collections.singletonList(argument));

        service.setProvider(provider);
        service.setApplication(app);
        service.setRegistry(registry);
        service.setInterface(DemoService.class);
        service.setRef(new DemoServiceImpl());
        service.setMethods(Collections.singletonList(method));
        service.setGroup("demo1");

        service2.setProvider(provider);
        service2.setApplication(app);
        service2.setRegistry(registry);
        service2.setInterface(DemoService.class);
        service2.setRef(new DemoServiceImpl());
        service2.setMethods(Collections.singletonList(method));
        service2.setProxy("testproxyfactory");
        service2.setGroup("demo2");

        delayService.setProvider(provider);
        delayService.setApplication(app);
        delayService.setRegistry(registry);
        delayService.setInterface(DemoService.class);
        delayService.setRef(new DemoServiceImpl());
        delayService.setMethods(Collections.singletonList(method));
        delayService.setDelay(100);
        delayService.setGroup("demo3");

        serviceWithoutRegistryConfig.setProvider(provider);
        serviceWithoutRegistryConfig.setApplication(app);
        serviceWithoutRegistryConfig.setInterface(DemoService.class);
        serviceWithoutRegistryConfig.setRef(new DemoServiceImpl());
        serviceWithoutRegistryConfig.setMethods(Collections.singletonList(method));
        serviceWithoutRegistryConfig.setGroup("demo4");
    }

    @AfterEach
    public void tearDown() {
        SysProps.clear();
        DubboBootstrap.reset();
    }

    @Test
    void testExport() throws Exception {
        service.export();

        try {
            assertThat(service.getExportedUrls(), hasSize(1));
            URL url = service.toUrl();
            assertThat(url.getProtocol(), equalTo("mockprotocol2"));
            assertThat(url.getPath(), equalTo(DemoService.class.getName()));
            assertThat(url.getParameters(), hasEntry(ANYHOST_KEY, "true"));
            assertThat(url.getParameters(), hasEntry(APPLICATION_KEY, "app"));
            assertThat(url.getParameters(), hasKey(BIND_IP_KEY));
            assertThat(url.getParameters(), hasKey(BIND_PORT_KEY));
            assertThat(url.getParameters(), hasEntry(EXPORT_KEY, "true"));
            assertThat(url.getParameters(), hasEntry("echo.0.callback", "false"));
            assertThat(url.getParameters(), hasEntry(GENERIC_KEY, "false"));
            assertThat(url.getParameters(), hasEntry(INTERFACE_KEY, DemoService.class.getName()));
            assertThat(url.getParameters(), hasKey(METHODS_KEY));
            assertThat(url.getParameters().get(METHODS_KEY), containsString("echo"));
            assertThat(url.getParameters(), hasEntry(SIDE_KEY, PROVIDER));
            // export DemoService in "mockprotocol2" protocol.
            Mockito.verify(protocolDelegate, times(1)).export(Mockito.any(Invoker.class));
            // MetadataService will be exported on either dubbo or triple (the only two default acceptable protocol)
        } finally {
            service.unexport();
        }
    }

    @Test
    void testVersionAndGroupConfigFromProvider() {
        // Service no configuration version , the Provider configured.
        service.getProvider().setVersion("1.0.0");
        service.getProvider().setGroup("groupA");
        service.export();

        try {
            String serviceVersion = service.getVersion();
            String serviceVersion2 = service.toUrl().getVersion();

            String group = service.getGroup();
            String group2 = service.toUrl().getGroup();

            assertEquals(serviceVersion2, serviceVersion);
            assertEquals(group, group2);
        } finally {
            service.unexport();
        }
    }

    @Test
    void testProxy() throws Exception {
        service2.export();

        try {
            assertThat(service2.getExportedUrls(), hasSize(1));
            assertEquals(2, TestProxyFactory.count); // local injvm and registry protocol, so expected is 2
            TestProxyFactory.count = 0;
        } finally {
            service2.unexport();
        }
    }

    @Test
    void testDelayExport() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        delayService.addServiceListener(new ServiceListener() {
            @Override
            public void exported(ServiceConfig sc) {
                assertEquals(delayService, sc);
                assertThat(delayService.getExportedUrls(), hasSize(1));
                latch.countDown();
            }

            @Override
            public void unexported(ServiceConfig sc) {}
        });
        delayService.export();
        try {
            assertTrue(delayService.getExportedUrls().isEmpty());
            latch.await();
        } finally {
            delayService.unexport();
        }
    }

    @Test
    void testUnexport() throws Exception {
        System.setProperty(SHUTDOWN_WAIT_KEY, "0");
        try {
            service.export();
            service.unexport();
            //            Thread.sleep(1000);
            Mockito.verify(exporter, Mockito.atLeastOnce()).unexport();
        } finally {
            System.clearProperty(SHUTDOWN_TIMEOUT_KEY);
        }
    }

    private void useTwoProtocols() {
        ProtocolConfig protocol1 = new ProtocolConfig();
        protocol1.setName("mockprotocol2");
        protocol1.setPort(20881);
        ProtocolConfig protocol2 = new ProtocolConfig();
        protocol2.setName("mockprotocol2");
        protocol2.setPort(20882);
        service.setProtocols(Lists.newArrayList(protocol1, protocol2));
    }

    @Test
    void testPartialExportFailureRollsBackExporters() {
        useTwoProtocols();
        // first protocol export succeeds, second one fails
        Mockito.when(protocolDelegate.export(Mockito.any(Invoker.class)))
                .thenReturn(exporter)
                .thenThrow(new RpcException("second protocol unavailable"));

        Assertions.assertThrows(RpcException.class, () -> service.export());

        assertFalse(service.isExported());
        // the exporter created before the failure must not be left live
        Mockito.verify(exporter, times(1)).unregister();
        Mockito.verify(exporter, times(1)).unexport();
        assertTrue(service.getExportedUrls().isEmpty());
        // a later unexport() must not clean the same exporter up a second time
        service.unexport();
        Mockito.verify(exporter, times(1)).unexport();
    }

    @Test
    void testExportCanBeRetriedAfterPartialFailure() {
        useTwoProtocols();
        Mockito.when(protocolDelegate.export(Mockito.any(Invoker.class)))
                .thenReturn(exporter)
                .thenThrow(new RpcException("second protocol unavailable"));
        Assertions.assertThrows(RpcException.class, () -> service.export());
        assertFalse(service.isExported());

        // the failure is fixed: the same ServiceConfig must be exportable again
        Mockito.when(protocolDelegate.export(Mockito.any(Invoker.class))).thenReturn(exporter);
        service.export();
        try {
            assertTrue(service.isExported());
            assertThat(service.getExportedUrls(), hasSize(2));
        } finally {
            service.unexport();
        }
        // once for the rolled-back attempt, twice for the successful export
        Mockito.verify(exporter, times(3)).unexport();
    }

    @Test
    void testRollbackContinuesWhenOneExporterFailsToUnexport() {
        ProtocolConfig protocol3 = new ProtocolConfig();
        protocol3.setName("mockprotocol2");
        protocol3.setPort(20883);
        useTwoProtocols();
        service.getProtocols().add(protocol3);
        Exporter<?> secondExporter = Mockito.mock(Exporter.class);
        // first two protocol exports succeed, third one fails; rolling back the
        // first exporter throws, which must not stop the second rollback
        Mockito.when(protocolDelegate.export(Mockito.any(Invoker.class)))
                .thenReturn(exporter)
                .thenReturn(secondExporter)
                .thenThrow(new RpcException("third protocol unavailable"));
        Mockito.doThrow(new RpcException("unexport failed")).when(exporter).unexport();

        Assertions.assertThrows(RpcException.class, () -> service.export());

        assertFalse(service.isExported());
        Mockito.verify(exporter, times(1)).unregister();
        Mockito.verify(secondExporter, times(1)).unregister();
        Mockito.verify(secondExporter, times(1)).unexport();
        assertTrue(service.getExportedUrls().isEmpty());
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void testUnexportCleansUpExportersWhenNotMarkedExported() throws Exception {
        // simulate exporters left behind by a partially failed export:
        // exported flag is still false, but a live exporter exists
        Field exportersField = ServiceConfig.class.getDeclaredField("exporters");
        exportersField.setAccessible(true);
        ConcurrentHashMap<RegisterTypeEnum, List<Exporter<?>>> exporters =
                (ConcurrentHashMap) exportersField.get(service);
        exporters.put(
                RegisterTypeEnum.AUTO_REGISTER,
                new CopyOnWriteArrayList<Exporter<?>>(Collections.<Exporter<?>>singletonList(exporter)));
        assertFalse(service.isExported());

        service.unexport();

        Mockito.verify(exporter, times(1)).unregister();
        Mockito.verify(exporter, times(1)).unexport();
        assertTrue(service.isUnexported());
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void testFailedRegistryDoesNotCloseOrReplaceExistingSharedExporter() {
        service.setScope("remote");
        RegistryConfig first = new RegistryConfig("mockprotocol2://127.0.0.1:29997");
        first.setRegisterMode("interface");
        service.setRegistry(first);
        Registry firstRegistry = Mockito.mock(Registry.class);
        Registry secondRegistry = Mockito.mock(Registry.class);
        Registry thirdRegistry = Mockito.mock(Registry.class);
        MockRegistryFactory2.registriesByPort.put(29997, firstRegistry);
        MockRegistryFactory2.registriesByPort.put(29998, secondRegistry);
        MockRegistryFactory2.registriesByPort.put(29999, thirdRegistry);
        IllegalStateException rejection = new IllegalStateException("second registry rejects registration");
        Mockito.doThrow(rejection).when(secondRegistry).register(any(URL.class));

        Exporter<?> thirdExport = null;
        try {
            service.export();
            Protocol registryProtocol =
                    service.getScopeModel().getExtensionLoader(Protocol.class).getExtension("registry");
            Invoker<DemoService> second = registryInvoker(29998);
            assertSame(
                    rejection, Assertions.assertThrows(RuntimeException.class, () -> registryProtocol.export(second)));
            verify(firstRegistry).register(any(URL.class));
            verify(secondRegistry).register(any(URL.class));
            verify(secondRegistry).unregister(any(URL.class));
            verify(firstRegistry, Mockito.never()).unregister(any(URL.class));
            verify(exporter, Mockito.never()).unexport();
            assertTrue(service.isExported());

            thirdExport = registryProtocol.export(registryInvoker(29999));
            verify(thirdRegistry).register(any(URL.class));
            verify(protocolDelegate).export(any(Invoker.class));
            thirdExport.unexport();
            thirdExport = null;
            verify(exporter, Mockito.never()).unexport();
        } finally {
            try {
                if (thirdExport != null) {
                    thirdExport.unexport();
                }
                service.unexport();
            } finally {
                MockRegistryFactory2.registriesByPort.clear();
            }
        }
        verify(exporter).unexport();
    }

    @SuppressWarnings("unchecked")
    private Invoker<DemoService> registryInvoker(int port) {
        URL url = URL.valueOf("registry://127.0.0.1:" + port
                        + "/org.apache.dubbo.registry.RegistryService?registry=mockprotocol2")
                .putAttribute(EXPORT_KEY, service.toUrl())
                .setScopeModel(service.getScopeModel());
        Invoker<DemoService> invoker = Mockito.mock(Invoker.class);
        Mockito.when(invoker.getUrl()).thenReturn(url);
        Mockito.when(invoker.getInterface()).thenReturn(DemoService.class);
        return invoker;
    }

    @Test
    void testInterfaceClass() throws Exception {
        ServiceConfig<Greeting> service = new ServiceConfig<>();
        service.setInterface(Greeting.class.getName());
        service.setRef(Mockito.mock(Greeting.class));
        assertThat(service.getInterfaceClass() == Greeting.class, is(true));
        service = new ServiceConfig<>();
        service.setRef(Mockito.mock(Greeting.class, withSettings().extraInterfaces(GenericService.class)));
        assertThat(service.getInterfaceClass() == GenericService.class, is(true));
    }

    @Test
    void testInterface1() throws Exception {
        Assertions.assertThrows(IllegalStateException.class, () -> {
            ProtocolConfig protocolConfig = new ProtocolConfig(CommonConstants.TRIPLE);
            ServiceConfig<DemoService> service = new ServiceConfig<>();
            service.setProtocol(protocolConfig);
            service.setInterface(DemoServiceImpl.class);
        });
    }

    @Test
    void testInterface2() throws Exception {
        ServiceConfig<DemoService> service = new ServiceConfig<>();
        service.setInterface(DemoService.class);
        assertThat(service.getInterface(), equalTo(DemoService.class.getName()));
    }

    @Test
    void testNoInterfaceSupport() throws Exception {
        ProtocolConfig protocolConfig = new ProtocolConfig(CommonConstants.TRIPLE);
        protocolConfig.setNoInterfaceSupport(true);
        ServiceConfig<DemoService> service = new ServiceConfig<>();
        service.setProtocol(protocolConfig);
        service.setInterface(DemoServiceImpl.class);
        assertThat(service.getInterface(), equalTo(DemoServiceImpl.class.getName()));
    }

    @Test
    void testProvider() throws Exception {
        ServiceConfig service = new ServiceConfig();
        ProviderConfig provider = new ProviderConfig();
        service.setProvider(provider);
        assertThat(service.getProvider(), is(provider));
    }

    @Test
    void testGeneric1() throws Exception {
        ServiceConfig service = new ServiceConfig();
        service.setGeneric(GENERIC_SERIALIZATION_DEFAULT);
        assertThat(service.getGeneric(), equalTo(GENERIC_SERIALIZATION_DEFAULT));
        service.setGeneric(GENERIC_SERIALIZATION_NATIVE_JAVA);
        assertThat(service.getGeneric(), equalTo(GENERIC_SERIALIZATION_NATIVE_JAVA));
        service.setGeneric(GENERIC_SERIALIZATION_BEAN);
        assertThat(service.getGeneric(), equalTo(GENERIC_SERIALIZATION_BEAN));
    }

    @Test
    void testGeneric2() throws Exception {
        Assertions.assertThrows(IllegalArgumentException.class, () -> {
            ServiceConfig service = new ServiceConfig();
            service.setGeneric("illegal");
        });
    }

    @Test
    void testApplicationInUrl() {
        service.export();
        try {
            assertNotNull(service.toUrl().getApplication());
            Assertions.assertEquals("app", service.toUrl().getApplication());
        } finally {
            service.unexport();
        }
    }

    @Test
    void testMetaData() {
        // test new instance
        ServiceConfig config = new ServiceConfig();
        Map<String, String> metaData = config.getMetaData();
        Assertions.assertEquals(0, metaData.size(), "Expect empty metadata but found: " + metaData);

        // test merged and override provider attributes
        ProviderConfig providerConfig = new ProviderConfig();
        providerConfig.setAsync(true);
        providerConfig.setActives(10);
        config.setProvider(providerConfig);
        config.setAsync(false); // override

        metaData = config.getMetaData();
        Assertions.assertEquals(2, metaData.size());
        Assertions.assertEquals("" + providerConfig.getActives(), metaData.get("actives"));
        Assertions.assertEquals("" + config.isAsync(), metaData.get("async"));
    }

    @Test
    void testExportWithoutRegistryConfig() {
        serviceWithoutRegistryConfig.export();

        try {
            assertThat(serviceWithoutRegistryConfig.getExportedUrls(), hasSize(1));
            URL url = serviceWithoutRegistryConfig.toUrl();
            assertThat(url.getProtocol(), equalTo("mockprotocol2"));
            assertThat(url.getPath(), equalTo(DemoService.class.getName()));
            assertThat(url.getParameters(), hasEntry(ANYHOST_KEY, "true"));
            assertThat(url.getParameters(), hasEntry(APPLICATION_KEY, "app"));
            assertThat(url.getParameters(), hasKey(BIND_IP_KEY));
            assertThat(url.getParameters(), hasKey(BIND_PORT_KEY));
            assertThat(url.getParameters(), hasEntry(EXPORT_KEY, "true"));
            assertThat(url.getParameters(), hasEntry("echo.0.callback", "false"));
            assertThat(url.getParameters(), hasEntry(GENERIC_KEY, "false"));
            assertThat(url.getParameters(), hasEntry(INTERFACE_KEY, DemoService.class.getName()));
            assertThat(url.getParameters(), hasKey(METHODS_KEY));
            assertThat(url.getParameters().get(METHODS_KEY), containsString("echo"));
            assertThat(url.getParameters(), hasEntry(SIDE_KEY, PROVIDER));
            // export DemoService in "mockprotocol2" protocol (MetadataService will be not exported if no registry
            // specified)
            Mockito.verify(protocolDelegate, times(1)).export(Mockito.any(Invoker.class));
        } finally {
            serviceWithoutRegistryConfig.unexport();
        }
    }

    @Test
    void testServiceListener() {
        ExtensionLoader<ServiceListener> extensionLoader = ExtensionLoader.getExtensionLoader(ServiceListener.class);
        MockServiceListener mockServiceListener = (MockServiceListener) extensionLoader.getExtension("mock");
        assertNotNull(mockServiceListener);
        mockServiceListener.clearExportedServices();

        service.export();

        try {
            Map<String, ServiceConfig> exportedServices = mockServiceListener.getExportedServices();
            assertEquals(1, exportedServices.size());
            ServiceConfig serviceConfig = exportedServices.get(service.getUniqueServiceName());
            assertSame(service, serviceConfig);
        } finally {
            service.unexport();
        }
    }

    @Test
    void testMethodConfigWithInvalidArgumentConfig() {
        Assertions.assertThrows(IllegalArgumentException.class, () -> {
            ServiceConfig<DemoServiceImpl> service = new ServiceConfig<>();

            service.setInterface(DemoService.class);
            service.setRef(new DemoServiceImpl());
            service.setProtocol(new ProtocolConfig() {
                {
                    setName("dubbo");
                }
            });

            MethodConfig methodConfig = new MethodConfig();
            methodConfig.setName("sayName");
            // invalid argument index.
            methodConfig.setArguments(Lists.newArrayList(new ArgumentConfig() {
                {
                    // unset config.
                }
            }));
            service.setMethods(Lists.newArrayList(methodConfig));

            service.export();
            service.unexport();
        });
    }

    @Test
    void testMethodConfigWithConfiguredArgumentTypeAndIndex() {
        ServiceConfig<DemoServiceImpl> service = new ServiceConfig<>();

        service.setInterface(DemoService.class);
        service.setRef(new DemoServiceImpl());
        service.setProtocol(new ProtocolConfig() {
            {
                setName("dubbo");
            }
        });

        MethodConfig methodConfig = new MethodConfig();
        methodConfig.setName("sayName");
        // invalid argument index.
        methodConfig.setArguments(Lists.newArrayList(new ArgumentConfig() {
            {
                setType(String.class.getName());
                setIndex(0);
                setCallback(false);
            }
        }));
        service.setMethods(Lists.newArrayList(methodConfig));

        service.export();

        try {
            assertFalse(service.getExportedUrls().isEmpty());
            assertEquals(
                    "false", service.getExportedUrls().get(0).getParameters().get("sayName.0.callback"));
        } finally {
            service.unexport();
        }
    }

    @Test
    void testMethodConfigWithConfiguredArgumentIndex() {
        ServiceConfig<DemoServiceImpl> service = new ServiceConfig<>();

        service.setInterface(DemoService.class);
        service.setRef(new DemoServiceImpl());
        service.setProtocol(new ProtocolConfig() {
            {
                setName("dubbo");
            }
        });

        MethodConfig methodConfig = new MethodConfig();
        methodConfig.setName("sayName");
        // invalid argument index.
        methodConfig.setArguments(Lists.newArrayList(new ArgumentConfig() {
            {
                setIndex(0);
                setCallback(false);
            }
        }));
        service.setMethods(Lists.newArrayList(methodConfig));

        service.export();

        try {
            assertFalse(service.getExportedUrls().isEmpty());
            assertEquals(
                    "false", service.getExportedUrls().get(0).getParameters().get("sayName.0.callback"));
        } finally {
            service.unexport();
        }
    }

    @Test
    void testMethodConfigWithConfiguredArgumentType() {
        ServiceConfig<DemoServiceImpl> service = new ServiceConfig<>();

        service.setInterface(DemoService.class);
        service.setRef(new DemoServiceImpl());
        service.setProtocol(new ProtocolConfig() {
            {
                setName("dubbo");
            }
        });

        MethodConfig methodConfig = new MethodConfig();
        methodConfig.setName("sayName");
        // invalid argument index.
        methodConfig.setArguments(Lists.newArrayList(new ArgumentConfig() {
            {
                setType(String.class.getName());
                setCallback(false);
            }
        }));
        service.setMethods(Lists.newArrayList(methodConfig));

        service.export();

        try {
            assertFalse(service.getExportedUrls().isEmpty());
            assertEquals(
                    "false", service.getExportedUrls().get(0).getParameters().get("sayName.0.callback"));
        } finally {
            service.unexport();
        }
    }

    @Test
    void testMethodConfigWithUnknownArgumentType() {
        Assertions.assertThrows(IllegalArgumentException.class, () -> {
            ServiceConfig<DemoServiceImpl> service = new ServiceConfig<>();

            service.setInterface(DemoService.class);
            service.setRef(new DemoServiceImpl());
            service.setProtocol(new ProtocolConfig() {
                {
                    setName("dubbo");
                }
            });

            MethodConfig methodConfig = new MethodConfig();
            methodConfig.setName("sayName");
            // invalid argument index.
            methodConfig.setArguments(Lists.newArrayList(new ArgumentConfig() {
                {
                    setType(Integer.class.getName());
                    setCallback(false);
                }
            }));
            service.setMethods(Lists.newArrayList(methodConfig));

            service.export();
            service.unexport();
        });
    }

    @Test
    void testMethodConfigWithUnmatchedArgument() {
        Assertions.assertThrows(IllegalArgumentException.class, () -> {
            ServiceConfig<DemoServiceImpl> service = new ServiceConfig<>();

            service.setInterface(DemoService.class);
            service.setRef(new DemoServiceImpl());
            service.setProtocol(new ProtocolConfig() {
                {
                    setName("dubbo");
                }
            });

            MethodConfig methodConfig = new MethodConfig();
            methodConfig.setName("sayName");
            // invalid argument index.
            methodConfig.setArguments(Lists.newArrayList(new ArgumentConfig() {
                {
                    setType(Integer.class.getName());
                    setIndex(0);
                }
            }));
            service.setMethods(Lists.newArrayList(methodConfig));

            service.export();
            service.unexport();
        });
    }

    @Test
    void testMethodConfigWithInvalidArgumentIndex() {
        Assertions.assertThrows(IllegalArgumentException.class, () -> {
            ServiceConfig<DemoServiceImpl> service = new ServiceConfig<>();

            service.setInterface(DemoService.class);
            service.setRef(new DemoServiceImpl());
            service.setProtocol(new ProtocolConfig() {
                {
                    setName("dubbo");
                }
            });

            MethodConfig methodConfig = new MethodConfig();
            methodConfig.setName("sayName");
            // invalid argument index.
            methodConfig.setArguments(Lists.newArrayList(new ArgumentConfig() {
                {
                    setType(String.class.getName());
                    setIndex(1);
                }
            }));
            service.setMethods(Lists.newArrayList(methodConfig));

            service.export();
            service.unexport();
        });
    }

    @Test
    void testOverride() {
        System.setProperty("dubbo.service.version", "TEST");
        ServiceConfig<DemoService> serviceConfig = new ServiceConfig<>();
        serviceConfig.setInterface(DemoService.class);
        serviceConfig.setRef(new DemoServiceImpl());
        serviceConfig.setVersion("1.0.0");
        serviceConfig.refresh();
        Assertions.assertEquals("1.0.0", serviceConfig.getVersion());
        System.clearProperty("dubbo.service.version");
    }

    @Test
    void testMappingRetry() {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        ServiceConfig<DemoService> serviceConfig = new ServiceConfig<>(applicationModel.newModule());
        serviceConfig.exported();
        ScheduledExecutorService scheduledExecutorService = Executors.newScheduledThreadPool(1);
        AtomicInteger count = new AtomicInteger(0);
        ServiceNameMapping serviceNameMapping = new ServiceNameMapping() {
            @Override
            public boolean map(URL url) {
                if (count.incrementAndGet() < 5) {
                    throw new RuntimeException();
                }
                return count.get() > 10;
            }

            @Override
            public boolean hasValidMetadataCenter() {
                return true;
            }

            @Override
            public Set<String> getMapping(URL consumerURL) {
                return null;
            }

            @Override
            public Set<String> getAndListen(URL registryURL, URL subscribedURL, MappingListener listener) {
                return null;
            }

            @Override
            public MappingListener stopListen(URL subscribeURL, MappingListener listener) {
                return null;
            }

            @Override
            public void putCachedMapping(String serviceKey, Set<String> apps) {}

            @Override
            public Set<String> getRemoteMapping(URL consumerURL) {
                return null;
            }

            @Override
            public Set<String> removeCachedMapping(String serviceKey) {
                return null;
            }

            @Override
            public void $destroy() {}
        };
        ApplicationConfig applicationConfig = new ApplicationConfig("app");
        applicationConfig.setMappingRetryInterval(10);
        serviceConfig.setApplication(applicationConfig);
        serviceConfig.mapServiceName(URL.valueOf(""), serviceNameMapping, scheduledExecutorService);

        await().until(() -> count.get() > 10);
        scheduledExecutorService.shutdown();
    }

    @Test
    void testMappingNoRetry() {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        ServiceConfig<DemoService> serviceConfig = new ServiceConfig<>(applicationModel.newModule());
        serviceConfig.exported();
        ScheduledExecutorService scheduledExecutorService = Mockito.spy(Executors.newScheduledThreadPool(1));
        AtomicInteger count = new AtomicInteger(0);
        ServiceNameMapping serviceNameMapping = new ServiceNameMapping() {
            @Override
            public boolean map(URL url) {
                return false;
            }

            @Override
            public boolean hasValidMetadataCenter() {
                return false;
            }

            @Override
            public Set<String> getAndListen(URL registryURL, URL subscribedURL, MappingListener listener) {
                return null;
            }

            @Override
            public MappingListener stopListen(URL subscribeURL, MappingListener listener) {
                return null;
            }

            @Override
            public void putCachedMapping(String serviceKey, Set<String> apps) {}

            @Override
            public Set<String> getMapping(URL consumerURL) {
                return null;
            }

            @Override
            public Set<String> getRemoteMapping(URL consumerURL) {
                return null;
            }

            @Override
            public Set<String> removeCachedMapping(String serviceKey) {
                return null;
            }

            @Override
            public void $destroy() {}
        };
        ApplicationConfig applicationConfig = new ApplicationConfig("app");
        applicationConfig.setMappingRetryInterval(10);
        serviceConfig.setApplication(applicationConfig);
        serviceConfig.mapServiceName(URL.valueOf(""), serviceNameMapping, scheduledExecutorService);

        verify(scheduledExecutorService, times(0)).schedule((Runnable) any(), anyLong(), any());

        scheduledExecutorService.shutdown();
    }

    // In the Turkish locale "tri".toUpperCase() is "TRİ", so TRI_DUBBO_PORT_TO_BIND was never looked up.
    @Test
    void testGetValueFromConfigUnderTurkishLocale() throws Exception {
        Method getValueFromConfig =
                ServiceConfig.class.getDeclaredMethod("getValueFromConfig", ProtocolConfig.class, String.class);
        getValueFromConfig.setAccessible(true);
        Locale defaultLocale = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            SysProps.setProperty("TRI_" + DUBBO_PORT_TO_BIND, "50051");
            assertEquals("50051", getValueFromConfig.invoke(null, new ProtocolConfig("tri"), DUBBO_PORT_TO_BIND));
        } finally {
            Locale.setDefault(defaultLocale);
        }
    }

    @Test
    void testToString() {
        ServiceConfig<DemoService> serviceConfig = new ServiceConfig<>();
        service.setRef(new DemoServiceImpl() {
            @Override
            public String toString() {
                throw new IllegalStateException();
            }
        });
        try {
            serviceConfig.toString();
        } catch (Throwable t) {
            Assertions.fail(t);
        }
    }
}

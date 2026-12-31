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
package org.apache.dubbo.registry.nacos;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.diagnostics.RegistryPushTrace;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.metadata.MetadataInfo;
import org.apache.dubbo.registry.client.DefaultServiceInstance;
import org.apache.dubbo.registry.client.ServiceDiscovery;
import org.apache.dubbo.registry.client.ServiceInstance;
import org.apache.dubbo.registry.client.event.ServiceInstancesChangedEvent;
import org.apache.dubbo.registry.client.event.listener.ServiceInstancesChangedListener;
import org.apache.dubbo.registry.client.metadata.ServiceInstanceMetadataUtils;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ScopeModelUtil;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.listener.EventListener;
import com.alibaba.nacos.api.naming.listener.NamingEvent;
import com.alibaba.nacos.api.naming.pojo.Instance;
import com.alibaba.nacos.api.naming.pojo.ListView;
import com.alibaba.nacos.client.naming.selector.NamingListenerInvoker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.internal.util.collections.Sets;

import static com.alibaba.nacos.api.common.Constants.DEFAULT_GROUP;
import static org.apache.dubbo.registry.client.metadata.ServiceInstanceMetadataUtils.EXPORTED_SERVICES_REVISION_PROPERTY_NAME;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Test for NacosServiceDiscovery
 */
class NacosServiceDiscoveryTest {

    private static final String SERVICE_NAME = "NACOS_SERVICE";

    private static final String REVISION = "test-revision";

    private static final String LOCALHOST = "127.0.0.1";

    protected URL registryUrl = URL.valueOf("nacos://127.0.0.1:" + NetUtils.getAvailablePort() + "?nacos.check=false");

    private NacosServiceDiscovery nacosServiceDiscovery;

    private NacosNamingServiceWrapper namingServiceWrapper;

    protected String group = DEFAULT_GROUP;

    private DefaultServiceInstance createServiceInstance(String serviceName, String host, int port) {
        return new DefaultServiceInstance(
                serviceName, host, port, ScopeModelUtil.getApplicationModel(registryUrl.getScopeModel()));
    }

    public static class NacosServiceDiscoveryGroupTest1 extends NacosServiceDiscoveryTest {
        public NacosServiceDiscoveryGroupTest1() {
            super();
            group = "test-group1";
            registryUrl = URL.valueOf("nacos://127.0.0.1:" + NetUtils.getAvailablePort() + "?nacos.check=false")
                    .addParameter("group", group);
        }
    }

    public static class NacosServiceDiscoveryGroupTest2 extends NacosServiceDiscoveryTest {
        public NacosServiceDiscoveryGroupTest2() {
            super();
            group = "test-group2";
            registryUrl = URL.valueOf("nacos://127.0.0.1:" + NetUtils.getAvailablePort() + "?nacos.check=false")
                    .addParameter("group", group);
        }
    }

    public static class NacosServiceDiscoveryGroupTest3 extends NacosServiceDiscoveryTest {
        public NacosServiceDiscoveryGroupTest3() {
            super();
            group = DEFAULT_GROUP;
            registryUrl = URL.valueOf("nacos://127.0.0.1:" + NetUtils.getAvailablePort() + "?nacos.check=false")
                    .addParameter("group", "test-group3");
        }

        @BeforeAll
        public static void beforeClass() {
            System.setProperty("dubbo.nacos-service-discovery.use-default-group", "true");
        }

        @AfterAll
        public static void afterClass() {
            System.clearProperty("dubbo.nacos-service-discovery.use-default-group");
        }
    }

    @BeforeEach
    public void init() throws Exception {
        ApplicationModel applicationModel = ApplicationModel.defaultModel();
        applicationModel.getApplicationConfigManager().setApplication(new ApplicationConfig(SERVICE_NAME));

        registryUrl.setScopeModel(applicationModel);

        //        this.nacosServiceDiscovery = new NacosServiceDiscovery(SERVICE_NAME, registryUrl);
        this.nacosServiceDiscovery = new NacosServiceDiscovery(applicationModel, registryUrl);
        Field namingService = nacosServiceDiscovery.getClass().getDeclaredField("namingService");
        namingService.setAccessible(true);
        namingServiceWrapper = mock(NacosNamingServiceWrapper.class);
        namingService.set(nacosServiceDiscovery, namingServiceWrapper);
    }

    @AfterEach
    public void destroy() throws Exception {
        ApplicationModel.defaultModel().destroy();
        nacosServiceDiscovery.destroy();
    }

    @Test
    void testDoRegister() throws NacosException {
        DefaultServiceInstance serviceInstance =
                createServiceInstance(SERVICE_NAME, LOCALHOST, NetUtils.getAvailablePort());
        // register
        nacosServiceDiscovery.doRegister(serviceInstance);

        ArgumentCaptor<Instance> instanceCaptor = ArgumentCaptor.forClass(Instance.class);
        verify(namingServiceWrapper, times(1)).registerInstance(any(), eq(group), instanceCaptor.capture());

        Instance capture = instanceCaptor.getValue();
        assertEquals(SERVICE_NAME, capture.getServiceName());
        assertEquals(LOCALHOST, capture.getIp());
        assertEquals(serviceInstance.getPort(), capture.getPort());
    }

    @Test
    void testDoUnRegister() throws NacosException {
        // register
        DefaultServiceInstance serviceInstance =
                createServiceInstance(SERVICE_NAME, LOCALHOST, NetUtils.getAvailablePort());
        // register
        nacosServiceDiscovery.doRegister(serviceInstance);

        // unRegister
        nacosServiceDiscovery.doUnregister(serviceInstance);

        ArgumentCaptor<Instance> instanceCaptor = ArgumentCaptor.forClass(Instance.class);
        verify(namingServiceWrapper, times(1)).deregisterInstance(any(), eq(group), instanceCaptor.capture());

        Instance capture = instanceCaptor.getValue();
        assertEquals(SERVICE_NAME, capture.getServiceName());
        assertEquals(LOCALHOST, capture.getIp());
        assertEquals(serviceInstance.getPort(), capture.getPort());
    }

    @Test
    void testGetServices() throws NacosException {
        DefaultServiceInstance serviceInstance =
                createServiceInstance(SERVICE_NAME, LOCALHOST, NetUtils.getAvailablePort());
        // register
        nacosServiceDiscovery.doRegister(serviceInstance);

        ArgumentCaptor<Instance> instance = ArgumentCaptor.forClass(Instance.class);
        verify(namingServiceWrapper, times(1)).registerInstance(any(), eq(group), instance.capture());

        String serviceNameWithoutVersion = "providers:org.apache.dubbo.registry.nacos.NacosService:default";
        String serviceName = "providers:org.apache.dubbo.registry.nacos.NacosService:1.0.0:default";
        List<String> serviceNames = new ArrayList<>();
        serviceNames.add(serviceNameWithoutVersion);
        serviceNames.add(serviceName);
        ListView<String> result = new ListView<>();
        result.setData(serviceNames);
        when(namingServiceWrapper.getServicesOfServer(anyInt(), anyInt(), eq(group)))
                .thenReturn(result);
        Set<String> services = nacosServiceDiscovery.getServices();
        assertEquals(2, services.size());
    }

    @Test
    void testAddServiceInstancesChangedListener() {
        List<ServiceInstance> serviceInstances = new LinkedList<>();
        // Add Listener
        nacosServiceDiscovery.addServiceInstancesChangedListener(
                new ServiceInstancesChangedListener(Sets.newSet(SERVICE_NAME), nacosServiceDiscovery) {
                    @Override
                    public void onEvent(ServiceInstancesChangedEvent event) {
                        serviceInstances.addAll(event.getServiceInstances());
                    }
                });

        nacosServiceDiscovery.register();
        nacosServiceDiscovery.update();
        nacosServiceDiscovery.unregister();

        assertTrue(serviceInstances.isEmpty());
    }

    @Test
    void slowMetadataFetchDoesNotBlockNacosEventDispatch() throws Exception {
        CountDownLatch fetchingMetadata = new CountDownLatch(1);
        CompletableFuture<Void> finishMetadataFetch = new CompletableFuture<>();
        CountDownLatch slowEventDelivered = new CountDownLatch(1);
        ServiceDiscovery metadataSource = mock(ServiceDiscovery.class);
        when(metadataSource.getUrl()).thenReturn(registryUrl);
        when(metadataSource.getRemoteMetadata(eq(REVISION), any())).thenAnswer(invocation -> {
            fetchingMetadata.countDown();
            finishMetadataFetch.join();
            return new MetadataInfo(SERVICE_NAME, REVISION, Collections.emptyMap());
        });
        NamingListenerInvoker slowSubscription = subscribeWithNacos(
                SERVICE_NAME, new ServiceInstancesChangedListener(Collections.singleton(SERVICE_NAME), metadataSource) {
                    @Override
                    public void onEvent(ServiceInstancesChangedEvent event) {
                        super.onEvent(event);
                        slowEventDelivered.countDown();
                    }
                });

        String otherService = "OTHER_NACOS_SERVICE";
        CountDownLatch otherEventDelivered = new CountDownLatch(1);
        NamingListenerInvoker otherSubscription = subscribeWithNacos(
                otherService,
                new ServiceInstancesChangedListener(Collections.singleton(otherService), nacosServiceDiscovery) {
                    @Override
                    public void onEvent(ServiceInstancesChangedEvent event) {
                        otherEventDelivered.countDown();
                    }
                });

        ExecutorService nacosPublisher = Executors.newSingleThreadExecutor();
        try {
            nacosPublisher.submit(() -> slowSubscription.invoke(namingEvent(SERVICE_NAME, 20880)));
            assertTrue(fetchingMetadata.await(5, TimeUnit.SECONDS), "The first event should reach metadata fetching");

            nacosPublisher
                    .submit(() -> otherSubscription.invoke(namingEvent(otherService, 20880)))
                    .get(5, TimeUnit.SECONDS);
        } finally {
            finishMetadataFetch.complete(null);
            nacosPublisher.shutdownNow();
        }
        assertTrue(otherEventDelivered.await(5, TimeUnit.SECONDS));
        assertTrue(slowEventDelivered.await(5, TimeUnit.SECONDS));
    }

    @Test
    void nacosSubscriptionProcessesAddressSnapshotsInOrder() throws Exception {
        CountDownLatch firstSnapshotStarted = new CountDownLatch(1);
        CompletableFuture<Void> finishFirstSnapshot = new CompletableFuture<>();
        CountDownLatch snapshotsApplied = new CountDownLatch(2);
        List<Integer> appliedPorts = new CopyOnWriteArrayList<>();
        List<Thread> callbackThreads = new CopyOnWriteArrayList<>();
        NamingListenerInvoker subscription = subscribeWithNacos(
                SERVICE_NAME,
                new ServiceInstancesChangedListener(Collections.singleton(SERVICE_NAME), nacosServiceDiscovery) {
                    @Override
                    public void onEvent(ServiceInstancesChangedEvent event) {
                        int port = event.getServiceInstances().get(0).getPort();
                        if (port == 20880) {
                            firstSnapshotStarted.countDown();
                            finishFirstSnapshot.join();
                        }
                        callbackThreads.add(Thread.currentThread());
                        appliedPorts.add(port);
                        snapshotsApplied.countDown();
                    }
                });

        ExecutorService nacosPublisher = Executors.newSingleThreadExecutor();
        try {
            nacosPublisher.submit(() -> subscription.invoke(namingEvent(SERVICE_NAME, 20880)));
            assertTrue(firstSnapshotStarted.await(5, TimeUnit.SECONDS));
            nacosPublisher
                    .submit(() -> subscription.invoke(namingEvent(SERVICE_NAME, 20881)))
                    .get(5, TimeUnit.SECONDS);
        } finally {
            finishFirstSnapshot.complete(null);
            nacosPublisher.shutdownNow();
        }

        assertTrue(snapshotsApplied.await(5, TimeUnit.SECONDS));
        assertEquals(Arrays.asList(20880, 20881), appliedPorts);
        assertSame(callbackThreads.get(0), callbackThreads.get(1));
    }

    private NamingListenerInvoker subscribeWithNacos(String serviceName, ServiceInstancesChangedListener listener)
            throws NacosException {
        nacosServiceDiscovery.addServiceInstancesChangedListener(listener);
        ArgumentCaptor<EventListener> callback = ArgumentCaptor.forClass(EventListener.class);
        verify(namingServiceWrapper).subscribe(eq(serviceName), eq(group), callback.capture());
        return new NamingListenerInvoker(callback.getValue());
    }

    private static NamingEvent namingEvent(String serviceName, int port) {
        Instance instance = new Instance();
        instance.setServiceName(serviceName);
        instance.setIp(LOCALHOST);
        instance.setPort(port);
        instance.addMetadata(EXPORTED_SERVICES_REVISION_PROPERTY_NAME, REVISION);
        return new NamingEvent(serviceName, Collections.singletonList(instance));
    }

    @Test
    void namesTheNacosPushBeforeDispatchingAnApplicationEvent() {
        AtomicReference<RegistryPushTrace> trace = new AtomicReference<>();
        NacosServiceDiscovery.NacosEventListener callback = nacosServiceDiscovery.new NacosEventListener();
        callback.addListener(new ServiceInstancesChangedListener(Sets.newSet(SERVICE_NAME), nacosServiceDiscovery) {
            @Override
            public void onEvent(ServiceInstancesChangedEvent event) {
                trace.set(RegistryPushTrace.current());
            }
        });

        callback.onEvent(new NamingEvent(SERVICE_NAME, Collections.emptyList()));

        assertNotNull(trace.get());
        assertNull(RegistryPushTrace.current());
    }

    @Test
    void testDoUpdateFailurePreservesOldServiceInstanceForRetry() throws Exception {
        ApplicationModel am = ApplicationModel.defaultModel();
        NacosServiceDiscovery fixedSd = new NacosServiceDiscovery(am, registryUrl) {
            @Override
            protected ServiceInstance createServiceInstance(MetadataInfo metadataInfo) {
                DefaultServiceInstance instance = new DefaultServiceInstance(serviceName, LOCALHOST, 20880, am);
                instance.setServiceMetadata(metadataInfo);
                ServiceInstanceMetadataUtils.setMetadataStorageType(instance, metadataType);
                return instance;
            }
        };
        Field namingServiceField = NacosServiceDiscovery.class.getDeclaredField("namingService");
        namingServiceField.setAccessible(true);
        namingServiceField.set(fixedSd, namingServiceWrapper);

        try {
            fixedSd.register(URL.valueOf("dubbo://127.0.0.1:20880/com.example.Echo1?interface=com.example.Echo1")
                    .setScopeModel(am.getDefaultModule()));
            fixedSd.register();
            String rev1 = fixedSd.getLocalInstance().getMetadata(EXPORTED_SERVICES_REVISION_PROPERTY_NAME);

            fixedSd.register(URL.valueOf("dubbo://127.0.0.1:20880/com.example.Echo2?interface=com.example.Echo2")
                    .setScopeModel(am.getDefaultModule()));
            String rev2 = fixedSd.getLocalMetadata().calRevision();
            assertNotEquals(rev1, rev2);

            doThrow(new NacosException(-401, "transient failure"))
                    .doNothing()
                    .when(namingServiceWrapper)
                    .updateInstance(eq(SERVICE_NAME), eq(group), any(Instance.class), any(Instance.class));

            assertThrows(RpcException.class, fixedSd::update);
            assertEquals(rev1, fixedSd.getLocalInstance().getMetadata(EXPORTED_SERVICES_REVISION_PROPERTY_NAME));

            fixedSd.update();
            assertEquals(rev2, fixedSd.getLocalInstance().getMetadata(EXPORTED_SERVICES_REVISION_PROPERTY_NAME));

            ArgumentCaptor<Instance> oldCaptor = ArgumentCaptor.forClass(Instance.class);
            ArgumentCaptor<Instance> newCaptor = ArgumentCaptor.forClass(Instance.class);
            verify(namingServiceWrapper, times(2))
                    .updateInstance(eq(SERVICE_NAME), eq(group), oldCaptor.capture(), newCaptor.capture());
            assertEquals(
                    rev1, oldCaptor.getAllValues().get(1).getMetadata().get(EXPORTED_SERVICES_REVISION_PROPERTY_NAME));
            assertEquals(
                    rev2, newCaptor.getAllValues().get(1).getMetadata().get(EXPORTED_SERVICES_REVISION_PROPERTY_NAME));
        } finally {
            fixedSd.destroy();
        }
    }
}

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

import org.apache.dubbo.common.ProtocolServiceKey;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.metadata.AbstractServiceNameMapping;
import org.apache.dubbo.metadata.MappingChangedEvent;
import org.apache.dubbo.metadata.MappingListener;
import org.apache.dubbo.metadata.ServiceNameMapping;
import org.apache.dubbo.registry.NotifyListener;
import org.apache.dubbo.registry.client.event.listener.MockServiceInstancesChangedListener;
import org.apache.dubbo.registry.client.event.listener.ServiceInstancesChangedListener;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import static org.apache.dubbo.common.constants.CommonConstants.CHECK_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.DUBBO;
import static org.apache.dubbo.common.constants.CommonConstants.PROTOCOL_KEY;
import static org.apache.dubbo.common.constants.RegistryConstants.PROVIDED_BY;
import static org.apache.dubbo.metadata.ServiceNameMapping.toStringKeys;
import static org.apache.dubbo.registry.Constants.REGISTRY_RETRY_PERIOD_KEY;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ServiceDiscoveryRegistryTest {
    public static final String APP_NAME1 = "app1";
    public static final String APP_NAME2 = "app2";
    public static final String APP_NAME3 = "app3";

    private static AbstractServiceNameMapping mapping = mock(AbstractServiceNameMapping.class);
    private static Lock lock = new ReentrantLock();

    private static URL registryURL =
            URL.valueOf("zookeeper://127.0.0.1:2181/org.apache.dubbo.registry.RegistryService");
    private static URL url =
            URL.valueOf("consumer://127.0.0.1/TestService?interface=TestService1&check=false&protocol=dubbo");
    private static NotifyListener testServiceListener = mock(NotifyListener.class);

    private static List<ServiceInstance> instanceList1 = new ArrayList<>();
    private static List<ServiceInstance> instanceList2 = new ArrayList<>();

    private ServiceDiscoveryRegistry serviceDiscoveryRegistry;
    private ServiceDiscovery serviceDiscovery;
    private MockServiceInstancesChangedListener instanceListener;
    private ServiceNameMapping serviceNameMapping;

    @BeforeAll
    public static void setUp() {
        instanceList1.add(new DefaultServiceInstance());
        instanceList1.add(new DefaultServiceInstance());
        instanceList1.add(new DefaultServiceInstance());

        instanceList2.add(new DefaultServiceInstance());
        instanceList2.add(new DefaultServiceInstance());
    }

    @AfterEach
    public void teardown() {
        FrameworkModel.destroyAll();
    }

    @BeforeEach
    public void init() {
        serviceDiscovery = mock(ServiceDiscovery.class);
        instanceListener = spy(new MockServiceInstancesChangedListener(Collections.emptySet(), serviceDiscovery));
        doNothing().when(instanceListener).onEvent(any());
        when(serviceDiscovery.createListener(any())).thenReturn(instanceListener);
        when(serviceDiscovery.getInstances(any())).thenReturn(Collections.emptyList());
        when(serviceDiscovery.getUrl()).thenReturn(url);
        ApplicationModel applicationModel = spy(ApplicationModel.defaultModel());
        when(applicationModel.getDefaultExtension(ServiceNameMapping.class)).thenReturn(mapping);
        registryURL = registryURL.setScopeModel(applicationModel);

        serviceDiscoveryRegistry = new ServiceDiscoveryRegistry(registryURL, serviceDiscovery, mapping);
        when(mapping.getMappingLock(any())).thenReturn(lock);
        when(testServiceListener.getConsumerUrl()).thenReturn(url);
    }

    /**
     * Test subscribe
     * - Normal case
     * - Exceptional case
     *   - check=true
     *   - check=false
     */
    @Test
    void testDoSubscribe() {
        ApplicationModel applicationModel = spy(ApplicationModel.defaultModel());
        when(applicationModel.getDefaultExtension(ServiceNameMapping.class)).thenReturn(mapping);
        // Exceptional case, no interface-app mapping found
        when(mapping.getAndListen(any(), any(), any())).thenReturn(Collections.emptySet());
        // when check = false
        try {
            registryURL = registryURL.setScopeModel(applicationModel);
            serviceDiscoveryRegistry = new ServiceDiscoveryRegistry(registryURL, serviceDiscovery, mapping);
            serviceDiscoveryRegistry.doSubscribe(url, testServiceListener);
        } finally {
            registryURL = registryURL.setScopeModel(null);
            serviceDiscoveryRegistry.unsubscribe(url, testServiceListener);
        }
        //        // when check = true
        URL checkURL = url.addParameter(CHECK_KEY, true);
        checkURL.setScopeModel(url.getApplicationModel());
        //        Exception exceptionShouldHappen = null;
        //        try {
        //            serviceDiscoveryRegistry.doSubscribe(checkURL, testServiceListener);
        //        } catch (IllegalStateException e) {
        //            exceptionShouldHappen = e;
        //        } finally {
        //            serviceDiscoveryRegistry.unsubscribe(checkURL, testServiceListener);
        //        }
        //        if (exceptionShouldHappen == null) {
        //            fail();
        //        }

        // Normal case
        Set<String> singleApp = new HashSet<>();
        singleApp.add(APP_NAME1);
        when(mapping.getAndListen(any(), any(), any())).thenReturn(singleApp);
        try {
            serviceDiscoveryRegistry.doSubscribe(checkURL, testServiceListener);
        } finally {
            serviceDiscoveryRegistry.unsubscribe(checkURL, testServiceListener);
        }

        // test provider case
        checkURL = url.addParameter(PROVIDED_BY, APP_NAME1);

        try {
            serviceDiscoveryRegistry.doSubscribe(checkURL, testServiceListener);
        } finally {
            serviceDiscoveryRegistry.unsubscribe(checkURL, testServiceListener);
        }
    }

    /**
     * Test instance listener registration
     * - one app
     * - multi apps
     * - repeat same multi apps, instance listener shared
     * - protocol included in key
     * - instance listener gets notified
     * - instance listener and service listener rightly mapped
     */
    @Test
    void testSubscribeURLs() {
        // interface to single app mapping
        Set<String> singleApp = new TreeSet<>();
        singleApp.add(APP_NAME1);
        serviceDiscoveryRegistry.subscribeURLs(url, testServiceListener, singleApp);

        assertEquals(1, serviceDiscoveryRegistry.getServiceListeners().size());
        verify(testServiceListener, times(1)).addServiceListener(instanceListener);
        verify(instanceListener, never()).onEvent(any());
        verify(serviceDiscovery, times(1)).addServiceInstancesChangedListener(instanceListener);

        // interface to multiple apps mapping
        Set<String> multiApps = new TreeSet<>();
        multiApps.add(APP_NAME1);
        multiApps.add(APP_NAME2);
        MockServiceInstancesChangedListener multiAppsInstanceListener =
                spy(new MockServiceInstancesChangedListener(multiApps, serviceDiscovery));
        doNothing().when(multiAppsInstanceListener).onEvent(any());
        List<URL> urls = new ArrayList<>();
        urls.add(URL.valueOf("dubbo://127.0.0.1:20880/TestService"));
        doReturn(urls).when(multiAppsInstanceListener).getAddresses(any(), any());
        when(serviceDiscovery.createListener(multiApps)).thenReturn(multiAppsInstanceListener);
        when(serviceDiscovery.getInstances(APP_NAME1)).thenReturn(instanceList1);
        when(serviceDiscovery.getInstances(APP_NAME2)).thenReturn(instanceList2);
        serviceDiscoveryRegistry.subscribeURLs(url, testServiceListener, multiApps);

        assertEquals(2, serviceDiscoveryRegistry.getServiceListeners().size());
        assertEquals(
                instanceListener, serviceDiscoveryRegistry.getServiceListeners().get(toStringKeys(singleApp)));
        assertEquals(
                multiAppsInstanceListener,
                serviceDiscoveryRegistry.getServiceListeners().get(toStringKeys(multiApps)));
        verify(testServiceListener, times(1)).addServiceListener(multiAppsInstanceListener);
        verify(multiAppsInstanceListener, times(2)).onEvent(any());
        verify(multiAppsInstanceListener, times(1)).addListenerAndNotify(any(), eq(testServiceListener));
        verify(serviceDiscovery, times(1)).addServiceInstancesChangedListener(multiAppsInstanceListener);
        ArgumentCaptor<List<URL>> captor = ArgumentCaptor.forClass(List.class);
        verify(testServiceListener).notify(captor.capture());
        assertEquals(urls, captor.getValue());

        // different interface mapping to the same apps
        NotifyListener testServiceListener2 = mock(NotifyListener.class);
        URL url2 = URL.valueOf("tri://127.0.0.1/TestService2?interface=TestService2&check=false&protocol=tri");
        when(testServiceListener2.getConsumerUrl()).thenReturn(url2);
        serviceDiscoveryRegistry.subscribeURLs(url2, testServiceListener2, multiApps);
        // check instance listeners not changed, methods not called
        assertEquals(2, serviceDiscoveryRegistry.getServiceListeners().size());
        assertEquals(
                multiAppsInstanceListener,
                serviceDiscoveryRegistry.getServiceListeners().get(toStringKeys(multiApps)));
        verify(multiAppsInstanceListener, times(1)).addListenerAndNotify(any(), eq(testServiceListener));
        // registered only once when the listener was first created; subsequent subscribes reuse it
        verify(serviceDiscovery, times(1)).addServiceInstancesChangedListener(multiAppsInstanceListener);
        // check different protocol
        Map<String, Set<ServiceInstancesChangedListener.NotifyListenerWithKey>> serviceListeners =
                multiAppsInstanceListener.getServiceListeners();
        assertEquals(2, serviceListeners.size());
        assertEquals(1, serviceListeners.get(url.getServiceKey()).size());
        assertEquals(1, serviceListeners.get(url2.getServiceKey()).size());
        ProtocolServiceKey protocolServiceKey = new ProtocolServiceKey(
                url2.getServiceInterface(), url2.getVersion(), url2.getGroup(), url2.getParameter(PROTOCOL_KEY, DUBBO));
        assertTrue(serviceListeners
                .get(url2.getServiceKey())
                .contains(new ServiceInstancesChangedListener.NotifyListenerWithKey(
                        protocolServiceKey, testServiceListener2)));
    }

    /**
     * repeat of {@link this#testSubscribeURLs()} with multi threads
     */
    @Test
    void testConcurrencySubscribe() {
        // TODO
    }

    /**
     * The push callback must be registered on the underlying service discovery BEFORE the
     * initial getInstances() pull. Otherwise, any push arriving while the initialization is
     * still running (which can take seconds because of metadata fetching) is absorbed by the
     * discovery SDK's local cache and never delivered to Dubbo, leaving allInstances stale
     * for the entire process lifetime.
     */
    @Test
    void testSubscribeURLsRegistersPushCallbackBeforePull() {
        Set<String> singleApp = new TreeSet<>();
        singleApp.add(APP_NAME1);
        when(serviceDiscovery.getInstances(APP_NAME1)).thenReturn(instanceList1);

        serviceDiscoveryRegistry.subscribeURLs(url, testServiceListener, singleApp);

        InOrder ordered = inOrder(serviceDiscovery);
        ordered.verify(serviceDiscovery).addServiceInstancesChangedListener(instanceListener);
        ordered.verify(serviceDiscovery).getInstances(APP_NAME1);
    }

    /**
     * If a push callback fires between "register" and the initial pull and has already
     * populated allInstances for a given serviceName, the pull for that serviceName must be
     * skipped. Otherwise a slower pull (reading a stale SDK cache) could overwrite the fresher
     * push snapshot, leaving a ghost instance in the invoker table.
     */
    @Test
    void testSubscribeURLsSkipsPullWhenPushAlreadyPopulated() {
        Set<String> singleApp = new TreeSet<>();
        singleApp.add(APP_NAME1);

        // Simulate a push callback that fires the moment we register on the discovery SDK:
        // it populates allInstances with the authoritative snapshot before the pull loop runs.
        doAnswer(invocation -> {
                    ServiceInstancesChangedListener registered = invocation.getArgument(0);
                    registered.getAllInstances().put(APP_NAME1, instanceList2);
                    return null;
                })
                .when(serviceDiscovery)
                .addServiceInstancesChangedListener(instanceListener);

        // A stale pull would return a different (larger) snapshot; it must not be applied.
        when(serviceDiscovery.getInstances(APP_NAME1)).thenReturn(instanceList1);

        serviceDiscoveryRegistry.subscribeURLs(url, testServiceListener, singleApp);

        // Pull was skipped because push already populated this app.
        verify(serviceDiscovery, never()).getInstances(APP_NAME1);
        // No stale onEvent was pushed into the listener from the initialization path.
        verify(instanceListener, never()).onEvent(any());
        // The push snapshot survives.
        assertEquals(instanceList2, instanceListener.getAllInstances().get(APP_NAME1));
    }

    @Test
    void testUnsubscribe() {
        // do subscribe to prepare for unsubscribe verification
        Set<String> multiApps = new TreeSet<>();
        multiApps.add(APP_NAME1);
        multiApps.add(APP_NAME2);
        NotifyListener testServiceListener2 = mock(NotifyListener.class);
        URL url2 = URL.valueOf("consumer://127.0.0.1/TestService2?interface=TestService1&check=false&protocol=tri");
        when(testServiceListener2.getConsumerUrl()).thenReturn(url2);
        serviceDiscoveryRegistry.subscribeURLs(url, testServiceListener, multiApps);
        serviceDiscoveryRegistry.subscribeURLs(url2, testServiceListener2, multiApps);
        assertEquals(1, serviceDiscoveryRegistry.getServiceListeners().size());

        // do unsubscribe
        when(mapping.getMapping(url2)).thenReturn(multiApps);
        serviceDiscoveryRegistry.doUnsubscribe(url2, testServiceListener2);
        assertEquals(1, serviceDiscoveryRegistry.getServiceListeners().size());
        ServiceInstancesChangedListener instancesChangedListener = serviceDiscoveryRegistry
                .getServiceListeners()
                .entrySet()
                .iterator()
                .next()
                .getValue();
        assertTrue(instancesChangedListener.hasListeners());
        when(mapping.getMapping(url)).thenReturn(multiApps);
        serviceDiscoveryRegistry.doUnsubscribe(url, testServiceListener);
        assertEquals(0, serviceDiscoveryRegistry.getServiceListeners().size());
        assertFalse(instancesChangedListener.hasListeners());
    }

    @Test
    void testSubscribeURLsRollbackAndRetryAfterInitialPullFailure() {
        Set<String> apps = Collections.singleton(APP_NAME1);
        MockServiceInstancesChangedListener firstListener =
                spy(new MockServiceInstancesChangedListener(apps, serviceDiscovery));
        MockServiceInstancesChangedListener secondListener =
                spy(new MockServiceInstancesChangedListener(apps, serviceDiscovery));
        doNothing().when(firstListener).onEvent(any());
        doNothing().when(secondListener).onEvent(any());
        when(serviceDiscovery.createListener(apps)).thenReturn(firstListener, secondListener);
        when(serviceDiscovery.getInstances(APP_NAME1))
                .thenThrow(new IllegalStateException("temporarily unavailable"))
                .thenReturn(instanceList1);

        NotifyListener localNotifyListener = mock(NotifyListener.class);
        when(localNotifyListener.getConsumerUrl()).thenReturn(url);

        assertThrows(
                IllegalStateException.class,
                () -> serviceDiscoveryRegistry.subscribeURLs(url, localNotifyListener, apps));
        assertTrue(serviceDiscoveryRegistry.getServiceListeners().isEmpty());
        assertTrue(firstListener.isDestroyed());
        verify(serviceDiscovery, times(1)).removeServiceInstancesChangedListener(firstListener);
        verify(localNotifyListener, never()).addServiceListener(any());

        serviceDiscoveryRegistry.subscribeURLs(url, localNotifyListener, apps);
        verify(serviceDiscovery, times(2)).getInstances(APP_NAME1);
        verify(secondListener, times(1)).onEvent(any());
        assertSame(
                secondListener, serviceDiscoveryRegistry.getServiceListeners().get(toStringKeys(apps)));
        verify(secondListener, times(1)).addListenerAndNotify(eq(url), eq(localNotifyListener));
    }

    @Test
    void testSubscribeURLsRollbackOnMultiAppPartialPullFailure() {
        Set<String> multiApps = new TreeSet<>();
        multiApps.add(APP_NAME1);
        multiApps.add(APP_NAME2);
        MockServiceInstancesChangedListener firstListener =
                spy(new MockServiceInstancesChangedListener(multiApps, serviceDiscovery));
        MockServiceInstancesChangedListener secondListener =
                spy(new MockServiceInstancesChangedListener(multiApps, serviceDiscovery));
        doNothing().when(firstListener).onEvent(any());
        doNothing().when(secondListener).onEvent(any());
        when(serviceDiscovery.createListener(multiApps)).thenReturn(firstListener, secondListener);
        when(serviceDiscovery.getInstances(APP_NAME1)).thenReturn(instanceList1);
        when(serviceDiscovery.getInstances(APP_NAME2))
                .thenThrow(new IllegalStateException("app2 pull failed"))
                .thenReturn(instanceList2);

        assertThrows(
                IllegalStateException.class,
                () -> serviceDiscoveryRegistry.subscribeURLs(url, testServiceListener, multiApps));
        assertTrue(serviceDiscoveryRegistry.getServiceListeners().isEmpty());
        assertTrue(firstListener.isDestroyed());
        verify(serviceDiscovery, times(1)).removeServiceInstancesChangedListener(firstListener);

        serviceDiscoveryRegistry.subscribeURLs(url, testServiceListener, multiApps);
        verify(serviceDiscovery, times(2)).getInstances(APP_NAME1);
        verify(serviceDiscovery, times(2)).getInstances(APP_NAME2);
        verify(secondListener, times(2)).onEvent(any());
    }

    @Test
    void testSubscribeURLsRollbackWhenAddListenerFails() {
        Set<String> apps = Collections.singleton(APP_NAME1);
        MockServiceInstancesChangedListener firstListener =
                spy(new MockServiceInstancesChangedListener(apps, serviceDiscovery));
        MockServiceInstancesChangedListener secondListener =
                spy(new MockServiceInstancesChangedListener(apps, serviceDiscovery));
        doNothing().when(firstListener).onEvent(any());
        doNothing().when(secondListener).onEvent(any());
        when(serviceDiscovery.createListener(apps)).thenReturn(firstListener, secondListener);
        doThrow(new IllegalStateException("watch registration failed"))
                .when(serviceDiscovery)
                .addServiceInstancesChangedListener(firstListener);
        when(serviceDiscovery.getInstances(APP_NAME1)).thenReturn(instanceList1);

        assertThrows(
                IllegalStateException.class,
                () -> serviceDiscoveryRegistry.subscribeURLs(url, testServiceListener, apps));
        assertTrue(serviceDiscoveryRegistry.getServiceListeners().isEmpty());
        assertTrue(firstListener.isDestroyed());
        verify(serviceDiscovery, never()).getInstances(APP_NAME1);

        serviceDiscoveryRegistry.subscribeURLs(url, testServiceListener, apps);
        verify(serviceDiscovery, times(1)).addServiceInstancesChangedListener(secondListener);
        verify(serviceDiscovery, times(1)).getInstances(APP_NAME1);
        verify(secondListener, times(1)).onEvent(any());
    }

    @Test
    void testSubscribeRespectsCheckAndRetriesViaFailbackWhenCheckDisabled() throws InterruptedException {
        ApplicationModel applicationModel = ApplicationModel.defaultModel();
        Set<String> apps = Collections.singleton(APP_NAME1);
        AbstractServiceNameMapping strictMapping = mock(AbstractServiceNameMapping.class);
        when(strictMapping.getMappingLock(any())).thenReturn(new ReentrantLock());
        when(strictMapping.getMapping(any())).thenReturn(apps);
        when(strictMapping.getAndListen(any(), any(), any())).thenReturn(apps);

        // 1. check=true on both registry and consumer (with consumer port == 0) must still fail fast
        ServiceDiscovery strictDiscovery = mock(ServiceDiscovery.class);
        URL strictRegistryUrl = registryURL.addParameter(CHECK_KEY, true).setScopeModel(applicationModel);
        URL strictConsumerUrl = URL.valueOf(
                        "consumer://127.0.0.1/TestService?interface=TestService1&check=true&protocol=dubbo")
                .setScopeModel(applicationModel);
        when(strictDiscovery.getUrl()).thenReturn(strictRegistryUrl);
        NotifyListener strictListener = mock(NotifyListener.class);
        when(strictListener.getConsumerUrl()).thenReturn(strictConsumerUrl);
        doAnswer(inv -> new MockServiceInstancesChangedListener(apps, strictDiscovery) {
                    @Override
                    public void onEvent(org.apache.dubbo.registry.client.event.ServiceInstancesChangedEvent event) {}
                })
                .when(strictDiscovery)
                .createListener(any());
        when(strictDiscovery.getInstances(APP_NAME1)).thenThrow(new IllegalStateException("registry down"));

        ServiceDiscoveryRegistry strictRegistry =
                new ServiceDiscoveryRegistry(strictRegistryUrl, strictDiscovery, strictMapping);
        try {
            assertThrows(
                    IllegalStateException.class, () -> strictRegistry.subscribe(strictConsumerUrl, strictListener));
        } finally {
            strictRegistry.destroy();
        }

        // 2. registry check=false (even when consumer check=true) must isolate failure and retry when available
        ServiceDiscovery retryDiscovery = mock(ServiceDiscovery.class);
        AbstractServiceNameMapping retryMapping = mock(AbstractServiceNameMapping.class);
        when(retryMapping.getMappingLock(any())).thenReturn(new ReentrantLock());
        when(retryMapping.getMapping(any())).thenReturn(apps);
        when(retryMapping.getAndListen(any(), any(), any())).thenReturn(apps);

        URL nonCheckRegistryUrl = registryURL
                .addParameter(CHECK_KEY, false)
                .addParameter(REGISTRY_RETRY_PERIOD_KEY, 50)
                .setScopeModel(applicationModel);
        when(retryDiscovery.getUrl()).thenReturn(nonCheckRegistryUrl);
        CountDownLatch retryNotified = new CountDownLatch(1);
        AtomicBoolean healthy = new AtomicBoolean(false);
        List<URL> expectedUrls = Collections.singletonList(URL.valueOf("dubbo://127.0.0.1:20880/TestService1"));

        doAnswer(inv -> healthy.get()).when(retryDiscovery).isAvailable();
        doAnswer(inv -> new MockServiceInstancesChangedListener(apps, retryDiscovery) {
                    @Override
                    public void onEvent(org.apache.dubbo.registry.client.event.ServiceInstancesChangedEvent event) {}

                    @Override
                    public List<URL> getAddresses(ProtocolServiceKey protocolServiceKey, URL consumerURL) {
                        return expectedUrls;
                    }
                })
                .when(retryDiscovery)
                .createListener(any());
        doAnswer(inv -> {
                    if (!healthy.get()) {
                        throw new IllegalStateException("still down");
                    }
                    return instanceList1;
                })
                .when(retryDiscovery)
                .getInstances(APP_NAME1);

        NotifyListener retryListener = mock(NotifyListener.class);
        when(retryListener.getConsumerUrl()).thenReturn(strictConsumerUrl);
        doAnswer(inv -> {
                    retryNotified.countDown();
                    return null;
                })
                .when(retryListener)
                .notify(expectedUrls);

        ServiceDiscoveryRegistry failbackRegistry =
                new ServiceDiscoveryRegistry(nonCheckRegistryUrl, retryDiscovery, retryMapping);
        try {
            // Simulate shared interface-level cache entry; must not push raw ServiceConfigURL on failure
            failbackRegistry
                    .getCacheProperties()
                    .setProperty(strictConsumerUrl.getServiceKey(), "dubbo://127.0.0.1:20880/TestService1");
            assertDoesNotThrow(() -> failbackRegistry.subscribe(strictConsumerUrl, retryListener));
            verify(retryListener, never()).notify(any());

            healthy.set(true);
            assertTrue(retryNotified.await(5, TimeUnit.SECONDS), "Failback retry should notify after recovery");
            // Mapping listener should only be registered once across initial attempt and retries
            verify(retryMapping, times(1)).getAndListen(any(), any(), any());
        } finally {
            failbackRegistry.destroy();
        }
    }

    @Test
    void testLateMappingRetriesFailedPullWithSameMappingListener() throws Exception {
        AbstractServiceNameMapping source = mock(AbstractServiceNameMapping.class);
        when(source.getMappingLock(any())).thenReturn(new ReentrantLock());
        Set<String> apps = Collections.singleton(APP_NAME1);
        when(source.getAndListen(any(), any(), any()))
                .thenReturn(Collections.emptySet())
                .thenReturn(apps);
        when(serviceDiscovery.isAvailable()).thenReturn(true);
        when(serviceDiscovery.getInstances(APP_NAME1))
                .thenThrow(new IllegalStateException("temporarily unavailable"))
                .thenReturn(instanceList1);
        MockServiceInstancesChangedListener recovered =
                spy(new MockServiceInstancesChangedListener(apps, serviceDiscovery));
        when(serviceDiscovery.createListener(apps)).thenReturn(instanceListener, recovered);
        NotifyListener listener = mock(NotifyListener.class);
        when(listener.getConsumerUrl()).thenReturn(url);
        List<URL> addresses = Collections.singletonList(URL.valueOf("dubbo://127.0.0.1:20880/TestService1"));
        doReturn(addresses).when(recovered).getAddresses(any(), any());
        CountDownLatch delivered = new CountDownLatch(1);
        doAnswer(inv -> {
                    delivered.countDown();
                    return null;
                })
                .when(listener)
                .notify(addresses);
        URL registry = registryURL.addParameter(CHECK_KEY, false).addParameter(REGISTRY_RETRY_PERIOD_KEY, 50);
        ServiceDiscoveryRegistry discovery = new ServiceDiscoveryRegistry(registry, serviceDiscovery, source);
        try {
            discovery.subscribe(url, listener);
            ArgumentCaptor<MappingListener> mappingCallback = ArgumentCaptor.forClass(MappingListener.class);
            verify(source).getAndListen(any(), any(), mappingCallback.capture());
            MappingListener callback = mappingCallback.getValue();
            callback.onEvent(new MappingChangedEvent(ServiceNameMapping.buildMappingKey(url), apps));
            assertTrue(delivered.await(5, TimeUnit.SECONDS));
            verify(source, times(2)).getAndListen(any(), any(), eq(callback));
            verify(instanceListener).destroy();
            verify(recovered).onEvent(any());
        } finally {
            discovery.destroy();
        }
    }

    @Test
    void testMappingChangeRespectsEachConsumersCheckSetting() {
        AbstractServiceNameMapping source = mock(AbstractServiceNameMapping.class);
        when(source.getMappingLock(any())).thenReturn(new ReentrantLock());
        when(source.getAndListen(any(), any(), any())).thenReturn(Collections.emptySet());
        when(serviceDiscovery.createListener(any()))
                .thenAnswer(inv -> new MockServiceInstancesChangedListener(inv.getArgument(0), serviceDiscovery));
        URL strict = url.addParameter(CHECK_KEY, true);
        NotifyListener listener = mock(NotifyListener.class);
        when(listener.getConsumerUrl()).thenReturn(strict);
        ServiceDiscoveryRegistry discovery =
                new ServiceDiscoveryRegistry(registryURL.addParameter(CHECK_KEY, true), serviceDiscovery, source);
        try {
            discovery.subscribe(strict, listener);
            NotifyListener lenient = mock(NotifyListener.class);
            when(lenient.getConsumerUrl()).thenReturn(url);
            discovery.subscribe(url, lenient);
            ArgumentCaptor<MappingListener> callback = ArgumentCaptor.forClass(MappingListener.class);
            verify(source, times(2)).getAndListen(any(), any(), callback.capture());
            MappingListener strictCallback = callback.getAllValues().get(0);
            MappingListener lenientCallback = callback.getAllValues().get(1);
            String key = ServiceNameMapping.buildMappingKey(strict);
            strictCallback.onEvent(new MappingChangedEvent(key, Collections.singleton(APP_NAME1)));
            verify(serviceDiscovery).getInstances(APP_NAME1);
            strictCallback.onEvent(new MappingChangedEvent(key, Collections.singleton(APP_NAME2)));
            verify(serviceDiscovery).getInstances(APP_NAME2);
            IllegalStateException failure = new IllegalStateException("third app unavailable");
            when(serviceDiscovery.getInstances(APP_NAME3)).thenThrow(failure);
            MappingChangedEvent change = new MappingChangedEvent(key, Collections.singleton(APP_NAME3));
            assertSame(failure, assertThrows(IllegalStateException.class, () -> strictCallback.onEvent(change)));
            assertDoesNotThrow(() -> lenientCallback.onEvent(change));
            verify(serviceDiscovery, times(2)).getInstances(APP_NAME3);
        } finally {
            discovery.destroy();
        }
    }
}

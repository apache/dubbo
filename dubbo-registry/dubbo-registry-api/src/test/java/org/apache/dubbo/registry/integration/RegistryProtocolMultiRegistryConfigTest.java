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
import org.apache.dubbo.common.config.configcenter.ConfigChangeType;
import org.apache.dubbo.common.config.configcenter.ConfigChangedEvent;
import org.apache.dubbo.common.config.configcenter.ConfigurationListener;
import org.apache.dubbo.common.config.configcenter.DynamicConfiguration;
import org.apache.dubbo.common.deploy.ApplicationDeployer;
import org.apache.dubbo.common.extension.ExtensionLoader;
import org.apache.dubbo.common.url.component.ServiceConfigURL;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.registry.Registry;
import org.apache.dubbo.registry.RegistryFactory;
import org.apache.dubbo.rpc.Exporter;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.apache.dubbo.rpc.model.ProviderModel;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.apache.dubbo.common.constants.CommonConstants.APPLICATION_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.INTERFACE_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.PROVIDER;
import static org.apache.dubbo.common.constants.CommonConstants.SIDE_KEY;
import static org.apache.dubbo.common.constants.RegistryConstants.DYNAMIC_KEY;
import static org.apache.dubbo.common.constants.RegistryConstants.REGISTRY_KEY;
import static org.apache.dubbo.common.constants.RegistryConstants.REGISTRY_PROTOCOL;
import static org.apache.dubbo.registry.Constants.CONFIGURATORS_SUFFIX;
import static org.apache.dubbo.registry.Constants.ENABLE_CONFIGURATION_LISTEN;
import static org.apache.dubbo.registry.Constants.REGISTER_KEY;
import static org.apache.dubbo.rpc.cluster.Constants.EXPORT_KEY;
import static org.apache.dubbo.rpc.cluster.Constants.WEIGHT_KEY;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Reproduces https://github.com/apache/dubbo/issues/15803: when one service is exported to two
 * registries which share one dynamic configuration center, a later interface-level weight
 * update must be applied to both registries.
 */
class RegistryProtocolMultiRegistryConfigTest {

    private static final String APPLICATION_NAME = "multi-registry-config-test";
    private static final int FIRST_REGISTRY_PORT = 2181;
    private static final int SECOND_REGISTRY_PORT = 2182;

    @AfterEach
    void tearDown() {
        Mockito.framework().clearInlineMocks();
        ApplicationModel.defaultModel().destroy();
    }

    @Test
    void shouldApplyEveryConfigUpdateToBothRegistries() {
        Fixture fixture = fixture();

        fixture.pushWeight(80);
        Assertions.assertEquals(80, fixture.firstWeight());
        Assertions.assertEquals(80, fixture.secondWeight());

        fixture.pushWeight(81);
        Assertions.assertEquals(81, fixture.firstWeight());
        Assertions.assertEquals(81, fixture.secondWeight());
    }

    @Test
    void shouldApplyEveryConfigUpdateToBothRegistriesWithReverseNotificationOrder() {
        Fixture fixture = new Fixture(new FixtureOptions().reverseNotificationOrder());

        fixture.pushWeight(80);
        Assertions.assertEquals(80, fixture.firstWeight());
        Assertions.assertEquals(80, fixture.secondWeight());

        fixture.pushWeight(81);
        Assertions.assertEquals(81, fixture.firstWeight());
        Assertions.assertEquals(81, fixture.secondWeight());
    }

    @Test
    void shouldKeepSingleRegistryConfigUpdatesWorking() {
        Fixture fixture = new Fixture(new FixtureOptions().singleRegistry());

        fixture.pushWeight(80);
        Assertions.assertEquals(80, fixture.firstWeight());

        fixture.pushWeight(81);
        Assertions.assertEquals(81, fixture.firstWeight());
    }

    @Test
    void shouldHandleConfigNotificationDeliveredDuringListenerInitialization() {
        Fixture fixture = new Fixture(new FixtureOptions().initialNotification(80));

        Assertions.assertEquals(80, fixture.firstWeight());
        Assertions.assertEquals(80, fixture.secondWeight());
        Assertions.assertEquals(2, fixture.serviceListenerCount());

        fixture.pushWeight(81);
        Assertions.assertEquals(81, fixture.firstWeight());
        Assertions.assertEquals(81, fixture.secondWeight());
    }

    @Test
    void shouldKeepNewerSnapshotAfterSynchronousSubscriptionCallback() {
        Fixture fixture = new Fixture(new FixtureOptions().synchronousCallbackThenNewSnapshot());

        Assertions.assertEquals(81, fixture.firstWeight());
        Assertions.assertEquals(81, fixture.secondWeight());
    }

    @Test
    void shouldContinueLocalUnexportWhenListenerRemovalFails() {
        Fixture fixture = new Fixture(new FixtureOptions().singleRegistry());
        fixture.configuration.failNextRemoveListener();

        Assertions.assertDoesNotThrow(() -> fixture.firstExporter.unexport());
        Assertions.assertEquals(1, fixture.protocolUnexportCount());
    }

    @Test
    void shouldKeepOtherRegistryUpdatingWhenListenerRemovalFails() {
        Fixture fixture = fixture();
        fixture.pushWeight(80);
        fixture.configuration.failNextRemoveListener();

        Assertions.assertDoesNotThrow(() -> fixture.firstExporter.unexport());
        Mockito.clearInvocations(fixture.firstRegistry, fixture.secondRegistry);

        fixture.pushWeight(81);

        Assertions.assertEquals(81, fixture.secondWeight());
        verify(fixture.firstRegistry, never()).reExportRegister(any());
        verify(fixture.secondRegistry, times(1)).reExportRegister(any());
    }

    @Test
    void shouldKeepOtherRegistryExporterAfterPartialUnexport() {
        Fixture fixture = fixture();
        fixture.pushWeight(80);
        Assertions.assertEquals(80, fixture.secondWeight());

        fixture.firstExporter.unexport();
        Mockito.clearInvocations(fixture.firstRegistry, fixture.secondRegistry);

        // reExport only depends on the bounds map. This isolates the partial-unexport
        // bounds regression from the service-configuration-listener regression.
        fixture.registryProtocol.reExport(
                fixture.secondRegistryInvoker, fixture.providerUrl.addParameter(WEIGHT_KEY, "81"));

        Assertions.assertEquals(81, fixture.secondWeight());
        verify(fixture.firstRegistry, never()).reExportRegister(any());
        verify(fixture.secondRegistry, times(1)).reExportRegister(any());
    }

    @Test
    void shouldKeepRemainingRegistryUpdatingAfterPartialUnexport() {
        Fixture fixture = fixture();
        fixture.pushWeight(80);
        Assertions.assertEquals(80, fixture.firstWeight());
        Assertions.assertEquals(80, fixture.secondWeight());

        fixture.firstExporter.unexport();
        Assertions.assertEquals(1, fixture.serviceListenerCount());
        Mockito.clearInvocations(fixture.firstRegistry, fixture.secondRegistry);

        fixture.pushWeight(81);

        Assertions.assertEquals(81, fixture.secondWeight());
        verify(fixture.firstRegistry, never()).reExportRegister(any());
        verify(fixture.secondRegistry, times(1)).reExportRegister(any());
    }

    @Test
    void shouldIgnoreCapturedListenerAfterUnexport() throws Exception {
        Fixture fixture = fixture();
        fixture.pushWeight(80);

        CountDownLatch snapshotReady = fixture.configuration.pauseAfterSnapshot();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> publish = executor.submit(() -> fixture.pushWeight(81));
        try {
            Assertions.assertTrue(snapshotReady.await(5, TimeUnit.SECONDS));

            fixture.firstExporter.unexport();
            Assertions.assertEquals(1, fixture.serviceListenerCount());
            Mockito.clearInvocations(fixture.firstRegistry, fixture.secondRegistry);

            fixture.configuration.releasePublish();
            publish.get(5, TimeUnit.SECONDS);

            Assertions.assertEquals(81, fixture.secondWeight());
            verify(fixture.firstRegistry, never()).reExportRegister(any());
            verify(fixture.secondRegistry, times(1)).reExportRegister(any());
        } finally {
            fixture.configuration.releasePublish();
            executor.shutdownNow();
        }
    }

    @Test
    void shouldRollbackNewServiceConfigurationListenerAndOverrideListenerWhenLocalExportFails() {
        Fixture fixture = new Fixture(new FixtureOptions().failSecondLocalExport());
        fixture.pushWeight(80);
        Assertions.assertEquals(80, fixture.firstWeight());
        Assertions.assertEquals(1, fixture.serviceListenerCount());
        Assertions.assertEquals(1, fixture.overrideListenerCount());

        Assertions.assertThrows(RpcException.class, fixture::exportSecondRegistry);

        Assertions.assertEquals(1, fixture.serviceListenerCount());
        Assertions.assertEquals(1, fixture.configuration.removeListenerCount());
        Assertions.assertEquals(1, fixture.overrideListenerCount());
        Assertions.assertFalse(fixture.hasEmptyOverrideListenerSet());
        verify(fixture.secondRegistry, never()).register(any());
        verify(fixture.secondRegistry, never()).subscribe(any(), any());

        fixture.pushWeight(81);
        Assertions.assertEquals(81, fixture.firstWeight());
        Assertions.assertEquals(1, fixture.serviceListenerCount());
        Assertions.assertEquals(1, fixture.overrideListenerCount());
    }

    @Test
    void shouldRollbackNewServiceConfigurationListenerAndOverrideListenerWhenRegistryLookupFails() {
        Fixture fixture = new Fixture(new FixtureOptions().failSecondRegistryLookup());
        fixture.pushWeight(80);
        Assertions.assertEquals(80, fixture.firstWeight());
        Assertions.assertEquals(1, fixture.serviceListenerCount());
        Assertions.assertEquals(1, fixture.overrideListenerCount());

        Assertions.assertThrows(RpcException.class, fixture::exportSecondRegistry);

        Assertions.assertEquals(1, fixture.serviceListenerCount());
        Assertions.assertEquals(1, fixture.configuration.removeListenerCount());
        Assertions.assertEquals(1, fixture.overrideListenerCount());
        Assertions.assertFalse(fixture.hasEmptyOverrideListenerSet());
        Assertions.assertEquals(0, fixture.protocolUnexportCount());
        verify(fixture.secondRegistry, never()).register(any());

        fixture.pushWeight(81);
        Assertions.assertEquals(81, fixture.firstWeight());
        Assertions.assertEquals(1, fixture.serviceListenerCount());
        Assertions.assertEquals(1, fixture.overrideListenerCount());
    }

    @Test
    void shouldRemoveAllServiceConfigurationListenersAfterFullUnexport() {
        Fixture fixture = fixture();
        Assertions.assertEquals(2, fixture.serviceListenerCount());

        fixture.firstExporter.unexport();
        fixture.secondExporter.unexport();

        Assertions.assertEquals(0, fixture.serviceListenerCount());
    }

    @Test
    void shouldRemoveServiceConfigurationListenersWhenNotRegistered() {
        Fixture fixture = new Fixture(new FixtureOptions().withoutRegistration());
        Assertions.assertEquals(2, fixture.serviceListenerCount());

        fixture.firstExporter.unexport();
        fixture.secondExporter.unexport();

        Assertions.assertEquals(0, fixture.serviceListenerCount());
        verify(fixture.firstRegistry, never()).register(any());
        verify(fixture.secondRegistry, never()).register(any());
    }

    @Test
    void shouldNotSubscribeWhenConfigurationListenIsDisabled() {
        Fixture fixture = new Fixture(new FixtureOptions().withoutConfigurationListen());
        Assertions.assertEquals(0, fixture.serviceListenerCount());

        fixture.pushWeight(80);
        Assertions.assertEquals(100, fixture.firstWeight());
        Assertions.assertEquals(100, fixture.secondWeight());

        fixture.firstExporter.unexport();
        fixture.secondExporter.unexport();
        Assertions.assertEquals(0, fixture.serviceListenerCount());
    }

    @Test
    void shouldRemoveServiceConfigurationListenersOnDestroy() {
        Fixture fixture = fixture();
        Assertions.assertEquals(2, fixture.serviceListenerCount());

        fixture.registryProtocol.destroy();

        Assertions.assertEquals(0, fixture.serviceListenerCount());
    }

    private static Fixture fixture() {
        return new Fixture(new FixtureOptions());
    }

    private static final class FixtureOptions {
        private boolean registerProvider = true;
        private boolean configurationListenEnabled = true;
        private boolean reverseNotificationOrder;
        private boolean exportSecondRegistry = true;
        private Integer initialNotificationWeight;
        private boolean synchronousCallbackThenNewSnapshot;
        private boolean failSecondLocalExport;
        private boolean failSecondRegistryLookup;

        private FixtureOptions singleRegistry() {
            this.exportSecondRegistry = false;
            return this;
        }

        private FixtureOptions withoutRegistration() {
            this.registerProvider = false;
            return this;
        }

        private FixtureOptions withoutConfigurationListen() {
            this.configurationListenEnabled = false;
            return this;
        }

        private FixtureOptions reverseNotificationOrder() {
            this.reverseNotificationOrder = true;
            return this;
        }

        private FixtureOptions initialNotification(int weight) {
            this.initialNotificationWeight = weight;
            return this;
        }

        private FixtureOptions synchronousCallbackThenNewSnapshot() {
            this.synchronousCallbackThenNewSnapshot = true;
            return this;
        }

        private FixtureOptions failSecondLocalExport() {
            this.failSecondLocalExport = true;
            return this;
        }

        private FixtureOptions failSecondRegistryLookup() {
            this.failSecondRegistryLookup = true;
            return this;
        }
    }

    private static final class Fixture {

        private final ModuleModel moduleModel;
        private final InMemoryDynamicConfiguration configuration;
        private final Registry firstRegistry = mock(Registry.class);
        private final Registry secondRegistry = mock(Registry.class);
        private final RegistryProtocol registryProtocol;
        private final URL providerUrl;
        private final String ruleKey;
        private final Invoker<?> secondRegistryInvoker;
        private final Exporter<?> firstExporter;
        private final Exporter<?> secondExporter;
        private final AtomicInteger protocolUnexportCount = new AtomicInteger();

        private Fixture(FixtureOptions options) {
            ApplicationModel applicationModel = ApplicationModel.defaultModel();
            applicationModel.getApplicationConfigManager().setApplication(new ApplicationConfig(APPLICATION_NAME));
            applicationModel.setDeployer(mock(ApplicationDeployer.class));

            registryProtocol = new RegistryProtocol() {
                @Override
                protected Registry getRegistry(URL registryUrl) {
                    if (options.failSecondRegistryLookup && registryUrl.getPort() == SECOND_REGISTRY_PORT) {
                        throw new RpcException("registry B unavailable");
                    }
                    return super.getRegistry(registryUrl);
                }
            };

            moduleModel = Mockito.spy(applicationModel.getDefaultModule());
            configuration = new InMemoryDynamicConfiguration(options.reverseNotificationOrder);
            moduleModel.modelEnvironment().setDynamicConfiguration(configuration);
            if (!options.configurationListenEnabled) {
                moduleModel
                        .modelEnvironment()
                        .setAppExternalConfigMap(
                                Collections.singletonMap(ENABLE_CONFIGURATION_LISTEN, Boolean.FALSE.toString()));
            }

            RegistryFactory registryFactory = mock(RegistryFactory.class);
            when(registryFactory.getRegistry(any(URL.class))).thenAnswer(invocation -> {
                URL url = invocation.getArgument(0);
                return url.getPort() == FIRST_REGISTRY_PORT ? firstRegistry : secondRegistry;
            });
            @SuppressWarnings("unchecked")
            ExtensionLoader<RegistryFactory> registryFactoryLoader = mock(ExtensionLoader.class);
            when(registryFactoryLoader.getAdaptiveExtension()).thenReturn(registryFactory);
            when(moduleModel.getExtensionLoader(RegistryFactory.class)).thenReturn(registryFactoryLoader);

            ProviderModel providerModel = mock(ProviderModel.class);
            List<ProviderModel.RegisterStatedURL> statedUrls = new CopyOnWriteArrayList<>();
            when(providerModel.getServiceKey()).thenReturn(DemoService.class.getName());
            when(providerModel.getStatedUrl()).thenReturn(statedUrls);
            doAnswer(invocation -> {
                        statedUrls.add(invocation.getArgument(0));
                        return null;
                    })
                    .when(providerModel)
                    .addStatedUrl(any(ProviderModel.RegisterStatedURL.class));
            applicationModel.getFrameworkModel().getServiceRepository().registerProvider(providerModel);

            Map<String, String> providerParameters = new HashMap<>();
            providerParameters.put(INTERFACE_KEY, DemoService.class.getName());
            providerParameters.put(SIDE_KEY, PROVIDER);
            providerParameters.put(APPLICATION_KEY, APPLICATION_NAME);
            providerParameters.put(DYNAMIC_KEY, Boolean.TRUE.toString());
            providerParameters.put(WEIGHT_KEY, "100");
            if (!options.registerProvider) {
                providerParameters.put(REGISTER_KEY, Boolean.FALSE.toString());
            }
            providerUrl = new ServiceConfigURL(
                            "dubbo", "127.0.0.1", 20880, DemoService.class.getName(), providerParameters)
                    .setScopeModel(moduleModel)
                    .setServiceModel(providerModel);
            ruleKey = DynamicConfiguration.getRuleKey(providerUrl) + CONFIGURATORS_SUFFIX;

            if (options.initialNotificationWeight != null) {
                configuration.setConfig(
                        ruleKey, DynamicConfiguration.DEFAULT_GROUP, weightRule(options.initialNotificationWeight));
                configuration.notifyOnAdd();
            }
            if (options.synchronousCallbackThenNewSnapshot) {
                configuration.setConfig(ruleKey, DynamicConfiguration.DEFAULT_GROUP, weightRule(80));
                configuration.notifyOnAdd();
                configuration.updateAfterAddListener(ruleKey, DynamicConfiguration.DEFAULT_GROUP, weightRule(81));
            }

            Protocol protocol = mock(Protocol.class);
            doAnswer(invocation -> {
                        Invoker<?> invoker = invocation.getArgument(0);
                        Exporter<Object> exporter = mock(Exporter.class);
                        when(exporter.getInvoker()).thenReturn((Invoker<Object>) invoker);
                        doAnswer(unexport -> {
                                    protocolUnexportCount.incrementAndGet();
                                    return null;
                                })
                                .when(exporter)
                                .unexport();
                        return exporter;
                    })
                    .when(protocol)
                    .export(any());

            registryProtocol.setFrameworkModel(applicationModel.getFrameworkModel());
            registryProtocol.setProtocol(protocol);
            if (options.failSecondLocalExport) {
                installFailingExporterFactory();
            }

            firstExporter = registryProtocol.export(
                    registryInvoker(registryUrl(moduleModel, FIRST_REGISTRY_PORT), providerUrl));
            if (options.exportSecondRegistry) {
                secondRegistryInvoker = registryInvoker(registryUrl(moduleModel, SECOND_REGISTRY_PORT), providerUrl);
                if (options.failSecondLocalExport || options.failSecondRegistryLookup) {
                    secondExporter = null;
                } else {
                    secondExporter = registryProtocol.export(secondRegistryInvoker);
                }
            } else {
                secondRegistryInvoker = null;
                secondExporter = null;
            }
        }

        private void installFailingExporterFactory() {
            try {
                Field field = RegistryProtocol.class.getDeclaredField("exporterFactory");
                field.setAccessible(true);
                ExporterFactory delegate = (ExporterFactory) field.get(registryProtocol);
                ExporterFactory failingFactory = new ExporterFactory() {
                    private int createCount;

                    @Override
                    protected ReferenceCountExporter<?> createExporter(
                            String providerKey, Callable<Exporter<?>> exporterProducer) {
                        if (++createCount == 2) {
                            throw new RpcException("local export failed");
                        }
                        return delegate.createExporter(providerKey, exporterProducer);
                    }
                };
                field.set(registryProtocol, failingFactory);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        private Exporter<?> exportSecondRegistry() {
            return registryProtocol.export(secondRegistryInvoker);
        }

        private Map<?, ?> overrideListeners() {
            try {
                Method providerListenerMethod =
                        RegistryProtocol.class.getDeclaredMethod("getProviderConfigurationListener", ModuleModel.class);
                providerListenerMethod.setAccessible(true);
                Object providerListener = providerListenerMethod.invoke(registryProtocol, moduleModel);
                Method overrideListenersMethod = providerListener.getClass().getDeclaredMethod("getOverrideListeners");
                overrideListenersMethod.setAccessible(true);
                return (Map<?, ?>) overrideListenersMethod.invoke(providerListener);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        private int overrideListenerCount() {
            return overrideListeners().values().stream()
                    .mapToInt(listeners -> ((Set<?>) listeners).size())
                    .sum();
        }

        private boolean hasEmptyOverrideListenerSet() {
            return overrideListeners().values().stream().anyMatch(listeners -> ((Set<?>) listeners).isEmpty());
        }

        private void pushWeight(int weight) {
            configuration.publishConfig(ruleKey, DynamicConfiguration.DEFAULT_GROUP, weightRule(weight));
        }

        private int firstWeight() {
            return exportedWeight(firstExporter);
        }

        private int secondWeight() {
            Assertions.assertNotNull(secondExporter);
            return exportedWeight(secondExporter);
        }

        private int serviceListenerCount() {
            return configuration.listenerCount(ruleKey, DynamicConfiguration.DEFAULT_GROUP);
        }

        private int protocolUnexportCount() {
            return protocolUnexportCount.get();
        }

        private static Invoker<?> registryInvoker(URL registryUrl, URL providerUrl) {
            Invoker<?> invoker = mock(Invoker.class);
            when(invoker.getUrl()).thenReturn(registryUrl.putAttribute(EXPORT_KEY, providerUrl));
            return invoker;
        }

        private static URL registryUrl(ModuleModel moduleModel, int port) {
            Map<String, String> parameters = new HashMap<>();
            parameters.put(APPLICATION_KEY, APPLICATION_NAME);
            parameters.put(REGISTRY_KEY, "simple");
            return new ServiceConfigURL(
                            REGISTRY_PROTOCOL,
                            "127.0.0.1",
                            port,
                            "org.apache.dubbo.registry.RegistryService",
                            parameters)
                    .setScopeModel(moduleModel);
        }

        private static int exportedWeight(Exporter<?> exporter) {
            return exporter.getInvoker().getUrl().getParameter(WEIGHT_KEY, -1);
        }

        private static String weightRule(int weight) {
            return "configVersion: v2.7\n"
                    + "scope: service\n"
                    + "key: " + DemoService.class.getName() + "\n"
                    + "enabled: true\n"
                    + "configs:\n"
                    + "- addresses: ['0.0.0.0']\n"
                    + "  side: provider\n"
                    + "  parameters:\n"
                    + "    weight: " + weight + "\n";
        }
    }

    /**
     * Simple in-memory dynamic configuration which, like the real Nacos/Zookeeper wrappers,
     * notifies the listeners of one key in registration order by default.
     */
    private static class InMemoryDynamicConfiguration implements DynamicConfiguration {

        private final Map<String, String> configs = new ConcurrentHashMap<>();
        private final Map<String, Set<ConfigurationListener>> listeners = new ConcurrentHashMap<>();
        private final boolean reverseNotificationOrder;
        private final AtomicInteger failRemoveCount = new AtomicInteger();
        private final AtomicInteger removeListenerCount = new AtomicInteger();
        private boolean notifyOnAdd;
        private volatile CountDownLatch snapshotReady;
        private volatile CountDownLatch publishRelease;
        private volatile String afterAddListenerKey;
        private volatile String afterAddListenerGroup;
        private volatile String afterAddListenerContent;

        private InMemoryDynamicConfiguration(boolean reverseNotificationOrder) {
            this.reverseNotificationOrder = reverseNotificationOrder;
        }

        @Override
        public void addListener(String key, String group, ConfigurationListener listener) {
            listeners
                    .computeIfAbsent(listenerKey(key, group), k -> new CopyOnWriteArraySet<>())
                    .add(listener);
            if (notifyOnAdd) {
                String content = configs.get(listenerKey(key, group));
                if (content != null) {
                    listener.process(new ConfigChangedEvent(key, group, content, ConfigChangeType.MODIFIED));
                }
            }
            if (key.equals(afterAddListenerKey) && group.equals(afterAddListenerGroup)) {
                configs.put(listenerKey(key, group), afterAddListenerContent);
                afterAddListenerKey = null;
            }
        }

        @Override
        public void removeListener(String key, String group, ConfigurationListener listener) {
            removeListenerCount.incrementAndGet();
            if (failRemoveCount.getAndDecrement() > 0) {
                throw new IllegalStateException("simulated config center remove failure");
            }
            Set<ConfigurationListener> keyListeners = listeners.get(listenerKey(key, group));
            if (keyListeners != null) {
                keyListeners.remove(listener);
            }
        }

        @Override
        public String getConfig(String key, String group, long timeout) throws IllegalStateException {
            return configs.get(listenerKey(key, group));
        }

        @Override
        public String getInternalProperty(String key) {
            return null;
        }

        @Override
        public boolean publishConfig(String key, String group, String content) {
            configs.put(listenerKey(key, group), content);
            Set<ConfigurationListener> keyListeners = listeners.get(listenerKey(key, group));
            if (keyListeners == null) {
                return true;
            }
            List<ConfigurationListener> snapshot = new ArrayList<>(keyListeners);
            if (reverseNotificationOrder) {
                Collections.reverse(snapshot);
            }
            CountDownLatch ready = snapshotReady;
            if (ready != null) {
                ready.countDown();
                try {
                    publishRelease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            for (ConfigurationListener listener : snapshot) {
                listener.process(new ConfigChangedEvent(key, group, content, ConfigChangeType.MODIFIED));
            }
            return true;
        }

        private CountDownLatch pauseAfterSnapshot() {
            CountDownLatch ready = new CountDownLatch(1);
            publishRelease = new CountDownLatch(1);
            snapshotReady = ready;
            return ready;
        }

        private void releasePublish() {
            CountDownLatch release = publishRelease;
            if (release != null) {
                release.countDown();
            }
        }

        private void failNextRemoveListener() {
            failRemoveCount.set(1);
        }

        private int removeListenerCount() {
            return removeListenerCount.get();
        }

        private void setConfig(String key, String group, String content) {
            configs.put(listenerKey(key, group), content);
        }

        private void notifyOnAdd() {
            this.notifyOnAdd = true;
        }

        private void updateAfterAddListener(String key, String group, String content) {
            afterAddListenerKey = key;
            afterAddListenerGroup = group;
            afterAddListenerContent = content;
        }

        private int listenerCount(String key, String group) {
            Set<ConfigurationListener> keyListeners = listeners.get(listenerKey(key, group));
            return keyListeners == null ? 0 : keyListeners.size();
        }

        private static String listenerKey(String key, String group) {
            return key + "@" + group;
        }
    }
}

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
import org.apache.dubbo.common.config.configcenter.ConfigurationListener;
import org.apache.dubbo.common.config.configcenter.DynamicConfiguration;
import org.apache.dubbo.common.deploy.ApplicationDeployer;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.registry.NotifyListener;
import org.apache.dubbo.registry.Registry;
import org.apache.dubbo.rpc.Exporter;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.apache.dubbo.rpc.model.ProviderModel;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static org.apache.dubbo.registry.Constants.CONFIGURATORS_SUFFIX;
import static org.apache.dubbo.rpc.cluster.Constants.EXPORT_KEY;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Registry attempts share a local exporter until the last registry releases it.
 *
 * @date 2026-12-15
 */
class RegistryExportRollbackTest {
    private final ApplicationModel application = ApplicationModel.defaultModel();
    private final ModuleModel module = application.getDefaultModule();
    private final ProviderModel provider = mock(ProviderModel.class);
    private final Registry first = mock(Registry.class);
    private final Registry second = mock(Registry.class);
    private final Protocol protocol = mock(Protocol.class);
    private final Exporter<?> local = mock(Exporter.class);
    private final AtomicInteger callbacks = new AtomicInteger();
    private final RegistryProtocol registry = new RegistryProtocol() {
        @Override
        protected Registry getRegistry(URL url) {
            return url.getPort() == 2181 ? first : second;
        }

        @Override
        public <T> void reExport(Invoker<T> invoker, URL url) {
            callbacks.incrementAndGet();
        }
    };
    private Invoker<?> a;
    private Invoker<?> b;

    @BeforeEach
    void setUp() {
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("export-test"));
        application.setDeployer(mock(ApplicationDeployer.class));
        String service = DemoService.class.getName();
        when(provider.getServiceKey()).thenReturn(service);
        module.getServiceRepository().registerProvider(provider);
        URL url = URL.valueOf("dubbo://127.0.0.1:20880/" + service + "?interface=" + service)
                .setScopeModel(module)
                .setServiceModel(provider);
        a = invoker(first, 2181, url);
        b = invoker(second, 2182, url);
        doReturn(local).when(protocol).export(any());
        registry.setFrameworkModel(application.getFrameworkModel());
        registry.setProtocol(protocol);
    }

    private Invoker<?> invoker(Registry target, int port, URL providerUrl) {
        URL url = URL.valueOf("registry://127.0.0.1:" + port
                        + "/org.apache.dubbo.registry.RegistryService?registry=zookeeper")
                .setScopeModel(module);
        when(target.getUrl()).thenReturn(url);
        Invoker<?> invoker = mock(Invoker.class);
        when(invoker.getUrl()).thenReturn(url.putAttribute(EXPORT_KEY, providerUrl));
        doReturn(DemoService.class).when(invoker).getInterface();
        return invoker;
    }

    @AfterEach
    void tearDown() {
        try {
            registry.destroy();
        } finally {
            module.getServiceRepository().unregisterProvider(provider);
            application.destroy();
        }
    }

    @Test
    void failedRegistrationPreservesLiveCallback() {
        Exporter<?> active = registry.export(a);
        ArgumentCaptor<NotifyListener> listener = ArgumentCaptor.forClass(NotifyListener.class);
        verify(first).subscribe(any(), listener.capture());
        URL rule = URL.valueOf("override://0.0.0.0/" + DemoService.class.getName() + "?timeout=3210")
                .setScopeModel(module);
        listener.getValue().notify(Collections.singletonList(rule));
        assertEquals(1, callbacks.get());

        doThrow(new RpcException("registration failed")).when(second).register(any());
        assertThrows(RpcException.class, () -> registry.export(b));
        listener.getValue().notify(Collections.singletonList(rule));
        assertEquals(2, callbacks.get());
        verify(local, never()).unexport();
        active.unexport();
        verify(local).unexport();
    }

    @Test
    void rollbackPreservesListenerInstalledWhileRegistrationWasInFlight() {
        RpcException failure = new RpcException("registration failed");
        AtomicReference<Exporter<?>> active = new AtomicReference<>();
        doAnswer(call -> {
                    active.set(registry.export(b));
                    throw failure;
                })
                .when(first)
                .register(any());

        assertSame(failure, assertThrows(RpcException.class, () -> registry.export(a)));
        ArgumentCaptor<NotifyListener> listener = ArgumentCaptor.forClass(NotifyListener.class);
        verify(second).subscribe(any(), listener.capture());
        URL rule = URL.valueOf("override://0.0.0.0/" + DemoService.class.getName() + "?timeout=3210")
                .setScopeModel(module);
        listener.getValue().notify(Collections.singletonList(rule));
        assertEquals(1, callbacks.get());
        verify(local, never()).unexport();
        active.get().unexport();
        verify(local).unexport();
    }

    @Test
    void failedRetryDoesNotUnregisterReusedWrapper() {
        Exporter<?> active = registry.export(a);
        doThrow(new RpcException("retry failed")).when(first).register(any());
        assertThrows(RpcException.class, () -> registry.export(a));
        verify(first, never()).unregister(any());
        verify(local, never()).unexport();
        active.unexport();
        verify(first).unregister(any());
        verify(local).unexport();
    }

    @Test
    void cleanupFailureIsSuppressedAndRemainingCleanupStillRuns() {
        RpcException failure = new RpcException("registration failed");
        RpcException cleanup = new RpcException("cleanup failed");
        doThrow(failure).when(second).register(any());
        doThrow(cleanup).when(second).unregister(any());
        assertSame(failure, assertThrows(RpcException.class, () -> registry.export(b)));
        assertArrayEquals(new Throwable[] {cleanup}, failure.getSuppressed());
        verify(local).unexport();
    }

    @Test
    void cleanupRethrowingOriginalFailureDoesNotCauseSelfSuppression() {
        RpcException failure = new RpcException("registry unavailable");
        doThrow(failure).when(second).register(any());
        doThrow(failure).when(second).unregister(any());
        assertSame(failure, assertThrows(RpcException.class, () -> registry.export(b)));
        assertEquals(0, failure.getSuppressed().length);
        verify(local).unexport();
    }

    @Test
    void failedRuleLookupRemovesTheSubscriptionCreatedBeforeLocalExport() {
        DynamicConfiguration config = mock(DynamicConfiguration.class);
        module.modelEnvironment().setDynamicConfiguration(config);
        URL url = (URL) a.getUrl().getAttribute(EXPORT_KEY);
        String key = DynamicConfiguration.getRuleKey(url) + CONFIGURATORS_SUFFIX;
        IllegalStateException failure = new IllegalStateException("rule lookup failed");
        when(config.getConfig(eq(key), any(), anyLong())).thenThrow(failure);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> registry.export(a)));
        ArgumentCaptor<ConfigurationListener> listener = ArgumentCaptor.forClass(ConfigurationListener.class);
        verify(config).addListener(eq(key), any(), listener.capture());
        verify(config).removeListener(eq(key), any(), eq(listener.getValue()));
        verify(protocol, never()).export(any());
        verify(first, never()).register(any());
    }

    @Test
    void failedSubscriptionOnRetryPreservesTheOriginalSubscription() {
        Exporter<?> active = registry.export(a);
        ArgumentCaptor<NotifyListener> original = ArgumentCaptor.forClass(NotifyListener.class);
        verify(first).subscribe(any(), original.capture());
        RpcException failure = new RpcException("subscription failed");
        doThrow(failure).when(first).subscribe(any(), any());

        assertSame(failure, assertThrows(RpcException.class, () -> registry.export(a)));
        verify(first, never()).unregister(any());
        verify(first, never()).unsubscribe(any(), eq(original.getValue()));
        verify(local, never()).unexport();
        active.unexport();
        verify(first).unsubscribe(any(), eq(original.getValue()));
        verify(local).unexport();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void localExportFailureRollsBackOnlyItsListeners(boolean existingExport) throws Exception {
        DynamicConfiguration config = mock(DynamicConfiguration.class);
        module.modelEnvironment().setDynamicConfiguration(config);
        Exporter<?> active = existingExport ? registry.export(a) : null;

        // Same service key, different port: force a new local export instead of sharing A's exporter.
        URL url = ((URL) a.getUrl().getAttribute(EXPORT_KEY)).setPort(20881);
        Invoker<?> failed = invoker(second, 2182, url);
        Field field = RegistryProtocol.class.getDeclaredField("serviceConfigurationListeners");
        field.setAccessible(true);
        Map<?, ?> listeners = (Map<?, ?>) field.get(registry);
        Object previous = listeners.get(url.getServiceKey());
        RpcException failure = new RpcException("local export failed");
        doThrow(failure).when(protocol).export(any());

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> registry.export(failed));
        assertSame(failure, thrown.getCause());
        verify(second, never()).register(any());
        verify(second, never()).unregister(any());
        verify(local, never()).unexport();

        String key = DynamicConfiguration.getRuleKey(url) + CONFIGURATORS_SUFFIX;
        ArgumentCaptor<ConfigurationListener> service = ArgumentCaptor.forClass(ConfigurationListener.class);
        verify(config, times(existingExport ? 2 : 1)).addListener(eq(key), any(), service.capture());
        assertSame(previous, listeners.get(url.getServiceKey()));
        verify(config).removeListener(eq(key), any(), eq(service.getValue()));

        ArgumentCaptor<ConfigurationListener> applicationListener =
                ArgumentCaptor.forClass(ConfigurationListener.class);
        verify(config).addListener(eq("export-test" + CONFIGURATORS_SUFFIX), any(), applicationListener.capture());
        clearInvocations(failed);
        ((AbstractConfiguratorListener) applicationListener.getValue()).notifyOverrides();
        verify(failed, never()).getUrl();
        if (active != null) {
            active.unexport();
            verify(local).unexport();
        }
    }

    @Test
    void failedLocalExportCanBeRetried() {
        ExporterFactory factory = new ExporterFactory();
        RpcException failure = new RpcException("local export failed");
        RuntimeException thrown = assertThrows(
                RuntimeException.class,
                () -> factory.acquire("key", () -> {
                    throw failure;
                }));
        assertSame(failure, thrown.getCause());
        factory.acquire("key", () -> local).unexport();
        verify(local).unexport();
    }

    @Test
    void waitingAcquisitionRetriesAfterProducerFailure() throws Exception {
        ExporterFactory factory = new ExporterFactory();
        RpcException failure = new RpcException("local export failed");
        AtomicInteger attempts = new AtomicInteger();
        FutureTask<ReferenceCountExporter<?>> retry = new FutureTask<>(() -> factory.acquire("key", () -> {
            attempts.incrementAndGet();
            return local;
        }));
        Thread waiter = new Thread(retry);
        RuntimeException thrown = assertThrows(
                RuntimeException.class,
                () -> factory.acquire("key", () -> {
                    // The waiter must have looked up the same holder before we evict it.
                    waiter.start();
                    await().atMost(5, TimeUnit.SECONDS).until(() -> waiter.getState() == Thread.State.BLOCKED);
                    throw failure;
                }));
        assertSame(failure, thrown.getCause());
        ReferenceCountExporter<?> live = retry.get(5, TimeUnit.SECONDS);
        assertEquals(1, attempts.get());
        live.unexport();
        verify(local).unexport();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lastReleaseBetweenLookupAndIncrementForcesFreshLookup(boolean replaceBeforeIncrement) {
        Exporter<?> replacement = mock(Exporter.class);
        AtomicReference<ReferenceCountExporter<?>> installed = new AtomicReference<>();
        AtomicBoolean releaseAfterLookup = new AtomicBoolean();
        ExporterFactory factory = new ExporterFactory() {
            @Override
            protected ReferenceCountExporter<?> createExporter(String key, Callable<Exporter<?>> producer) {
                ReferenceCountExporter<?> found = super.createExporter(key, producer);
                if (releaseAfterLookup.compareAndSet(true, false)) {
                    found.unexport();
                    if (replaceBeforeIncrement) {
                        installed.set(acquire(key, () -> replacement));
                    }
                }
                return found;
            }
        };
        factory.acquire("key", () -> local);
        releaseAfterLookup.set(true);
        ReferenceCountExporter<?> live = factory.acquire("key", () -> replacement);
        verify(local).unexport();
        if (replaceBeforeIncrement) {
            assertSame(installed.get(), live);
            installed.get().unexport();
            verify(replacement, never()).unexport();
        }
        live.unexport();
        verify(replacement).unexport();
    }

    @Test
    void newRegistrationCannotAcquireRetiringExporter() throws Exception {
        Exporter<?> replacement = mock(Exporter.class);
        doReturn(local, replacement).when(protocol).export(any());
        Exporter<?> active = registry.export(a);
        CountDownLatch retiring = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicBoolean completed = new AtomicBoolean();
        doAnswer(call -> {
                    retiring.countDown();
                    completed.set(finish.await(10, TimeUnit.SECONDS));
                    return null;
                })
                .when(local)
                .unexport();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> release = worker.submit(active::unexport);
            try {
                assertTrue(retiring.await(5, TimeUnit.SECONDS));
                Exporter<?> next = registry.export(b);
                verify(protocol, times(2)).export(any());
                next.unexport();
                verify(replacement).unexport();
            } finally {
                finish.countDown();
                release.get(5, TimeUnit.SECONDS);
            }
            assertTrue(completed.get());
            verify(local).unexport();
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void concurrentRegistrationsKeepOnlyOneReferencePerRegistry() throws Exception {
        // Both calls must reach the factory before either can install B's wrapper.
        CyclicBarrier lookups = new CyclicBarrier(2);
        AtomicBoolean overlap = new AtomicBoolean();
        ExporterFactory factory = new ExporterFactory() {
            @Override
            protected ReferenceCountExporter<?> createExporter(String key, Callable<Exporter<?>> producer) {
                ReferenceCountExporter<?> found = super.createExporter(key, producer);
                if (overlap.get()) {
                    try {
                        lookups.await(5, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
                return found;
            }
        };
        Field field = RegistryProtocol.class.getDeclaredField("exporterFactory");
        field.setAccessible(true);
        field.set(registry, factory);
        registry.export(a);
        overlap.set(true);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> one = workers.submit(() -> registry.export(b));
            Future<?> two = workers.submit(() -> registry.export(b));
            one.get(10, TimeUnit.SECONDS);
            two.get(10, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
        verify(second, times(2)).register(any());
        verify(protocol).export(any());
        registry.destroy();
        verify(local).unexport();
    }
}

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
package org.apache.dubbo.rpc.protocol.tri;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.threadpool.manager.ExecutorRepository;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.remoting.http12.HttpHeaders;
import org.apache.dubbo.remoting.http12.h1.Http1RequestMetadata;
import org.apache.dubbo.remoting.http12.message.DefaultHttpRequest;
import org.apache.dubbo.remoting.http12.rest.Mapping;
import org.apache.dubbo.rpc.Exporter;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.PathResolver;
import org.apache.dubbo.rpc.ProxyFactory;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ConsumerModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleServiceRepository;
import org.apache.dubbo.rpc.model.ProviderModel;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.apache.dubbo.rpc.model.ServiceMetadata;
import org.apache.dubbo.rpc.protocol.tri.rest.mapping.DefaultRequestMappingRegistry;
import org.apache.dubbo.rpc.protocol.tri.service.HealthStatusManager;
import org.apache.dubbo.rpc.protocol.tri.service.TriBuiltinService;
import org.apache.dubbo.rpc.protocol.tri.service.TriHealthImpl;
import org.apache.dubbo.rpc.support.ProtocolUtils;

import java.net.ServerSocket;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TripleProtocolExportTest {
    private FrameworkModel framework;
    private ApplicationModel application;
    private TripleProtocol protocol;
    private TriplePathResolver paths;
    private DefaultRequestMappingRegistry rest;
    private HealthStatusManager health;
    private ProxyFactory proxy;

    @BeforeEach
    void setup() {
        framework = new FrameworkModel();
        application = framework.newApplication();
        protocol = new TripleProtocol(framework);
        paths = spy((TriplePathResolver) framework.getDefaultExtension(PathResolver.class));
        rest = spy(framework.getOrRegisterBean(DefaultRequestMappingRegistry.class));
        health = spy(new HealthStatusManager(new TriHealthImpl()));
        TriBuiltinService builtin = mock(TriBuiltinService.class);
        when(builtin.enable()).thenReturn(true);
        when(builtin.getHealthStatusManager()).thenReturn(health);
        ReflectionTestUtils.setField(protocol, "pathResolver", paths);
        ReflectionTestUtils.setField(protocol, "mappingRegistry", rest);
        ReflectionTestUtils.setField(protocol, "triBuiltinService", builtin);
        proxy = application.getExtensionLoader(ProxyFactory.class).getAdaptiveExtension();
    }

    @AfterEach
    void cleanup() {
        try {
            protocol.destroy();
        } finally {
            framework.destroy();
        }
    }

    @Test
    void missingOptimizerIsValidatedBeforePublishingAnything() {
        Invoker<FailedService> failed =
                provider(FailedService.class, new FailedServiceImpl(), NetUtils.getAvailablePort());
        URL bad = failed.getUrl().addParameter("optimizer", "missing.SerializationOptimizer");
        when(failed.getUrl()).thenReturn(bad);
        RpcException failure = assertThrows(RpcException.class, () -> protocol.export(failed));
        assertTrue(failure.getMessage().contains("Cannot find the serialization optimizer"));
        verify(paths, never()).register(failed);
        verify(rest, never()).register(failed);
        assertTrue(protocol.getServers().isEmpty());
        assertAbsent(failed, "/failed/echo");
    }

    @Test
    void executorPreparationFailureRollsBackBothRegistries() {
        Invoker<FailedService> failed =
                provider(FailedService.class, new FailedServiceImpl(), NetUtils.getAvailablePort());
        IllegalStateException failure = new IllegalStateException("server executor preparation");
        ExecutorRepository executors = mock(ExecutorRepository.class);
        when(executors.createExecutorIfAbsent(any(URL.class))).thenThrow(failure);
        try (MockedStatic<ExecutorRepository> repository = mockStatic(ExecutorRepository.class, CALLS_REAL_METHODS)) {
            repository.when(() -> ExecutorRepository.getInstance(application)).thenReturn(executors);
            assertSame(failure, assertThrows(IllegalStateException.class, () -> protocol.export(failed)));
        }
        assertAbsent(failed, "/failed/echo");
        assertTrue(protocol.getServers().isEmpty());
        verify(failed).destroy();
    }

    @Test
    void realBindFailureRemovesRoutesAndKeepsOtherServiceCallable() throws Exception {
        Invoker<ExistingService> existing =
                provider(ExistingService.class, new ExistingServiceImpl(), NetUtils.getAvailablePort());
        protocol.export(existing);
        try (ServerSocket occupied = new ServerSocket(0)) {
            Invoker<FailedService> failed =
                    provider(FailedService.class, new FailedServiceImpl(), occupied.getLocalPort());
            assertThrows(RuntimeException.class, () -> protocol.export(failed));
            assertAbsent(failed, "/failed/echo");
            assertEquals(1, protocol.getServers().size());
            assertExisting(existing);
        }
    }

    @Test
    void partialPathRegistrationRestoresOverwrittenExistingRoutes() {
        Invoker<ExistingService> existing =
                provider(ExistingService.class, new ExistingServiceImpl(), NetUtils.getAvailablePort());
        Exporter<ExistingService> exported = protocol.export(existing);
        Invoker<ExistingService> failed =
                provider(ExistingService.class, new ExistingServiceImpl(), NetUtils.getAvailablePort());
        IllegalStateException failure = new IllegalStateException("after grpc registration");
        doAnswer(call -> {
                    call.callRealMethod();
                    throw failure;
                })
                .when(paths)
                .register(failed);
        assertSame(failure, assertThrows(IllegalStateException.class, () -> protocol.export(failed)));
        assertSame(exported, protocol.getExporterMap().get(exportKey(existing.getUrl())));
        assertFalse(invokers().contains(failed));
        verify(failed).destroy();
        assertExisting(existing);
    }

    @Test
    void partialRestRegistrationAndCleanupFailuresPreserveOriginalException() {
        Invoker<ExistingService> existing =
                provider(ExistingService.class, new ExistingServiceImpl(), NetUtils.getAvailablePort());
        protocol.export(existing);
        Invoker<FailedService> failed = provider(
                FailedService.class, new FailedServiceImpl(), existing.getUrl().getPort());
        IllegalStateException failure = new IllegalStateException("after rest registration");
        IllegalStateException pathCleanup = new IllegalStateException("grpc cleanup");
        IllegalStateException restCleanup = new IllegalStateException("rest cleanup");
        IllegalStateException destroy = new IllegalStateException("destroy");
        doAnswer(call -> {
                    call.callRealMethod();
                    assertNotNull(rest.lookup(request("/failed/echo")));
                    assertUnknown(failed.getUrl().getServiceKey());
                    throw failure;
                })
                .when(rest)
                .register(failed);
        doAnswer(call -> {
                    call.callRealMethod();
                    throw pathCleanup;
                })
                .when(paths)
                .unregister(failed);
        doAnswer(call -> {
                    call.callRealMethod();
                    throw restCleanup;
                })
                .when(rest)
                .unregister(failed);
        doThrow(destroy).when(failed).destroy();
        assertSame(failure, assertThrows(IllegalStateException.class, () -> protocol.export(failed)));
        assertEquals(Arrays.asList(pathCleanup, restCleanup, destroy), Arrays.asList(failure.getSuppressed()));
        assertAbsent(failed, "/failed/echo");
        assertRejected(failed);
        assertExisting(existing);
    }

    @Test
    void lateBindFailureOnSharedSocketNeverClosesExistingListener() {
        Invoker<ExistingService> existing =
                provider(ExistingService.class, new ExistingServiceImpl(), NetUtils.getAvailablePort());
        protocol.export(existing);
        Invoker<FailedService> failed = provider(
                FailedService.class, new FailedServiceImpl(), existing.getUrl().getPort());
        IllegalStateException failure = new IllegalStateException("http3 bind");
        try (MockedStatic<Http3Exchanger> http3 = mockStatic(Http3Exchanger.class, CALLS_REAL_METHODS)) {
            http3.when(() -> Http3Exchanger.bind(failed.getUrl())).thenAnswer(call -> {
                assertUnknown(failed.getUrl().getServiceKey());
                throw failure;
            });
            assertSame(failure, assertThrows(IllegalStateException.class, () -> protocol.export(failed)));
        }
        assertAbsent(failed, "/failed/echo");
        assertRejected(failed);
        assertEquals(1, protocol.getServers().size());
        assertExisting(existing);
    }

    @Test
    void lateBindFailureLeavesOnlyAnEmptyListenerUntilProtocolDestruction() {
        Invoker<FailedService> failed =
                provider(FailedService.class, new FailedServiceImpl(), NetUtils.getAvailablePort());
        IllegalStateException failure = new IllegalStateException("http3 bind after tcp bind");
        try (MockedStatic<Http3Exchanger> http3 = mockStatic(Http3Exchanger.class, CALLS_REAL_METHODS)) {
            http3.when(() -> Http3Exchanger.bind(failed.getUrl())).thenThrow(failure);
            assertSame(failure, assertThrows(IllegalStateException.class, () -> protocol.export(failed)));
        }
        assertAbsent(failed, "/failed/echo");
        assertEquals(1, protocol.getServers().size());
        assertTrue(NetUtils.isPortInUsed(failed.getUrl().getPort()));
        assertRejected(failed);
    }

    @Test
    void partialHealthPublicationIsRolledBackAfterBinding() {
        Invoker<FailedService> failed =
                provider(FailedService.class, new FailedServiceImpl(), NetUtils.getAvailablePort());
        URL grouped = failed.getUrl().addParameter("group", "failed");
        when(failed.getUrl()).thenReturn(grouped);
        IllegalStateException failure = new IllegalStateException("health publication");
        doAnswer(call -> {
                    call.callRealMethod();
                    throw failure;
                })
                .when(health)
                .setStatus(grouped.getServiceInterface(), ServingStatus.SERVING);
        assertSame(failure, assertThrows(IllegalStateException.class, () -> protocol.export(failed)));
        assertAbsent(failed, "/failed/echo");
        assertUnknown(failed.getUrl().getServiceInterface());
    }

    @Test
    void successfulDuplicateExportAndRepeatedUnexportAreIdempotent() {
        Invoker<ExistingService> existing =
                provider(ExistingService.class, new ExistingServiceImpl(), NetUtils.getAvailablePort());
        Exporter<ExistingService> exported = protocol.export(existing);
        assertSame(exported, protocol.export(existing));
        Invoker<ExistingService> duplicate = provider(
                ExistingService.class,
                new ExistingServiceImpl(),
                existing.getUrl().getPort());
        assertSame(exported, protocol.export(duplicate));
        verify(paths, times(1)).register(existing);
        verify(paths, never()).register(duplicate);
        assertExisting(existing);
        exported.unexport();
        exported.unexport();
        verify(existing, times(1)).destroy();
        assertNull(paths.resolve(existing.getUrl().getPath(), null, null));
        assertNull(rest.lookup(request("/existing/echo")));
        assertTrue(protocol.getExporters().isEmpty());
        assertFalse(invokers().contains(existing));
        assertEquals(ServingStatus.NOT_SERVING, status(existing.getUrl().getServiceKey()));
    }

    @Test
    void unexportOnlyRemovesItsServiceOnASharedListener() {
        Invoker<ExistingService> existing =
                provider(ExistingService.class, new ExistingServiceImpl(), NetUtils.getAvailablePort());
        protocol.export(existing);
        Invoker<FailedService> other = provider(
                FailedService.class, new FailedServiceImpl(), existing.getUrl().getPort());
        Exporter<FailedService> exported = protocol.export(other);
        assertEquals(ServingStatus.SERVING, status(other.getUrl().getServiceKey()));
        exported.unexport();
        assertEquals(1, protocol.getServers().size());
        assertNull(paths.resolve(other.getUrl().getPath(), null, null));
        assertNull(rest.lookup(request("/failed/echo")));
        assertEquals(ServingStatus.NOT_SERVING, status(other.getUrl().getServiceKey()));
        assertRejected(other);
        assertExisting(existing);
    }

    @Test
    void destroyFailureOnUnexportCannotLeaveRegistriesOrHealthServing() {
        Invoker<ExistingService> existing =
                provider(ExistingService.class, new ExistingServiceImpl(), NetUtils.getAvailablePort());
        Exporter<ExistingService> exported = protocol.export(existing);
        IllegalStateException failure = new IllegalStateException("destroy");
        doThrow(failure).when(existing).destroy();
        assertSame(failure, assertThrows(IllegalStateException.class, exported::unexport));
        assertTrue(protocol.getExporters().isEmpty());
        assertFalse(invokers().contains(existing));
        assertNull(paths.resolve(existing.getUrl().getPath(), null, null));
        assertNull(rest.lookup(request("/existing/echo")));
        assertEquals(ServingStatus.NOT_SERVING, status(existing.getUrl().getServiceKey()));
        exported.unexport();
        verify(existing, times(1)).destroy();
    }

    @Test
    void oldExporterCleanupCannotRemoveReplacementIdentityOrItsHealth() {
        Invoker<ExistingService> existing =
                provider(ExistingService.class, new ExistingServiceImpl(), NetUtils.getAvailablePort());
        Exporter<ExistingService> old = protocol.export(existing);
        Invoker<ExistingService> replacement = provider(
                ExistingService.class,
                new ExistingServiceImpl(),
                existing.getUrl().getPort());
        Exporter<ExistingService> next = mock(Exporter.class);
        when(next.getInvoker()).thenReturn(replacement);
        protocol.getExporterMap().put(exportKey(existing.getUrl()), next);
        paths.register(replacement);
        doAnswer(call -> {
                    call.callRealMethod();
                    throw new IllegalStateException("old grpc cleanup");
                })
                .when(paths)
                .unregister(existing);
        assertThrows(IllegalStateException.class, old::unexport);
        assertSame(next, protocol.getExporterMap().get(exportKey(existing.getUrl())));
        assertSame(replacement, paths.resolve(existing.getUrl().getPath(), null, null));
        assertEquals(ServingStatus.SERVING, status(existing.getUrl().getServiceKey()));
        assertNull(rest.lookup(request("/existing/echo")));
        assertFalse(invokers().contains(existing));
        verify(existing).destroy();
    }

    private <T> Invoker<T> provider(Class<T> type, T implementation, int port) {
        URL url = URL.valueOf("tri://127.0.0.1:" + port + "/" + type.getName())
                .addParameter("timeout", "3000")
                .addParameter("retries", "0")
                .setScopeModel(application.getDefaultModule());
        ModuleServiceRepository repository = application.getDefaultModule().getServiceRepository();
        ServiceDescriptor descriptor = repository.registerService(type);
        ProviderModel provider = new ProviderModel(
                url.getServiceKey(), implementation, descriptor, new ServiceMetadata(), type.getClassLoader());
        repository.registerProvider(provider);
        return spy(proxy.getInvoker(implementation, type, url.setServiceModel(provider)));
    }

    private <T> T client(Class<T> type, URL providerUrl) {
        ServiceDescriptor descriptor =
                application.getDefaultModule().getServiceRepository().registerService(type);
        ConsumerModel consumer = new ConsumerModel(providerUrl.getServiceKey(), null, descriptor, null, null, null);
        return proxy.getProxy(protocol.refer(type, providerUrl.setServiceModel(consumer)));
    }

    private void assertExisting(Invoker<ExistingService> existing) {
        assertSame(existing, paths.resolve(existing.getUrl().getPath(), null, null));
        assertSame(existing, rest.lookup(request("/existing/echo")).getInvoker());
        assertEquals(ServingStatus.SERVING, status(existing.getUrl().getServiceKey()));
        assertEquals("alive", client(ExistingService.class, existing.getUrl()).echo("alive"));
    }

    private void assertRejected(Invoker<FailedService> failed) {
        FailedService client = client(FailedService.class, failed.getUrl());
        assertThrows(RpcException.class, () -> client.echo("must not dispatch"));
        FailedServiceImpl implementation =
                (FailedServiceImpl) failed.getUrl().getServiceModel().getProxyObject();
        assertEquals(0, implementation.calls.get());
    }

    private void assertAbsent(Invoker<?> failed, String restPath) {
        assertNull(protocol.getExporterMap().get(exportKey(failed.getUrl())));
        assertFalse(invokers().contains(failed));
        assertNull(paths.resolve(
                failed.getUrl().getPath(),
                failed.getUrl().getGroup(),
                failed.getUrl().getVersion()));
        assertNull(rest.lookup(request(restPath)));
        assertUnknown(failed.getUrl().getServiceKey());
    }

    private String exportKey(URL url) {
        return ProtocolUtils.serviceKey(
                url.getParameter("bind.port", url.getPort()), url.getPath(), url.getVersion(), url.getGroup());
    }

    private ServingStatus status(String service) {
        return health.getHealthService()
                .check(HealthCheckRequest.newBuilder().setService(service).build())
                .getStatus();
    }

    private void assertUnknown(String service) {
        assertThrows(RpcException.class, () -> status(service));
    }

    @SuppressWarnings("unchecked")
    private Set<Invoker<?>> invokers() {
        return (Set<Invoker<?>>) ReflectionTestUtils.getField(protocol, "invokers");
    }

    private DefaultHttpRequest request(String path) {
        return new DefaultHttpRequest(new Http1RequestMetadata(HttpHeaders.create(), "GET", path), null);
    }

    @Mapping("/existing")
    public interface ExistingService {
        @Mapping("/echo")
        String echo(String value);
    }

    public static class ExistingServiceImpl implements ExistingService {
        @Override
        public String echo(String value) {
            return value;
        }
    }

    @Mapping("/failed")
    public interface FailedService {
        @Mapping("/echo")
        String echo(String value);
    }

    public static class FailedServiceImpl implements FailedService {
        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public String echo(String value) {
            calls.incrementAndGet();
            throw new AssertionError("failed export must never be dispatched");
        }
    }
}

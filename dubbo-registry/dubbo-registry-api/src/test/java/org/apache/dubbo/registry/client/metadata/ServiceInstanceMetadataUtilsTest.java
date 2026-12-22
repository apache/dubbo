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
package org.apache.dubbo.registry.client.metadata;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.metadata.ServiceNameMapping;
import org.apache.dubbo.registry.client.AbstractServiceDiscovery;
import org.apache.dubbo.registry.client.ServiceDiscovery;
import org.apache.dubbo.registry.client.ServiceDiscoveryRegistry;
import org.apache.dubbo.registry.client.ServiceInstance;
import org.apache.dubbo.registry.support.RegistryManager;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ServiceInstanceMetadataUtilsTest {

    private FrameworkModel frameworkModel;
    private ApplicationModel applicationModel;
    private RegistryManager registryManager;
    private ServiceNameMapping mapping;

    @BeforeEach
    void setUp() {
        frameworkModel = new FrameworkModel();
        applicationModel = frameworkModel.newApplication();
        ApplicationConfig appConfig = new ApplicationConfig("metadata-utils-test");
        appConfig.setEnableFileCache(false);
        applicationModel.getApplicationConfigManager().setApplication(appConfig);
        registryManager = applicationModel.getBeanFactory().getBean(RegistryManager.class);
        mapping = ServiceNameMapping.getDefaultExtension(applicationModel);
    }

    @AfterEach
    void tearDown() {
        frameworkModel.destroy();
    }

    private void putOrdered(ServiceDiscovery first, ServiceDiscovery second) {
        ServiceDiscoveryRegistry regFirst = new ServiceDiscoveryRegistry(first.getUrl(), first, mapping) {};
        ServiceDiscoveryRegistry regSecond = new ServiceDiscoveryRegistry(second.getUrl(), second, mapping) {};
        for (int i = 0; i < 64; i++) {
            registryManager.clearRegistryNotDestroy();
            registryManager.putRegistry("first-" + i, regFirst);
            registryManager.putRegistry("second-" + i, regSecond);
            List<ServiceDiscovery> list = registryManager.getServiceDiscoveries();
            if (list.size() == 2 && list.get(0) == first && list.get(1) == second) {
                return;
            }
        }
        throw new IllegalStateException("Failed to place target ServiceDiscovery instances in deterministic order");
    }

    @Test
    void testRegisterMetadataAndInstanceIsolatesUncheckedRegistryFailure() {
        AtomicInteger badCalls = new AtomicInteger();
        AtomicInteger goodRegisterCalls = new AtomicInteger();

        URL badUrl = URL.valueOf(
                        "service-discovery-registry://127.0.0.1:28848/RegistryService?registry=nacos&check=false")
                .setScopeModel(applicationModel);
        URL goodUrl = URL.valueOf(
                        "service-discovery-registry://127.0.0.1:18848/RegistryService?registry=nacos&check=false")
                .setScopeModel(applicationModel);

        ServiceDiscovery badSd = new StubServiceDiscovery(applicationModel, badUrl) {
            @Override
            public synchronized void register() {
                badCalls.incrementAndGet();
                throw new RuntimeException("bad registry down");
            }
        };
        ServiceDiscovery goodSd = new StubServiceDiscovery(applicationModel, goodUrl) {
            @Override
            public synchronized void register() {
                goodRegisterCalls.incrementAndGet();
            }
        };

        putOrdered(badSd, goodSd);

        ServiceInstanceMetadataUtils.registerMetadataAndInstance(applicationModel);

        assertEquals(1, badCalls.get());
        assertEquals(1, goodRegisterCalls.get());
    }

    @Test
    void testRefreshMetadataAndInstanceIsolatesUncheckedRegistryFailure() {
        AtomicInteger badCalls = new AtomicInteger();
        AtomicInteger goodUpdateCalls = new AtomicInteger();

        URL badUrl = URL.valueOf(
                        "service-discovery-registry://127.0.0.1:28848/RegistryService?registry=nacos&check=false")
                .setScopeModel(applicationModel);
        URL goodUrl = URL.valueOf(
                        "service-discovery-registry://127.0.0.1:18848/RegistryService?registry=nacos&check=false")
                .setScopeModel(applicationModel);

        ServiceDiscovery badSd = new StubServiceDiscovery(applicationModel, badUrl) {
            @Override
            public synchronized void update() {
                badCalls.incrementAndGet();
                throw new RuntimeException("bad registry down");
            }
        };
        ServiceDiscovery goodSd = new StubServiceDiscovery(applicationModel, goodUrl) {
            @Override
            public synchronized void update() {
                goodUpdateCalls.incrementAndGet();
            }
        };

        putOrdered(badSd, goodSd);

        ServiceInstanceMetadataUtils.refreshMetadataAndInstance(applicationModel);

        assertEquals(1, badCalls.get());
        assertEquals(1, goodUpdateCalls.get());
    }

    @Test
    void testRegisterAndRefreshPropagateCheckedRegistryFailureWithoutStarvingHealthyRegistry() {
        AtomicInteger goodRegisterCalls = new AtomicInteger();
        AtomicInteger goodUpdateCalls = new AtomicInteger();
        RuntimeException registerFailure = new RuntimeException("checked register failed");
        RuntimeException refreshFailure = new RuntimeException("checked refresh failed");

        URL badUrl = URL.valueOf(
                        "service-discovery-registry://127.0.0.1:28848/RegistryService?registry=nacos&check=true")
                .setScopeModel(applicationModel);
        URL goodUrl = URL.valueOf(
                        "service-discovery-registry://127.0.0.1:18848/RegistryService?registry=nacos&check=false")
                .setScopeModel(applicationModel);

        ServiceDiscovery badSd = new StubServiceDiscovery(applicationModel, badUrl) {
            @Override
            public synchronized void register() {
                throw registerFailure;
            }

            @Override
            public synchronized void update() {
                throw refreshFailure;
            }
        };
        ServiceDiscovery goodSd = new StubServiceDiscovery(applicationModel, goodUrl) {
            @Override
            public synchronized void register() {
                goodRegisterCalls.incrementAndGet();
            }

            @Override
            public synchronized void update() {
                goodUpdateCalls.incrementAndGet();
            }
        };

        putOrdered(badSd, goodSd);

        RuntimeException actualReg = assertThrows(
                RuntimeException.class,
                () -> ServiceInstanceMetadataUtils.registerMetadataAndInstance(applicationModel));
        assertSame(registerFailure, actualReg);
        assertEquals(1, goodRegisterCalls.get());

        RuntimeException actualRefresh = assertThrows(
                RuntimeException.class,
                () -> ServiceInstanceMetadataUtils.refreshMetadataAndInstance(applicationModel));
        assertSame(refreshFailure, actualRefresh);
        assertEquals(1, goodUpdateCalls.get());
    }

    @Test
    void testCheckTrueRespectedWhenRegistryPortIsZero() {
        RuntimeException failure = new RuntimeException("port-zero checked registry failed");
        URL portZeroCheckedUrl = URL.valueOf(
                        "service-discovery-registry://nacos-headless/RegistryService?registry=nacos&check=true")
                .setScopeModel(applicationModel);
        assertEquals(0, portZeroCheckedUrl.getPort());

        ServiceDiscovery badSd = new StubServiceDiscovery(applicationModel, portZeroCheckedUrl) {
            @Override
            public synchronized void register() {
                throw failure;
            }

            @Override
            public synchronized void update() {
                throw failure;
            }
        };

        registryManager.putRegistry("port-zero", new ServiceDiscoveryRegistry(portZeroCheckedUrl, badSd, mapping) {});

        assertSame(
                failure,
                assertThrows(
                        RuntimeException.class,
                        () -> ServiceInstanceMetadataUtils.registerMetadataAndInstance(applicationModel)));
        assertSame(
                failure,
                assertThrows(
                        RuntimeException.class,
                        () -> ServiceInstanceMetadataUtils.refreshMetadataAndInstance(applicationModel)));
    }

    @Test
    void testRegisterContinuesAfterSameExceptionIsThrownTwice() {
        assertSharedFailureDoesNotStopIteration(
                () -> ServiceInstanceMetadataUtils.registerMetadataAndInstance(applicationModel));
    }

    @Test
    void testRefreshContinuesAfterSameExceptionIsThrownTwice() {
        assertSharedFailureDoesNotStopIteration(
                () -> ServiceInstanceMetadataUtils.refreshMetadataAndInstance(applicationModel));
    }

    private void assertSharedFailureDoesNotStopIteration(Runnable operation) {
        RuntimeException sharedFailure = new RuntimeException("shared registry failure");
        AtomicInteger calls = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            URL url = URL.valueOf("service-discovery-registry://127.0.0.1:" + (18848 + i)
                            + "/RegistryService?registry=nacos&check=true")
                    .setScopeModel(applicationModel);
            ServiceDiscovery discovery = new StubServiceDiscovery(applicationModel, url) {
                @Override
                public void register() {
                    if (calls.incrementAndGet() <= 2) {
                        throw sharedFailure;
                    }
                }

                @Override
                public void update() {
                    register();
                }
            };
            registryManager.putRegistry("registry-" + i, new ServiceDiscoveryRegistry(url, discovery, mapping) {});
        }

        assertSame(sharedFailure, assertThrows(RuntimeException.class, operation::run));
        assertEquals(3, calls.get());
        assertEquals(0, sharedFailure.getSuppressed().length);
    }

    @Test
    void testMultipleCheckedRegistryFailuresAddSuppressed() {
        RuntimeException firstFailure = new RuntimeException("first checked failure");
        RuntimeException secondFailure = new RuntimeException("second checked failure");

        URL url1 = URL.valueOf("service-discovery-registry://127.0.0.1:28848/RegistryService?registry=nacos&check=true")
                .setScopeModel(applicationModel);
        URL url2 = URL.valueOf("service-discovery-registry://127.0.0.1:18848/RegistryService?registry=nacos&check=true")
                .setScopeModel(applicationModel);

        ServiceDiscovery sd1 = new StubServiceDiscovery(applicationModel, url1) {
            @Override
            public synchronized void register() {
                throw firstFailure;
            }

            @Override
            public synchronized void update() {
                throw firstFailure;
            }
        };
        ServiceDiscovery sd2 = new StubServiceDiscovery(applicationModel, url2) {
            @Override
            public synchronized void register() {
                throw secondFailure;
            }

            @Override
            public synchronized void update() {
                throw secondFailure;
            }
        };

        putOrdered(sd1, sd2);

        RuntimeException regEx = assertThrows(
                RuntimeException.class,
                () -> ServiceInstanceMetadataUtils.registerMetadataAndInstance(applicationModel));
        assertSame(firstFailure, regEx);
        assertEquals(1, regEx.getSuppressed().length);
        assertSame(secondFailure, regEx.getSuppressed()[0]);

        RuntimeException firstRefresh = new RuntimeException("first refresh failure");
        RuntimeException secondRefresh = new RuntimeException("second refresh failure");
        ServiceDiscovery sd3 = new StubServiceDiscovery(applicationModel, url1) {
            @Override
            public synchronized void update() {
                throw firstRefresh;
            }
        };
        ServiceDiscovery sd4 = new StubServiceDiscovery(applicationModel, url2) {
            @Override
            public synchronized void update() {
                throw secondRefresh;
            }
        };
        putOrdered(sd3, sd4);

        RuntimeException refreshEx = assertThrows(
                RuntimeException.class,
                () -> ServiceInstanceMetadataUtils.refreshMetadataAndInstance(applicationModel));
        assertSame(firstRefresh, refreshEx);
        assertEquals(1, refreshEx.getSuppressed().length);
        assertSame(secondRefresh, refreshEx.getSuppressed()[0]);
    }

    private static class StubServiceDiscovery extends AbstractServiceDiscovery {
        StubServiceDiscovery(ApplicationModel applicationModel, URL registryURL) {
            super(applicationModel, registryURL);
        }

        @Override
        protected void doRegister(ServiceInstance serviceInstance) {}

        @Override
        protected void doUnregister(ServiceInstance serviceInstance) {}

        @Override
        protected void doDestroy() {}

        @Override
        public Set<String> getServices() {
            return Collections.emptySet();
        }

        @Override
        public List<ServiceInstance> getInstances(String serviceName) {
            return Collections.emptyList();
        }
    }
}

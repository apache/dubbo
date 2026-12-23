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
import org.apache.dubbo.registry.client.metadata.ServiceInstanceMetadataUtils;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.registry.client.metadata.ServiceInstanceMetadataUtils.EXPORTED_SERVICES_REVISION_PROPERTY_NAME;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AbstractServiceDiscoveryTest {

    private FrameworkModel frameworkModel;
    private ApplicationModel applicationModel;
    private URL registryUrl;

    @BeforeEach
    void setUp() {
        frameworkModel = new FrameworkModel();
        applicationModel = frameworkModel.newApplication();
        ApplicationConfig appConfig = new ApplicationConfig("abstract-sd-test");
        appConfig.setEnableFileCache(false);
        applicationModel.getApplicationConfigManager().setApplication(appConfig);
        registryUrl = URL.valueOf("service-discovery-registry://127.0.0.1:28848/RegistryService?check=false")
                .setScopeModel(applicationModel);
    }

    @AfterEach
    void tearDown() {
        frameworkModel.destroy();
    }

    private URL serviceUrl(String iface) {
        return URL.valueOf("dubbo://127.0.0.1:20880/" + iface + "?interface=" + iface + "&protocol=dubbo")
                .setScopeModel(applicationModel.getDefaultModule());
    }

    @Test
    void testRegisterRetryAfterFailureDoesNotSkipRevisionCalculation() {
        AtomicBoolean failRegister = new AtomicBoolean(true);
        AtomicInteger registerCalls = new AtomicInteger();

        TestServiceDiscovery sd = new TestServiceDiscovery(applicationModel, registryUrl) {
            @Override
            protected void doRegister(ServiceInstance serviceInstance) {
                registerCalls.incrementAndGet();
                if (failRegister.get()) {
                    throw new RuntimeException("transient register failure");
                }
            }
        };

        sd.register(serviceUrl("com.example.Echo1"));
        String expectedRev = sd.getLocalMetadata().calRevision();

        assertThrows(RuntimeException.class, sd::register);
        assertEquals(1, registerCalls.get());
        assertNull(sd.getLocalInstance());
        assertEquals(expectedRev, sd.getLocalMetadata().getRevision());

        // Recovery via update() must recalculate and re-register despite metadataInfo.revision already being set.
        failRegister.set(false);
        sd.update();
        assertEquals(2, registerCalls.get());
        assertNotNull(sd.getLocalInstance());
        assertEquals(expectedRev, sd.getLocalInstance().getMetadata(EXPORTED_SERVICES_REVISION_PROPERTY_NAME));

        // Direct register() retry after failure must also work.
        failRegister.set(true);
        TestServiceDiscovery sd2 = new TestServiceDiscovery(applicationModel, registryUrl) {
            @Override
            protected void doRegister(ServiceInstance serviceInstance) {
                if (failRegister.get()) {
                    throw new RuntimeException("transient register failure");
                }
            }
        };
        sd2.register(serviceUrl("com.example.Echo1"));
        assertThrows(RuntimeException.class, sd2::register);
        assertNull(sd2.getLocalInstance());
        failRegister.set(false);
        sd2.register();
        assertNotNull(sd2.getLocalInstance());
        assertEquals(expectedRev, sd2.getLocalInstance().getMetadata(EXPORTED_SERVICES_REVISION_PROPERTY_NAME));
    }

    @Test
    void testUpdateRetryAfterDoUpdateFailureDoesNotSkipRevisionCalculation() {
        AtomicBoolean failUpdate = new AtomicBoolean(true);
        AtomicInteger updateCalls = new AtomicInteger();

        TestServiceDiscovery sd = new TestServiceDiscovery(applicationModel, registryUrl) {
            @Override
            protected void doUpdate(ServiceInstance oldServiceInstance, ServiceInstance newServiceInstance) {
                updateCalls.incrementAndGet();
                if (failUpdate.get()) {
                    throw new RuntimeException("transient update failure");
                }
                this.serviceInstance = newServiceInstance;
            }
        };

        sd.register(serviceUrl("com.example.Echo1"));
        sd.register();
        String rev1 = sd.getLocalInstance().getMetadata(EXPORTED_SERVICES_REVISION_PROPERTY_NAME);

        sd.register(serviceUrl("com.example.Echo2"));
        String rev2 = sd.getLocalMetadata().calRevision();
        assertNotEquals(rev1, rev2);

        assertThrows(RuntimeException.class, sd::update);
        assertEquals(1, updateCalls.get());
        assertEquals(rev1, sd.getLocalInstance().getMetadata(EXPORTED_SERVICES_REVISION_PROPERTY_NAME));
        assertEquals(rev2, sd.getLocalMetadata().getRevision());

        failUpdate.set(false);
        sd.update();
        assertEquals(2, updateCalls.get());
        assertEquals(rev2, sd.getLocalInstance().getMetadata(EXPORTED_SERVICES_REVISION_PROPERTY_NAME));
    }

    @Test
    void testDefaultDoUpdateResetsInstanceWhenReRegisterFails() {
        AtomicBoolean failRegister = new AtomicBoolean(false);
        AtomicInteger registerCalls = new AtomicInteger();
        AtomicInteger unregisterCalls = new AtomicInteger();

        TestServiceDiscovery sd = new TestServiceDiscovery(applicationModel, registryUrl) {
            @Override
            protected void doRegister(ServiceInstance serviceInstance) {
                registerCalls.incrementAndGet();
                if (failRegister.get()) {
                    throw new RuntimeException("re-register failed");
                }
            }

            @Override
            protected void doUnregister(ServiceInstance serviceInstance) {
                unregisterCalls.incrementAndGet();
            }
        };

        sd.register(serviceUrl("com.example.Echo1"));
        sd.register();
        assertEquals(1, registerCalls.get());

        sd.register(serviceUrl("com.example.Echo2"));
        String rev2 = sd.getLocalMetadata().calRevision();
        failRegister.set(true);

        assertThrows(RuntimeException.class, sd::update);
        assertEquals(1, unregisterCalls.get());
        assertEquals(2, registerCalls.get());
        assertNull(sd.getLocalInstance());

        failRegister.set(false);
        sd.update();
        assertEquals(3, registerCalls.get());
        assertNotNull(sd.getLocalInstance());
        assertEquals(rev2, sd.getLocalInstance().getMetadata(EXPORTED_SERVICES_REVISION_PROPERTY_NAME));
    }

    @Test
    void testUpdateSkipsWhenRevisionUnchanged() {
        AtomicInteger updateCalls = new AtomicInteger();
        TestServiceDiscovery sd = new TestServiceDiscovery(applicationModel, registryUrl) {
            @Override
            protected void doUpdate(ServiceInstance oldServiceInstance, ServiceInstance newServiceInstance) {
                updateCalls.incrementAndGet();
                super.doUpdate(oldServiceInstance, newServiceInstance);
            }
        };

        sd.register(serviceUrl("com.example.Echo1"));
        sd.register();
        sd.update();
        sd.update();

        assertEquals(0, updateCalls.get());
    }

    private static class TestServiceDiscovery extends AbstractServiceDiscovery {
        TestServiceDiscovery(ApplicationModel applicationModel, URL registryURL) {
            super(applicationModel, registryURL);
        }

        @Override
        protected ServiceInstance createServiceInstance(MetadataInfo metadataInfo) {
            DefaultServiceInstance instance =
                    new DefaultServiceInstance(serviceName, "127.0.0.1", 20880, applicationModel);
            instance.setServiceMetadata(metadataInfo);
            ServiceInstanceMetadataUtils.setMetadataStorageType(instance, metadataType);
            return instance;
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

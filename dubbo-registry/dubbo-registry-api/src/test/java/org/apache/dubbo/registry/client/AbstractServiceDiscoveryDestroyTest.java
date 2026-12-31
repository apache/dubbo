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
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AbstractServiceDiscoveryDestroyTest {

    @Test
    void destroyWaitsForInFlightRegister() throws Exception {
        ApplicationModel applicationModel = FrameworkModel.defaultModel().newApplication();
        applicationModel.getApplicationConfigManager().setApplication(new ApplicationConfig("Test"));
        BlockingServiceDiscovery discovery =
                new BlockingServiceDiscovery(applicationModel, URL.valueOf("mock://127.0.0.1:12345"));
        discovery.register(URL.valueOf("mock://127.0.0.1:12345")
                .setServiceInterface("org.apache.dubbo.registry.service.DemoService"));

        AtomicReference<Throwable> registerError = new AtomicReference<>();
        Thread registerThread = new Thread(() -> {
            try {
                discovery.register();
            } catch (Throwable t) {
                registerError.set(t);
            }
        });
        registerThread.start();
        assertTrue(discovery.registerEntered.await(10, TimeUnit.SECONDS), "register did not reach doRegister");

        AtomicReference<Throwable> destroyError = new AtomicReference<>();
        Thread destroyThread = new Thread(() -> {
            try {
                discovery.destroy();
            } catch (Throwable t) {
                destroyError.set(t);
            }
        });
        destroyThread.start();

        // Destroy must not tear the discovery down (and close the registry client)
        // while a registration is still in flight: the registration would complete
        // afterwards, leaving the instance registered after shutdown, and
        // unregister() would then refuse to clean it up because isDestroy is set.
        Thread.sleep(300);
        assertFalse(discovery.events.contains("destroy"), "destroy ran while register was in flight");
        assertTrue(destroyThread.isAlive(), "destroy returned while register was in flight");

        discovery.releaseRegister.countDown();
        registerThread.join(TimeUnit.SECONDS.toMillis(10));
        destroyThread.join(TimeUnit.SECONDS.toMillis(10));
        assertFalse(registerThread.isAlive());
        assertFalse(destroyThread.isAlive());
        assertNull(registerError.get());
        assertNull(destroyError.get());
        assertEquals(Arrays.asList("register", "destroy"), discovery.events);
        assertTrue(discovery.isDestroy());

        applicationModel.destroy();
    }

    @Test
    void destroyIsIdempotent() throws Exception {
        ApplicationModel applicationModel = FrameworkModel.defaultModel().newApplication();
        applicationModel.getApplicationConfigManager().setApplication(new ApplicationConfig("Test"));
        BlockingServiceDiscovery discovery =
                new BlockingServiceDiscovery(applicationModel, URL.valueOf("mock://127.0.0.1:12345"));

        discovery.destroy();
        discovery.destroy();

        assertEquals(1, discovery.destroyCount.get(), "doDestroy must run only once");
        applicationModel.destroy();
    }

    private static class BlockingServiceDiscovery extends AbstractServiceDiscovery {
        private final CountDownLatch registerEntered = new CountDownLatch(1);
        private final CountDownLatch releaseRegister = new CountDownLatch(1);
        private final List<String> events = new CopyOnWriteArrayList<>();
        private final AtomicInteger destroyCount = new AtomicInteger();

        BlockingServiceDiscovery(ApplicationModel applicationModel, URL registryURL) {
            super(applicationModel, registryURL);
        }

        @Override
        public void doRegister(ServiceInstance serviceInstance) {
            registerEntered.countDown();
            try {
                if (!releaseRegister.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting to finish register");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            events.add("register");
        }

        @Override
        public void doUnregister(ServiceInstance serviceInstance) {}

        @Override
        public void doDestroy() {
            destroyCount.incrementAndGet();
            events.add("destroy");
        }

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

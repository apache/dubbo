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
package org.apache.dubbo.rpc.model;

import org.apache.dubbo.common.beans.factory.ScopeBeanFactory;
import org.apache.dubbo.common.config.ConfigurationCache;
import org.apache.dubbo.common.config.Environment;
import org.apache.dubbo.common.deploy.ApplicationDeployer;
import org.apache.dubbo.common.extension.ExtensionScope;
import org.apache.dubbo.common.lang.ShutdownHookCallbacks;
import org.apache.dubbo.common.status.reporter.FrameworkStatusReportService;
import org.apache.dubbo.common.utils.StringUtils;
import org.apache.dubbo.config.context.ConfigManager;
import org.apache.dubbo.rpc.support.MockScopeModelDestroyListener;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * {@link ApplicationModel}
 */
class ApplicationModelTest {

    @Test
    void testInitialize() {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();

        Assertions.assertEquals(applicationModel.getParent(), frameworkModel);
        Assertions.assertEquals(applicationModel.getScope(), ExtensionScope.APPLICATION);
        Assertions.assertEquals(applicationModel.getFrameworkModel(), frameworkModel);
        Assertions.assertFalse(applicationModel.isInternal());
        Assertions.assertTrue(frameworkModel.getApplicationModels().contains(applicationModel));
        Assertions.assertNotNull(applicationModel.getInternalId());

        Assertions.assertNotNull(applicationModel.getExtensionDirector());
        Assertions.assertNotNull(applicationModel.getBeanFactory());
        Assertions.assertTrue(applicationModel.getClassLoaders().contains(ScopeModel.class.getClassLoader()));

        Assertions.assertNotNull(applicationModel.getInternalModule());
        Assertions.assertNotNull(applicationModel.getApplicationServiceRepository());

        ScopeBeanFactory applicationModelBeanFactory = applicationModel.getBeanFactory();
        Assertions.assertNotNull(applicationModelBeanFactory.getBean(ShutdownHookCallbacks.class));
        Assertions.assertNotNull(applicationModelBeanFactory.getBean(FrameworkStatusReportService.class));
        Assertions.assertNotNull(applicationModelBeanFactory.getBean(ConfigurationCache.class));

        frameworkModel.destroy();
    }

    @Test
    void testDefaultApplication() {
        ApplicationModel applicationModel = ApplicationModel.defaultModel();
        FrameworkModel frameworkModel = applicationModel.getFrameworkModel();

        Assertions.assertFalse(applicationModel.isInternal());
        Assertions.assertEquals(frameworkModel.defaultApplication(), applicationModel);
        Assertions.assertTrue(frameworkModel.getApplicationModels().contains(applicationModel));

        String desc = applicationModel.getDesc();
        Assertions.assertEquals(desc, "Dubbo Application[" + applicationModel.getInternalId() + "](unknown)");

        frameworkModel.destroy();
    }

    @Test
    void testModule() {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();

        ModuleModel defaultModule = applicationModel.getDefaultModule();
        ModuleModel internalModule = applicationModel.getInternalModule();

        Assertions.assertTrue(applicationModel.getModuleModels().contains(defaultModule));
        Assertions.assertTrue(applicationModel.getModuleModels().contains(internalModule));
        Assertions.assertTrue(applicationModel.getPubModuleModels().contains(defaultModule));
        Assertions.assertFalse(applicationModel.getPubModuleModels().contains(internalModule));

        applicationModel.removeModule(defaultModule);
        Assertions.assertFalse(applicationModel.getModuleModels().contains(defaultModule));
        Assertions.assertFalse(applicationModel.getPubModuleModels().contains(defaultModule));

        frameworkModel.destroy();
    }

    @Test
    void testOfNullable() {
        ApplicationModel applicationModel = ApplicationModel.ofNullable(null);
        Assertions.assertEquals(ApplicationModel.defaultModel(), applicationModel);
        applicationModel.getFrameworkModel().destroy();

        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel1 = frameworkModel.newApplication();
        ApplicationModel applicationModel2 = ApplicationModel.ofNullable(applicationModel1);
        Assertions.assertEquals(applicationModel1, applicationModel2);
        frameworkModel.destroy();
    }

    @Test
    void testDestroy() {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();

        applicationModel.getDefaultModule();
        applicationModel.newModule();

        MockScopeModelDestroyListener destroyListener = new MockScopeModelDestroyListener();
        applicationModel.addDestroyListener(destroyListener);
        applicationModel.destroy();

        Assertions.assertFalse(frameworkModel.getApplicationModels().contains(applicationModel));
        Assertions.assertTrue(applicationModel.getModuleModels().isEmpty());
        Assertions.assertTrue(destroyListener.isDestroyed());
        Assertions.assertEquals(destroyListener.getScopeModel(), applicationModel);
        Assertions.assertNull(applicationModel.getApplicationServiceRepository());
        Assertions.assertTrue(applicationModel.isDestroyed());
        // trigger frameworkModel.tryDestroy()
        Assertions.assertTrue(frameworkModel.isDestroyed());

        try {
            applicationModel.getDefaultModule();
            Assertions.fail("Cannot create new module after application model destroyed");
        } catch (Exception e) {
            Assertions.assertEquals("ApplicationModel is destroyed", e.getMessage(), StringUtils.toString(e));
        }

        try {
            applicationModel.newModule();
            Assertions.fail("Cannot create new module after application model destroyed");
        } catch (Exception e) {
            Assertions.assertEquals("ApplicationModel is destroyed", e.getMessage(), StringUtils.toString(e));
        }
    }

    @Test
    void testOnDestroyContinuesCleanupAfterPreDestroyFailure() throws Exception {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        ApplicationDeployer deployer = mock(ApplicationDeployer.class);
        Environment environment = mock(Environment.class);
        ConfigManager configManager = mock(ConfigManager.class);
        ServiceRepository serviceRepository = mock(ServiceRepository.class);
        IllegalStateException preFailure = new IllegalStateException("preDestroy");
        IllegalStateException postFailure = new IllegalStateException("postDestroy");
        IllegalStateException environmentFailure = new IllegalStateException("environment");
        doThrow(preFailure).when(deployer).preDestroy();
        doThrow(postFailure).when(deployer).postDestroy();
        doThrow(environmentFailure).when(environment).destroy();
        setField(applicationModel, "deployer", deployer);
        setField(applicationModel, "environment", environment);
        setField(applicationModel, "configManager", configManager);
        setField(applicationModel, "serviceRepository", serviceRepository);
        ((AtomicBoolean) getField(ScopeModel.class, applicationModel, "destroyed")).set(true);

        IllegalStateException thrown =
                Assertions.assertThrows(IllegalStateException.class, applicationModel::onDestroy);

        Assertions.assertSame(preFailure, thrown);
        Assertions.assertArrayEquals(new Throwable[] {postFailure, environmentFailure}, thrown.getSuppressed());
        verify(deployer).preDestroy();
        verify(deployer).postDestroy();
        verify(environment).destroy();
        verify(configManager).destroy();
        verify(serviceRepository).destroy();
        Assertions.assertNull(applicationModel.getApplicationServiceRepository());
        Assertions.assertTrue(applicationModel.getInternalModule().isDestroyed());
        frameworkModel.destroy();
    }

    @Test
    void testOnDestroyDoesNotSelfSuppressSameFailureInstance() throws Exception {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        ApplicationDeployer deployer = mock(ApplicationDeployer.class);
        Environment environment = mock(Environment.class);
        ConfigManager configManager = mock(ConfigManager.class);
        ServiceRepository serviceRepository = mock(ServiceRepository.class);
        IllegalStateException sharedFailure = new IllegalStateException("shared");
        IllegalStateException environmentFailure = new IllegalStateException("environment");
        doThrow(sharedFailure).when(deployer).preDestroy();
        doThrow(sharedFailure).when(deployer).postDestroy();
        doThrow(environmentFailure).when(environment).destroy();
        setField(applicationModel, "deployer", deployer);
        setField(applicationModel, "environment", environment);
        setField(applicationModel, "configManager", configManager);
        setField(applicationModel, "serviceRepository", serviceRepository);
        ((AtomicBoolean) getField(ScopeModel.class, applicationModel, "destroyed")).set(true);

        IllegalStateException thrown =
                Assertions.assertThrows(IllegalStateException.class, applicationModel::onDestroy);

        Assertions.assertSame(sharedFailure, thrown);
        Assertions.assertArrayEquals(new Throwable[] {environmentFailure}, thrown.getSuppressed());
        verify(deployer).preDestroy();
        verify(deployer).postDestroy();
        verify(environment).destroy();
        verify(configManager).destroy();
        verify(serviceRepository).destroy();
        frameworkModel.destroy();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object getField(Class<?> clazz, Object target, String name) throws Exception {
        Field field = clazz.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    @Test
    void testCopyOnWriteArrayListIteratorAndRemove() throws InterruptedException {
        List<Integer> cur = new ArrayList<>();
        for (int i = 0; i < 10000; i++) {
            cur.add(i);
        }
        List<Integer> myList = new CopyOnWriteArrayList<>(cur);
        List<Thread> threads = new ArrayList<>();
        int threadNum = 20;
        CountDownLatch endLatch = new CountDownLatch(threadNum);
        for (int i = 0; i < 20; i++) {
            threads.add(new Thread(() -> {
                for (Integer number : myList) {
                    if (number % 2 == 0) {
                        myList.remove(number);
                    }
                }
                endLatch.countDown();
            }));
        }
        threads.forEach(Thread::start);
        endLatch.await();
    }
}

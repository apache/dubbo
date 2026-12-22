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
import org.apache.dubbo.common.config.ModuleEnvironment;
import org.apache.dubbo.common.deploy.ModuleDeployer;
import org.apache.dubbo.common.extension.ExtensionDirector;
import org.apache.dubbo.common.extension.ExtensionScope;
import org.apache.dubbo.config.context.ModuleConfigManager;
import org.apache.dubbo.rpc.support.MockScopeModelDestroyListener;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * {@link ModuleModel}
 */
class ModuleModelTest {

    @Test
    void testInitialize() {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        ModuleModel moduleModel = applicationModel.newModule();
        Assertions.assertEquals(moduleModel.getParent(), applicationModel);
        Assertions.assertEquals(moduleModel.getScope(), ExtensionScope.MODULE);
        Assertions.assertEquals(moduleModel.getApplicationModel(), applicationModel);
        Assertions.assertTrue(applicationModel.getPubModuleModels().contains(moduleModel));
        Assertions.assertNotNull(moduleModel.getInternalId());
        Assertions.assertFalse(moduleModel.isLifeCycleManagedExternally());

        Assertions.assertNotNull(moduleModel.getExtensionDirector());
        Assertions.assertNotNull(moduleModel.getBeanFactory());
        Assertions.assertTrue(moduleModel.getClassLoaders().contains(ScopeModel.class.getClassLoader()));

        Assertions.assertNotNull(moduleModel.getServiceRepository());
        Assertions.assertNotNull(moduleModel.getConfigManager());

        ScopeBeanFactory moduleModelBeanFactory = moduleModel.getBeanFactory();
        Assertions.assertNotNull(moduleModelBeanFactory.getBean(ConfigurationCache.class));

        frameworkModel.destroy();
    }

    @Test
    void testModelEnvironment() {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        ModuleModel moduleModel = applicationModel.newModule();

        ModuleEnvironment modelEnvironment = moduleModel.modelEnvironment();
        Assertions.assertNotNull(modelEnvironment);

        frameworkModel.destroy();
    }

    @Test
    void testDestroy() {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        ModuleModel moduleModel = applicationModel.newModule();

        MockScopeModelDestroyListener destroyListener = new MockScopeModelDestroyListener();
        moduleModel.addDestroyListener(destroyListener);

        moduleModel.destroy();
        Assertions.assertTrue(destroyListener.isDestroyed());
        Assertions.assertEquals(destroyListener.getScopeModel(), moduleModel);
        Assertions.assertFalse(applicationModel.getPubModuleModels().contains(moduleModel));
        Assertions.assertNull(moduleModel.getServiceRepository());
        Assertions.assertTrue(moduleModel.isDestroyed());

        // trigger tryDestroy
        Assertions.assertTrue(applicationModel.isDestroyed());
        Assertions.assertTrue(frameworkModel.isDestroyed());
    }

    @Test
    void testDestroyContinuesCleanupAfterPreDestroyFailure() throws Exception {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        ModuleModel moduleModel = applicationModel.newModule();

        ModuleDeployer deployer = mock(ModuleDeployer.class);
        IllegalStateException preDestroyFailure = new IllegalStateException("preDestroy");
        doThrow(preDestroyFailure).when(deployer).preDestroy();
        setField(moduleModel, "deployer", deployer);
        MockScopeModelDestroyListener destroyListener = new MockScopeModelDestroyListener();
        moduleModel.addDestroyListener(destroyListener);

        IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, moduleModel::onDestroy);

        Assertions.assertSame(preDestroyFailure, thrown);
        verify(deployer).preDestroy();
        verify(deployer).postDestroy();
        Assertions.assertTrue(destroyListener.isDestroyed());
        Assertions.assertEquals(moduleModel, destroyListener.getScopeModel());
    }

    @Test
    void testDestroyContinuesCleanupAndSuppressesLaterFailures() throws Exception {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        ModuleModel moduleModel = applicationModel.newModule();

        ModuleServiceRepository repository = mock(ModuleServiceRepository.class);
        ModuleEnvironment environment = mock(ModuleEnvironment.class);
        ModuleConfigManager configManager = mock(ModuleConfigManager.class);
        IllegalStateException repositoryFailure = new IllegalStateException("repository");
        IllegalStateException environmentFailure = new IllegalStateException("environment");
        IllegalStateException configFailure = new IllegalStateException("config");
        doThrow(repositoryFailure).when(repository).destroy();
        doThrow(environmentFailure).when(environment).destroy();
        doThrow(configFailure).when(configManager).destroy();
        setField(moduleModel, "serviceRepository", repository);
        setField(moduleModel, "moduleEnvironment", environment);
        setField(moduleModel, "moduleConfigManager", configManager);

        IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, moduleModel::onDestroy);

        Assertions.assertSame(repositoryFailure, thrown);
        Assertions.assertArrayEquals(new Throwable[] {environmentFailure, configFailure}, thrown.getSuppressed());
        verify(repository).destroy();
        verify(environment).destroy();
        verify(configManager).destroy();
        Assertions.assertNull(moduleModel.getServiceRepository());
        Assertions.assertTrue(applicationModel.isDestroyed());
        Assertions.assertTrue(frameworkModel.isDestroyed());
    }

    @Test
    void testDestroyDoesNotSelfSuppressSameFailureInstance() throws Exception {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        ModuleModel moduleModel = applicationModel.newModule();

        IllegalStateException sharedFailure = new IllegalStateException("shared");
        IllegalStateException environmentFailure = new IllegalStateException("environment");
        moduleModel.addDestroyListener(scopeModel -> {
            throw sharedFailure;
        });
        ModuleServiceRepository repository = mock(ModuleServiceRepository.class);
        ModuleEnvironment environment = mock(ModuleEnvironment.class);
        ModuleConfigManager configManager = mock(ModuleConfigManager.class);
        doThrow(sharedFailure).when(repository).destroy();
        doThrow(environmentFailure).when(environment).destroy();
        setField(moduleModel, "serviceRepository", repository);
        setField(moduleModel, "moduleEnvironment", environment);
        setField(moduleModel, "moduleConfigManager", configManager);

        IllegalStateException thrown = Assertions.assertThrows(IllegalStateException.class, moduleModel::onDestroy);

        Assertions.assertSame(sharedFailure, thrown);
        Assertions.assertArrayEquals(new Throwable[] {environmentFailure}, thrown.getSuppressed());
        verify(repository).destroy();
        verify(environment).destroy();
        verify(configManager).destroy();
        Assertions.assertTrue(applicationModel.isDestroyed());
    }

    @Test
    void testScopeModelDestroyContinuesCleanupAfterOnDestroyFailure() throws Exception {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        ModuleModel moduleModel = applicationModel.newModule();

        ModuleServiceRepository repository = mock(ModuleServiceRepository.class);
        IllegalStateException repositoryFailure = new IllegalStateException("repository");
        doThrow(repositoryFailure).when(repository).destroy();
        ScopeBeanFactory beanFactory = mock(ScopeBeanFactory.class);
        ExtensionDirector extensionDirector = mock(ExtensionDirector.class);
        setField(moduleModel, "serviceRepository", repository);
        setField(moduleModel, "beanFactory", beanFactory);
        setField(moduleModel, "extensionDirector", extensionDirector);

        Assertions.assertDoesNotThrow(moduleModel::destroy);

        verify(beanFactory).destroy();
        verify(extensionDirector).destroy();
        Assertions.assertTrue(moduleModel.isDestroyed());
        frameworkModel.destroy();
    }

    @Test
    void testScopeModelDestroyDoesNotSelfSuppressSameFailureInstance() throws Exception {
        FrameworkModel frameworkModel = new FrameworkModel();
        ApplicationModel applicationModel = frameworkModel.newApplication();
        ModuleModel moduleModel = applicationModel.newModule();

        IllegalStateException sharedFailure = new IllegalStateException("shared");
        ModuleServiceRepository repository = mock(ModuleServiceRepository.class);
        doThrow(sharedFailure).when(repository).destroy();
        ScopeBeanFactory beanFactory = mock(ScopeBeanFactory.class);
        doThrow(sharedFailure).when(beanFactory).destroy();
        ExtensionDirector extensionDirector = mock(ExtensionDirector.class);
        setField(moduleModel, "serviceRepository", repository);
        setField(moduleModel, "beanFactory", beanFactory);
        setField(moduleModel, "extensionDirector", extensionDirector);

        Assertions.assertDoesNotThrow(moduleModel::destroy);

        verify(beanFactory).destroy();
        verify(extensionDirector).destroy();
        Assertions.assertTrue(moduleModel.isDestroyed());
        frameworkModel.destroy();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}

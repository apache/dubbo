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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.listener.EventListener;
import com.alibaba.nacos.api.naming.pojo.Instance;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;

class NacosNamingServiceWrapperTest {
    @Test
    void testSubscribe() throws NacosException {
        NacosConnectionManager connectionManager = Mockito.mock(NacosConnectionManager.class);
        NamingService namingService = Mockito.mock(NamingService.class);
        Mockito.when(connectionManager.getNamingService()).thenReturn(namingService);

        NacosNamingServiceWrapper nacosNamingServiceWrapper = new NacosNamingServiceWrapper(connectionManager, 0, 0);

        EventListener eventListener = Mockito.mock(EventListener.class);
        nacosNamingServiceWrapper.subscribe("service_name", "test", eventListener);
        Mockito.verify(namingService, Mockito.times(1)).subscribe("service_name", "test", eventListener);

        nacosNamingServiceWrapper.subscribe("service_name", "test", eventListener);
        Mockito.verify(namingService, Mockito.times(2)).subscribe("service_name", "test", eventListener);

        nacosNamingServiceWrapper.unsubscribe("service_name", "test", eventListener);
        Mockito.verify(namingService, Mockito.times(1)).unsubscribe("service_name", "test", eventListener);

        nacosNamingServiceWrapper.unsubscribe("service_name", "test", eventListener);
        Mockito.verify(namingService, Mockito.times(1)).unsubscribe("service_name", "test", eventListener);

        nacosNamingServiceWrapper.unsubscribe("service_name", "mock", eventListener);
        Mockito.verify(namingService, Mockito.times(0)).unsubscribe("service_name", "mock", eventListener);
    }

    @Test
    void testSubscribeMultiManager() throws NacosException {
        NacosConnectionManager connectionManager = Mockito.mock(NacosConnectionManager.class);
        NamingService namingService1 = Mockito.mock(NamingService.class);
        NamingService namingService2 = Mockito.mock(NamingService.class);

        NacosNamingServiceWrapper nacosNamingServiceWrapper = new NacosNamingServiceWrapper(connectionManager, 0, 0);

        EventListener eventListener = Mockito.mock(EventListener.class);
        Mockito.when(connectionManager.getNamingService()).thenReturn(namingService1);
        nacosNamingServiceWrapper.subscribe("service_name", "test", eventListener);
        Mockito.verify(namingService1, Mockito.times(1)).subscribe("service_name", "test", eventListener);

        Mockito.when(connectionManager.getNamingService()).thenReturn(namingService2);
        nacosNamingServiceWrapper.subscribe("service_name", "test", eventListener);
        Mockito.verify(namingService1, Mockito.times(2)).subscribe("service_name", "test", eventListener);

        nacosNamingServiceWrapper.unsubscribe("service_name", "test", eventListener);
        Mockito.verify(namingService1, Mockito.times(1)).unsubscribe("service_name", "test", eventListener);

        nacosNamingServiceWrapper.unsubscribe("service_name", "test", eventListener);
        Mockito.verify(namingService1, Mockito.times(1)).unsubscribe("service_name", "test", eventListener);

        nacosNamingServiceWrapper.unsubscribe("service_name", "mock", eventListener);
        Mockito.verify(namingService1, Mockito.times(0)).unsubscribe("service_name", "mock", eventListener);
        Mockito.verify(namingService2, Mockito.times(0)).unsubscribe("service_name", "mock", eventListener);
    }

    @Test
    void testRegisterNacos2_0_x() throws NacosException {
        List<NamingService> namingServiceList = new LinkedList<>();
        NacosConnectionManager nacosConnectionManager = new NacosConnectionManager(URL.valueOf(""), false, 0, 0) {
            @Override
            protected NamingService createNamingService() {
                NamingService namingService = Mockito.mock(NamingService.class);
                namingServiceList.add(namingService);
                return namingService;
            }
        };

        Assertions.assertEquals(1, namingServiceList.size());

        NacosNamingServiceWrapper nacosNamingServiceWrapper =
                new NacosNamingServiceWrapper(nacosConnectionManager, false, 0, 0);

        Instance instance1 = new Instance();
        instance1.setIp("ip1");
        instance1.setPort(1);
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1)).registerInstance("service_name", "test", instance1);

        Instance instance2 = new Instance();
        instance2.setIp("ip2");
        instance2.setPort(2);
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance2);
        Assertions.assertEquals(2, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(1)).registerInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(1), Mockito.times(1)).registerInstance("service_name", "test", instance2);

        Instance instance3 = new Instance();
        instance3.setIp("ip3");
        instance3.setPort(3);
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance3);
        Assertions.assertEquals(3, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(1)).registerInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(1), Mockito.times(1)).registerInstance("service_name", "test", instance2);
        Mockito.verify(namingServiceList.get(2), Mockito.times(1)).registerInstance("service_name", "test", instance3);

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .deregisterInstance("service_name", "test", instance1);

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance2);
        Mockito.verify(namingServiceList.get(1), Mockito.times(1))
                .deregisterInstance("service_name", "test", instance2);

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance3);
        Mockito.verify(namingServiceList.get(2), Mockito.times(1))
                .deregisterInstance("service_name", "test", instance3);
    }

    @Test
    void testRegisterNacos2_1_xClient2_0_xServer() throws NacosException {
        List<NamingService> namingServiceList = new LinkedList<>();
        NacosConnectionManager nacosConnectionManager = new NacosConnectionManager(URL.valueOf(""), false, 0, 0) {
            @Override
            protected NamingService createNamingService() {
                NamingService namingService = Mockito.mock(NamingService.class);
                try {
                    Mockito.doThrow(new NacosException())
                            .when(namingService)
                            .batchRegisterInstance(Mockito.anyString(), Mockito.anyString(), Mockito.any(List.class));
                } catch (NacosException e) {
                    throw new RuntimeException(e);
                }
                namingServiceList.add(namingService);
                return namingService;
            }
        };

        Assertions.assertEquals(1, namingServiceList.size());

        NacosNamingServiceWrapper nacosNamingServiceWrapper =
                new NacosNamingServiceWrapper(nacosConnectionManager, true, 0, 0);

        Instance instance1 = new Instance();
        instance1.setIp("ip1");
        instance1.setPort(1);
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1)).registerInstance("service_name", "test", instance1);

        Instance instance2 = new Instance();
        instance2.setIp("ip2");
        instance2.setPort(2);
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance2);
        Assertions.assertEquals(2, namingServiceList.size());
        // The original connection restores its single registration after the rejected batch.
        Mockito.verify(namingServiceList.get(0), Mockito.times(2)).registerInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(1), Mockito.times(1)).registerInstance("service_name", "test", instance2);

        Instance instance3 = new Instance();
        instance3.setIp("ip3");
        instance3.setPort(3);
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance3);
        Assertions.assertEquals(3, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(2)).registerInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(1), Mockito.times(1)).registerInstance("service_name", "test", instance2);
        Mockito.verify(namingServiceList.get(2), Mockito.times(1)).registerInstance("service_name", "test", instance3);

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .deregisterInstance("service_name", "test", instance1);

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance2);
        Mockito.verify(namingServiceList.get(1), Mockito.times(1))
                .deregisterInstance("service_name", "test", instance2);

        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance1);
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance2);
        Mockito.verify(namingServiceList.get(0), Mockito.times(3))
                .registerInstance(Mockito.eq("service_name"), Mockito.eq("test"), Mockito.any());
        Mockito.verify(namingServiceList.get(1), Mockito.times(2))
                .registerInstance(Mockito.eq("service_name"), Mockito.eq("test"), Mockito.any());

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance1);
        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance2);
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .deregisterInstance(Mockito.eq("service_name"), Mockito.eq("test"), Mockito.any());
        Mockito.verify(namingServiceList.get(1), Mockito.times(2))
                .deregisterInstance(Mockito.eq("service_name"), Mockito.eq("test"), Mockito.any());

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance3);
        Mockito.verify(namingServiceList.get(2), Mockito.times(1))
                .deregisterInstance("service_name", "test", instance3);
    }

    @Test
    void testRegisterNacos2_1_xClient2_1_xServer() throws NacosException {
        List<NamingService> namingServiceList = new LinkedList<>();
        NacosConnectionManager nacosConnectionManager = new NacosConnectionManager(URL.valueOf(""), false, 0, 0) {
            @Override
            protected NamingService createNamingService() {
                NamingService namingService = Mockito.mock(NamingService.class);
                namingServiceList.add(namingService);
                return namingService;
            }
        };

        Assertions.assertEquals(1, namingServiceList.size());

        NacosNamingServiceWrapper nacosNamingServiceWrapper =
                new NacosNamingServiceWrapper(nacosConnectionManager, true, 0, 0);

        Instance instance1 = new Instance();
        instance1.setIp("ip1");
        instance1.setPort(1);
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1)).registerInstance("service_name", "test", instance1);

        Instance instance2 = new Instance();
        instance2.setIp("ip2");
        instance2.setPort(2);
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance2);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance1, instance2))));

        Instance instance3 = new Instance();
        instance3.setIp("ip3");
        instance3.setPort(3);
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance3);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance1, instance2, instance3))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance2, instance3))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance2);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(Collections.singletonList(instance3)));

        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance1);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance3, instance1))));

        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance2);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance3, instance1, instance2))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance3, instance2))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance2);
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(Collections.singletonList(instance3)));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance3);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .deregisterInstance("service_name", "test", instance3);

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance3);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .deregisterInstance("service_name", "test", instance3);

        // rerun
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(2)).registerInstance("service_name", "test", instance1);

        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance2);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance1, instance2))));

        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance3);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance1, instance2, instance3))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance2, instance3))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance2);
        Mockito.verify(namingServiceList.get(0), Mockito.times(3))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(Collections.singletonList(instance3)));

        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance1);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance3, instance1))));

        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance2);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance3, instance1, instance2))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance3, instance2))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance2);
        Mockito.verify(namingServiceList.get(0), Mockito.times(4))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(Collections.singletonList(instance3)));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance3);
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .deregisterInstance("service_name", "test", instance3);

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance3);
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .deregisterInstance("service_name", "test", instance3);
    }

    @Test
    void testUnregister() throws NacosException {
        List<NamingService> namingServiceList = new LinkedList<>();
        NacosConnectionManager nacosConnectionManager = new NacosConnectionManager(URL.valueOf(""), false, 0, 0) {
            @Override
            protected NamingService createNamingService() {
                NamingService namingService = Mockito.mock(NamingService.class);
                namingServiceList.add(namingService);
                return namingService;
            }
        };

        Assertions.assertEquals(1, namingServiceList.size());

        NacosNamingServiceWrapper nacosNamingServiceWrapper =
                new NacosNamingServiceWrapper(nacosConnectionManager, true, 0, 0);

        Instance instance1 = new Instance();
        instance1.setIp("ip1");
        instance1.setPort(1);
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1)).registerInstance("service_name", "test", instance1);

        Instance instance2 = new Instance();
        instance2.setIp("ip2");
        instance2.setPort(2);
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance2);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance1, instance2))));

        Instance instance3 = new Instance();
        instance3.setIp("ip3");
        instance3.setPort(3);
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance3);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance1, instance2, instance3))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance1);
        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance2, instance3))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance2);
        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance2);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(Collections.singletonList(instance3)));

        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance1);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance3, instance1))));

        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance2);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance3, instance1, instance2))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", "ip2", 1);
        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", "ip1", 2);
        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", "ip1", 1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance3, instance2))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", "ip2", 2);
        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", "ip2", 2);
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(Collections.singletonList(instance3)));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", "ip3", 3);
        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", "ip3", 3);
        Mockito.verify(namingServiceList.get(0), Mockito.times(1))
                .deregisterInstance("service_name", "test", instance3);

        // rerun
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(2)).registerInstance("service_name", "test", instance1);

        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance2);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance1, instance2))));

        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance3);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance1, instance2, instance3))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", "ip1", 1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance2, instance3))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", "ip2", 2);
        Mockito.verify(namingServiceList.get(0), Mockito.times(3))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(Collections.singletonList(instance3)));

        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance1);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance3, instance1))));

        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance2);
        Assertions.assertEquals(1, namingServiceList.size());
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance3, instance1, instance2))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", "ip1", 1);
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(new ArrayList<>(Arrays.asList(instance3, instance2))));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", "ip2", 2);
        Mockito.verify(namingServiceList.get(0), Mockito.times(4))
                .batchRegisterInstance(
                        Mockito.eq("service_name"),
                        Mockito.eq("test"),
                        Mockito.eq(Collections.singletonList(instance3)));

        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", "ip3", 3);
        Mockito.verify(namingServiceList.get(0), Mockito.times(2))
                .deregisterInstance("service_name", "test", instance3);
    }

    @Test
    void testConcurrency() throws NacosException, InterruptedException {
        NacosConnectionManager connectionManager = Mockito.mock(NacosConnectionManager.class);

        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch stopLatch = new CountDownLatch(1);
        NamingService namingService = Mockito.mock(NamingService.class);
        Mockito.when(connectionManager.getNamingService()).thenReturn(namingService);

        NacosNamingServiceWrapper nacosNamingServiceWrapper =
                new NacosNamingServiceWrapper(connectionManager, false, 0, 0);

        Instance instance = new Instance();
        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance);

        NacosNamingServiceWrapper.InstancesInfo instancesInfo = nacosNamingServiceWrapper
                .getRegisterStatus()
                .get(new NacosNamingServiceWrapper.InstanceId("service_name", "test"));
        Assertions.assertEquals(1, instancesInfo.getInstances().size());

        nacosNamingServiceWrapper
                .getRegisterStatus()
                .put(
                        new NacosNamingServiceWrapper.InstanceId("service_name", "test"),
                        new NacosNamingServiceWrapper.InstancesInfo() {
                            private final NacosNamingServiceWrapper.InstancesInfo delegate = instancesInfo;

                            @Override
                            public void lock() {
                                delegate.lock();
                            }

                            @Override
                            public void unlock() {
                                delegate.unlock();
                            }

                            @Override
                            public List<NacosNamingServiceWrapper.InstanceInfo> getInstances() {
                                try {
                                    if (startLatch.getCount() > 0) {
                                        Thread.sleep(1000);
                                        startLatch.countDown();
                                        Thread.sleep(1000);
                                    }
                                } catch (InterruptedException e) {
                                    throw new RuntimeException(e);
                                }
                                return delegate.getInstances();
                            }

                            @Override
                            public boolean isBatchRegistered() {
                                return delegate.isBatchRegistered();
                            }

                            @Override
                            public void setBatchRegistered(boolean batchRegistered) {
                                delegate.setBatchRegistered(batchRegistered);
                            }

                            @Override
                            public boolean isValid() {
                                return delegate.isValid();
                            }

                            @Override
                            public void setValid(boolean valid) {
                                delegate.setValid(valid);
                            }
                        });

        new Thread(() -> {
                    try {
                        startLatch.await();
                        nacosNamingServiceWrapper.registerInstance("service_name", "test", instance);
                        stopLatch.countDown();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                })
                .start();

        new Thread(() -> {
                    try {
                        nacosNamingServiceWrapper.deregisterInstance("service_name", "test", instance);
                    } catch (NacosException e) {
                        throw new RuntimeException(e);
                    }
                })
                .start();

        stopLatch.await();
        NacosNamingServiceWrapper.InstancesInfo instancesInfoNew = nacosNamingServiceWrapper
                .getRegisterStatus()
                .get(new NacosNamingServiceWrapper.InstanceId("service_name", "test"));
        Assertions.assertEquals(1, instancesInfoNew.getInstances().size());

        Assertions.assertNotEquals(instancesInfo, instancesInfoNew);
    }

    @Test
    void testSuccess() {
        NamingService namingService = new MockNamingService() {
            @Override
            public void registerInstance(String serviceName, String groupName, Instance instance) {}

            @Override
            public List<Instance> getAllInstances(String serviceName, String groupName, boolean subscribe) {
                return null;
            }
        };

        NacosNamingServiceWrapper nacosNamingServiceWrapper =
                new NacosNamingServiceWrapper(new NacosConnectionManager(namingService), 0, 0);
        try {
            nacosNamingServiceWrapper.registerInstance("Test", "Test", null);
        } catch (NacosException e) {
            Assertions.fail(e);
        }
        try {
            nacosNamingServiceWrapper.getAllInstancesWithoutSubscription("Test", "Test");
        } catch (NacosException e) {
            Assertions.fail(e);
        }
    }

    @Test
    void testFailNoRetry() {
        NamingService namingService = new MockNamingService() {
            @Override
            public void registerInstance(String serviceName, String groupName, Instance instance)
                    throws NacosException {
                throw new NacosException();
            }

            @Override
            public List<Instance> getAllInstances(String serviceName, String groupName, boolean subscribe)
                    throws NacosException {
                throw new NacosException();
            }
        };

        NacosNamingServiceWrapper nacosNamingServiceWrapper =
                new NacosNamingServiceWrapper(new NacosConnectionManager(namingService), 0, 0);
        Assertions.assertThrows(
                NacosException.class, () -> nacosNamingServiceWrapper.registerInstance("Test", "Test", null));
        Assertions.assertThrows(
                NacosException.class,
                () -> nacosNamingServiceWrapper.getAllInstancesWithoutSubscription("Test", "Test"));
    }

    @Test
    void testFailRetry() {
        NamingService namingService = new MockNamingService() {
            private final AtomicInteger count1 = new AtomicInteger(0);
            private final AtomicInteger count2 = new AtomicInteger(0);

            @Override
            public void registerInstance(String serviceName, String groupName, Instance instance)
                    throws NacosException {
                if (count1.incrementAndGet() < 10) {
                    throw new NacosException();
                }
            }

            @Override
            public List<Instance> getAllInstances(String serviceName, String groupName, boolean subscribe)
                    throws NacosException {
                if (count2.incrementAndGet() < 10) {
                    throw new NacosException();
                }
                return null;
            }
        };

        NacosNamingServiceWrapper nacosNamingServiceWrapper =
                new NacosNamingServiceWrapper(new NacosConnectionManager(namingService), 5, 10);
        Assertions.assertThrows(
                NacosException.class, () -> nacosNamingServiceWrapper.registerInstance("Test", "Test", null));
        try {
            nacosNamingServiceWrapper.registerInstance("Test", "Test", null);
        } catch (NacosException e) {
            Assertions.fail(e);
        }

        Assertions.assertThrows(
                NacosException.class,
                () -> nacosNamingServiceWrapper.getAllInstancesWithoutSubscription("Test", "Test"));
        try {
            nacosNamingServiceWrapper.getAllInstancesWithoutSubscription("Test", "Test");
        } catch (NacosException e) {
            Assertions.fail(e);
        }
    }

    @Test
    void testRegisterFailureRollsBackAndCleansRegisterStatus() throws NacosException {
        NacosConnectionManager connectionManager = Mockito.mock(NacosConnectionManager.class);
        NamingService namingService = Mockito.mock(NamingService.class);
        Mockito.when(connectionManager.getNamingService()).thenReturn(namingService);

        Instance instance = createInstance("127.0.0.1", 20880, "rev1");
        Instance updated = createInstance("127.0.0.1", 20880, "rev2");

        Mockito.doThrow(new NacosException(-401, "Client not connected"))
                .doNothing()
                .when(namingService)
                .registerInstance("service_name", "test", instance);

        NacosNamingServiceWrapper wrapper = new NacosNamingServiceWrapper(connectionManager, true, 0, 0);

        Assertions.assertThrows(NacosException.class, () -> wrapper.registerInstance("service_name", "test", instance));
        Mockito.verify(namingService, Mockito.times(1)).deregisterInstance("service_name", "test", instance);
        Assertions.assertTrue(wrapper.getRegisterStatus().isEmpty());

        // Subsequent retry succeeds and supports update + deregister cleanly.
        wrapper.registerInstance("service_name", "test", instance);
        Assertions.assertEquals(1, wrapper.getRegisterStatus().size());

        wrapper.updateInstance("service_name", "test", instance, updated);
        wrapper.deregisterInstance("service_name", "test", updated);
        Mockito.verify(namingService, Mockito.times(1)).deregisterInstance("service_name", "test", updated);
        Assertions.assertTrue(wrapper.getRegisterStatus().isEmpty());
    }

    @Test
    void testRegisterFailureRollbackExceptionDoesNotMaskOriginalException() throws NacosException {
        NacosConnectionManager connectionManager = Mockito.mock(NacosConnectionManager.class);
        NamingService namingService = Mockito.mock(NamingService.class);
        Mockito.when(connectionManager.getNamingService()).thenReturn(namingService);

        Instance instance = createInstance("127.0.0.1", 20880, "rev1");
        NacosException registerEx = new NacosException(-401, "original register failure");
        NacosException rollbackEx = new NacosException(-401, "rollback failure");

        Mockito.doThrow(registerEx).when(namingService).registerInstance("service_name", "test", instance);
        Mockito.doThrow(rollbackEx).when(namingService).deregisterInstance("service_name", "test", instance);

        NacosNamingServiceWrapper wrapper = new NacosNamingServiceWrapper(connectionManager, true, 0, 0);

        NacosException actual = Assertions.assertThrows(
                NacosException.class, () -> wrapper.registerInstance("service_name", "test", instance));
        Assertions.assertSame(registerEx, actual);
        Mockito.verify(namingService, Mockito.times(1)).deregisterInstance("service_name", "test", instance);
        Assertions.assertTrue(wrapper.getRegisterStatus().isEmpty());
    }

    @Test
    void testBatchRegisterFailureRollsBackToPreviousInstances() throws NacosException {
        NacosConnectionManager connectionManager = Mockito.mock(NacosConnectionManager.class);
        NamingService namingService = Mockito.mock(NamingService.class);
        Mockito.when(connectionManager.getNamingService()).thenReturn(namingService);

        Instance inst1 = createInstance("127.0.0.1", 20881, "rev1");
        Instance inst2 = createInstance("127.0.0.1", 20882, "rev1");
        Instance inst3 = createInstance("127.0.0.1", 20883, "rev1");

        List<Instance> prevTwo = Arrays.asList(inst1, inst2);
        List<Instance> allThree = Arrays.asList(inst1, inst2, inst3);

        Mockito.doThrow(new NacosException(-401, "batch register failed"))
                .when(namingService)
                .batchRegisterInstance("service_name", "test", allThree);

        NacosNamingServiceWrapper wrapper = new NacosNamingServiceWrapper(connectionManager, true, 0, 0);
        wrapper.registerInstance("service_name", "test", inst1);
        wrapper.registerInstance("service_name", "test", inst2);

        Assertions.assertThrows(NacosException.class, () -> wrapper.registerInstance("service_name", "test", inst3));

        // 1st call for [inst1, inst2] registration, 2nd call for rollback to [inst1, inst2]
        Mockito.verify(namingService, Mockito.times(2)).batchRegisterInstance("service_name", "test", prevTwo);

        NacosNamingServiceWrapper.InstancesInfo info =
                wrapper.getRegisterStatus().get(new NacosNamingServiceWrapper.InstanceId("service_name", "test"));
        Assertions.assertEquals(2, info.getInstances().size());
        Assertions.assertEquals(inst1, info.getInstances().get(0).getInstance());
        Assertions.assertEquals(inst2, info.getInstances().get(1).getInstance());
    }

    @Test
    void testFailedBatchUpgradeRestoresOriginalConnectionBeforeFallback() throws NacosException {
        NacosConnectionManager manager = Mockito.mock(NacosConnectionManager.class);
        NamingService original = Mockito.mock(NamingService.class);
        NamingService fallback = Mockito.mock(NamingService.class);
        Mockito.when(manager.getNamingService()).thenReturn(original);
        Mockito.when(manager.getNamingService(Mockito.anySet())).thenReturn(fallback);
        Instance first = createInstance("127.0.0.1", 20881, "rev1");
        Instance second = createInstance("127.0.0.1", 20882, "rev1");
        Mockito.doThrow(new NacosException(-401, "batch failed"))
                .when(original)
                .batchRegisterInstance("service_name", "test", Arrays.asList(first, second));

        NacosNamingServiceWrapper wrapper = new NacosNamingServiceWrapper(manager, true, 0, 0);
        wrapper.registerInstance("service_name", "test", first);
        wrapper.registerInstance("service_name", "test", second);

        InOrder order = Mockito.inOrder(original, fallback);
        order.verify(original).batchRegisterInstance("service_name", "test", Arrays.asList(first, second));
        order.verify(original).registerInstance("service_name", "test", first);
        order.verify(fallback).registerInstance("service_name", "test", second);
    }

    @Test
    void testFallbackSingleConnectionRegisterFailureRollsBack() throws NacosException {
        List<NamingService> namingServiceList = new LinkedList<>();
        NacosConnectionManager connectionManager = new NacosConnectionManager(URL.valueOf(""), false, 0, 0) {
            @Override
            protected NamingService createNamingService() {
                NamingService ns = Mockito.mock(NamingService.class);
                namingServiceList.add(ns);
                return ns;
            }
        };

        Instance inst1 = createInstance("127.0.0.1", 20881, "rev1");
        Instance inst2 = createInstance("127.0.0.1", 20882, "rev1");
        NacosConnectionManager spyManager = Mockito.spy(connectionManager);
        NamingService conn1 = Mockito.mock(NamingService.class);
        Mockito.doThrow(new NacosException(-401, "conn1 failed"))
                .when(conn1)
                .registerInstance("service_name", "test", inst2);
        Mockito.doReturn(conn1).when(spyManager).getNamingService(Mockito.anySet());

        NacosNamingServiceWrapper wrapper = new NacosNamingServiceWrapper(spyManager, false, 0, 0);
        wrapper.registerInstance("service_name", "test", inst1);
        Assertions.assertThrows(NacosException.class, () -> wrapper.registerInstance("service_name", "test", inst2));

        Mockito.verify(conn1, Mockito.times(1)).deregisterInstance("service_name", "test", inst2);
        Mockito.verify(namingServiceList.get(0), Mockito.never()).deregisterInstance("service_name", "test", inst1);

        NacosNamingServiceWrapper.InstancesInfo info =
                wrapper.getRegisterStatus().get(new NacosNamingServiceWrapper.InstanceId("service_name", "test"));
        Assertions.assertEquals(1, info.getInstances().size());
        Assertions.assertEquals(inst1, info.getInstances().get(0).getInstance());
    }

    @Test
    void testUpdateInstanceFailurePreservesRegisterStatusForRetryAndDeregister() throws NacosException {
        // Single-instance mode
        NacosConnectionManager singleConnMgr = Mockito.mock(NacosConnectionManager.class);
        NamingService singleNs = Mockito.mock(NamingService.class);
        Mockito.when(singleConnMgr.getNamingService()).thenReturn(singleNs);

        Instance oldInst = createInstance("127.0.0.1", 20880, "rev1");
        Instance newInst = createInstance("127.0.0.1", 20880, "rev2");
        Mockito.doThrow(new NacosException(-401, "update failed"))
                .doNothing()
                .when(singleNs)
                .registerInstance("service_name", "test", newInst);

        NacosNamingServiceWrapper singleWrapper = new NacosNamingServiceWrapper(singleConnMgr, true, 0, 0);
        singleWrapper.registerInstance("service_name", "test", oldInst);
        Assertions.assertThrows(
                NacosException.class, () -> singleWrapper.updateInstance("service_name", "test", oldInst, newInst));

        InOrder singleOrder = Mockito.inOrder(singleNs);
        singleOrder.verify(singleNs).registerInstance("service_name", "test", newInst);
        singleOrder.verify(singleNs).registerInstance("service_name", "test", oldInst);

        NacosNamingServiceWrapper.InstancesInfo singleInfo =
                singleWrapper.getRegisterStatus().get(new NacosNamingServiceWrapper.InstanceId("service_name", "test"));
        Assertions.assertEquals(1, singleInfo.getInstances().size());
        Assertions.assertSame(oldInst, singleInfo.getInstances().get(0).getInstance());

        singleWrapper.updateInstance("service_name", "test", oldInst, newInst);
        Assertions.assertSame(newInst, singleInfo.getInstances().get(0).getInstance());

        singleWrapper.deregisterInstance("service_name", "test", newInst);
        Mockito.verify(singleNs, Mockito.times(1)).deregisterInstance("service_name", "test", newInst);
        Assertions.assertTrue(singleWrapper.getRegisterStatus().isEmpty());
    }

    @Test
    void testFailedBatchUpdateRestoresAllPreviousInstances() throws NacosException {
        NacosConnectionManager batchConnMgr = Mockito.mock(NacosConnectionManager.class);
        NamingService batchNs = Mockito.mock(NamingService.class);
        Mockito.when(batchConnMgr.getNamingService()).thenReturn(batchNs);

        Instance instA = createInstance("127.0.0.1", 20881, "rev1");
        Instance instB = createInstance("127.0.0.1", 20882, "rev1");
        Instance instANew = createInstance("127.0.0.1", 20881, "rev2");

        Mockito.doThrow(new NacosException(-401, "batch update failed"))
                .doNothing()
                .when(batchNs)
                .batchRegisterInstance("service_name", "test", Arrays.asList(instANew, instB));

        NacosNamingServiceWrapper batchWrapper = new NacosNamingServiceWrapper(batchConnMgr, true, 0, 0);
        batchWrapper.registerInstance("service_name", "test", instA);
        batchWrapper.registerInstance("service_name", "test", instB);

        Assertions.assertThrows(
                NacosException.class, () -> batchWrapper.updateInstance("service_name", "test", instA, instANew));

        InOrder batchOrder = Mockito.inOrder(batchNs);
        batchOrder.verify(batchNs).batchRegisterInstance("service_name", "test", Arrays.asList(instANew, instB));
        batchOrder.verify(batchNs).batchRegisterInstance("service_name", "test", Arrays.asList(instA, instB));

        NacosNamingServiceWrapper.InstancesInfo batchInfo =
                batchWrapper.getRegisterStatus().get(new NacosNamingServiceWrapper.InstanceId("service_name", "test"));
        Assertions.assertEquals(2, batchInfo.getInstances().size());
        Assertions.assertSame(instA, batchInfo.getInstances().get(0).getInstance());
        Assertions.assertSame(instB, batchInfo.getInstances().get(1).getInstance());

        batchWrapper.updateInstance("service_name", "test", instA, instANew);
        batchWrapper.deregisterInstance("service_name", "test", instANew);
        Mockito.verify(batchNs, Mockito.times(1))
                .batchRegisterInstance("service_name", "test", Collections.singletonList(instB));
    }

    @Test
    void testUpdateAndDeregisterUnregisteredServiceDoNotLeakRegisterStatus() throws NacosException {
        NacosConnectionManager connectionManager = Mockito.mock(NacosConnectionManager.class);
        NacosNamingServiceWrapper wrapper = new NacosNamingServiceWrapper(connectionManager, true, 0, 0);
        Instance inst = createInstance("127.0.0.1", 20880, "rev1");

        Assertions.assertThrows(
                IllegalArgumentException.class, () -> wrapper.updateInstance("unregistered", "test", inst, inst));
        wrapper.deregisterInstance("unregistered", "test", inst);
        wrapper.deregisterInstance("unregistered", "test", "127.0.0.1", 20880);

        Assertions.assertTrue(wrapper.getRegisterStatus().isEmpty());
    }

    private static Instance createInstance(String ip, int port, String revision) {
        Instance instance = new Instance();
        instance.setIp(ip);
        instance.setPort(port);
        instance.addMetadata("dubbo.metadata.revision", revision);
        return instance;
    }
}

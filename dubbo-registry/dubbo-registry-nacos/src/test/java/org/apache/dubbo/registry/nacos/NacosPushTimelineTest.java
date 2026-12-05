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
import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.registry.integration.RegistryDirectory;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.alibaba.nacos.api.naming.listener.EventListener;
import com.alibaba.nacos.api.naming.listener.NamingEvent;
import com.alibaba.nacos.api.naming.pojo.Instance;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NacosPushTimelineTest {
    @Test
    void correlatesAnInterfacePushWithThePublishedInvoker() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        ApplicationModel application = framework.newApplication();
        application.getApplicationConfigManager().setApplication(new ApplicationConfig("nacos-push-timeline"));
        String service = Runnable.class.getName();
        URL consumer = URL.valueOf("dubbo://127.0.0.1/" + service)
                .addParameter("interface", service)
                .addParameter("side", "consumer")
                .setScopeModel(application.getDefaultModule());
        URL registryUrl = URL.valueOf("nacos://127.0.0.1:8848/" + service)
                .addParameterAndEncoded("refer", consumer.toParameterString())
                .setScopeModel(application.getDefaultModule());
        NacosNamingServiceWrapper naming = mock(NacosNamingServiceWrapper.class);
        when(naming.getAllInstancesWithoutSubscription(anyString(), anyString()))
                .thenReturn(Collections.emptyList());
        NacosRegistry registry = new NacosRegistry(registryUrl, naming);
        RegistryDirectory<Runnable> directory = new RegistryDirectory<>(Runnable.class, registryUrl);
        try {
            Protocol protocol = mock(Protocol.class);
            when(protocol.refer(eq(Runnable.class), any(URL.class))).thenAnswer(call -> {
                @SuppressWarnings("unchecked")
                Invoker<Runnable> invoker = mock(Invoker.class);
                when(invoker.getUrl()).thenReturn(call.getArgument(1));
                when(invoker.isAvailable()).thenReturn(true);
                return invoker;
            });
            directory.setRegistry(registry);
            directory.setProtocol(protocol);
            directory.buildRouterChain(consumer);
            directory.subscribe(consumer);
            ArgumentCaptor<EventListener> events = ArgumentCaptor.forClass(EventListener.class);
            verify(naming).subscribe(anyString(), anyString(), events.capture());

            Instance provider = new Instance();
            provider.setIp("127.0.0.1");
            provider.setPort(20880);
            provider.setEnabled(true);
            Map<String, String> metadata = new HashMap<>();
            metadata.put("protocol", "dubbo");
            metadata.put("interface", service);
            metadata.put("path", service);
            metadata.put("category", "providers");
            provider.setMetadata(metadata);
            events.getValue()
                    .onEvent(new NamingEvent("providers:" + service + "::", Collections.singletonList(provider)));

            DiagnosticRecorder recorder = DiagnosticRecorder.get(application);
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
                Map<?, ?> received = events(recorder, null).stream()
                        .filter(event -> event.get("stage").equals("nacos.received"))
                        .findFirst()
                        .orElseThrow(AssertionError::new);
                List<Object> stages = events(recorder, (String) received.get("objectId")).stream()
                        .map(event -> event.get("stage"))
                        .collect(Collectors.toList());
                assertTrue(stages.contains("notification.dispatch"));
                assertTrue(stages.contains("invoker.convert"));
                assertTrue(stages.contains("invoker.publish"));
                assertEquals(1, directory.getInvokers().size());
            });
        } finally {
            directory.destroy();
            registry.destroy();
            framework.destroy();
        }
    }

    private List<Map<?, ?>> events(DiagnosticRecorder recorder, String id) {
        List<?> events = (List<?>) recorder.snapshot(null, id, 0, 64).get("events");
        return events.stream().map(event -> (Map<?, ?>) event).collect(Collectors.toList());
    }
}

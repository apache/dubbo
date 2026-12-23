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
package org.apache.dubbo.rpc.protocol.dubbo;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;
import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.rpc.Exporter;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.ProxyFactory;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class DiagnosticsRpcIntegrationTest {
    public interface EchoService {
        String echo(String value, long delayMillis) throws InterruptedException;
    }

    public static class EchoServiceImpl implements EchoService {
        @Override
        public String echo(String value, long delayMillis) throws InterruptedException {
            Thread.sleep(delayMillis);
            return value;
        }
    }

    @Test
    void realSocketTimeoutCorrelatesProviderBusinessAndLateResponseWithoutRetainingArguments() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        Exporter<EchoService> exporter = null;
        Invoker<EchoService> consumer = null;
        try {
            ApplicationModel application = framework.newApplication();
            application.getDefaultModule().getServiceRepository().registerService(EchoService.class);
            Protocol protocol = application.getExtensionLoader(Protocol.class).getAdaptiveExtension();
            ProxyFactory proxies =
                    application.getExtensionLoader(ProxyFactory.class).getAdaptiveExtension();
            URL url = URL.valueOf(
                            "dubbo://127.0.0.1:" + NetUtils.getAvailablePort() + "/" + EchoService.class.getName())
                    .setScopeModel(application.getDefaultModule())
                    .addParameter("timeout", 2000);
            DiagnosticRecorder recorder = DiagnosticRecorder.get(application);
            recorder.enableDetailed(url.getServiceKey(), null, 60);
            exporter = protocol.export(proxies.getInvoker(new EchoServiceImpl(), EchoService.class, url));
            consumer = protocol.refer(EchoService.class, url);
            EchoService client = proxies.getProxy(consumer);
            assertEquals("ready", client.echo("ready", 0));
            Invoker<EchoService> timeoutConsumer = protocol.refer(EchoService.class, url.addParameter("timeout", 20));
            try {
                EchoService slow = proxies.getProxy(timeoutConsumer);
                RpcException failure = assertThrows(RpcException.class, () -> slow.echo("sensitive-request", 120));
                assertTrue(failure.isTimeout());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                Map<String, Object> snapshot;
                do {
                    snapshot = recorder.snapshot("", "", 0, 256);
                    if (events(snapshot).stream()
                            .anyMatch(event -> event.get("stage").equals("transport.lateResponse"))) {
                        break;
                    }
                    Thread.sleep(10);
                } while (System.nanoTime() < deadline);
                assertTrue(events(snapshot).stream()
                        .anyMatch(event -> event.get("stage").equals("transport.lateResponse")));
                Map<String, Object> timeout = events(snapshot).stream()
                        .filter(event -> event.get("stage").equals("transport.timeout"))
                        .findFirst()
                        .get();
                assertEquals("false", ((Map<?, ?>) timeout.get("details")).get("serverExecutionObserved"));
                Map<?, ?> consumerFailure = (Map<?, ?>) events(snapshot).stream()
                        .filter(event -> event.get("stage").equals("call.complete")
                                && event.get("reason").equals("TIMEOUT"))
                        .findFirst()
                        .get()
                        .get("details");
                String callId = (String) consumerFailure.get("diagnosticId");
                List<Map<String, Object>> related = events(recorder.snapshot("", callId, 0, 256));
                assertTrue(
                        related.stream().anyMatch(event -> event.get("stage").equals("provider.business.complete")),
                        () -> JsonUtils.toJson(related));
                assertFalse(JsonUtils.toJson(snapshot).contains("sensitive-request"));
            } finally {
                timeoutConsumer.destroy();
            }
        } finally {
            if (consumer != null) {
                consumer.destroy();
            }
            if (exporter != null) {
                exporter.unexport();
            }
            framework.destroy();
        }
    }

    private static List<Map<String, Object>> events(Map<String, Object> snapshot) {
        return (List<Map<String, Object>>) snapshot.get("events");
    }
}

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
package org.apache.dubbo.spring.boot.autoconfigure.observability.zipkin;

import org.apache.dubbo.spring.boot.autoconfigure.observability.zipkin.customizer.ZipkinRestTemplateCustomizer;

import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.util.ClassUtils;
import zipkin2.Span;
import zipkin2.codec.SpanBytesDecoder;
import zipkin2.reporter.AsyncReporter;
import zipkin2.reporter.Sender;

import static org.assertj.core.api.Assertions.assertThat;

class ZipkinBoot4Test {

    @Test
    @SuppressWarnings("unchecked")
    void sendsSpansWithBoot4Customization() throws Exception {
        AtomicReference<String> header = new AtomicReference<>();
        CompletableFuture<byte[]> body = new CompletableFuture<>();
        HttpServer collector = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        collector.createContext("/api/v2/spans", exchange -> {
            try (exchange) {
                header.set(exchange.getRequestHeaders().getFirst("X-Zipkin-Test"));
                byte[] payload = exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(202, -1);
                body.complete(payload);
            } catch (Exception e) {
                body.completeExceptionally(e);
            }
        });
        collector.start();
        try {
            String endpoint = "http://127.0.0.1:" + collector.getAddress().getPort() + "/api/v2/spans";
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(ZipkinAutoConfiguration.class))
                    .withPropertyValues(
                            "dubbo.tracing.enabled=true",
                            "dubbo.tracing.tracing-exporter.zipkin-config.endpoint=" + endpoint)
                    .withBean(
                            ZipkinRestTemplateCustomizer.class,
                            () -> new RestTemplateBuilder()
                                    .detectRequestFactory(false)
                                    .defaultHeader("X-Zipkin-Test", "boot4")::configure)
                    .run(context -> {
                        assertThat(ClassUtils.isPresent(
                                        "org.springframework.boot.web.client.RestTemplateBuilder",
                                        context.getClassLoader()))
                                .isFalse();
                        assertThat(context).hasSingleBean(Sender.class);
                        assertThat(context.getBean(Sender.class)).isInstanceOf(ZipkinRestTemplateSender.class);
                        Span span = Span.newBuilder()
                                .traceId("0000000000000001")
                                .id("0000000000000002")
                                .name("boot4")
                                .build();
                        AsyncReporter<Span> reporter = context.getBean(AsyncReporter.class);
                        reporter.report(span);
                        byte[] payload = body.get(10, TimeUnit.SECONDS);
                        assertThat(header.get()).isEqualTo("boot4");
                        assertThat(SpanBytesDecoder.JSON_V2.decodeList(payload)).containsExactly(span);
                    });
        } finally {
            collector.stop(0);
        }
    }
}

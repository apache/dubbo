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

import org.apache.dubbo.spring.boot.autoconfigure.observability.zipkin.ZipkinConfigurations.RestTemplateSenderConfiguration;
import org.apache.dubbo.spring.boot.autoconfigure.observability.zipkin.ZipkinConfigurations.SenderConfiguration;
import org.apache.dubbo.spring.boot.autoconfigure.observability.zipkin.customizer.ZipkinRestTemplateBuilderCustomizer;
import org.apache.dubbo.spring.boot.autoconfigure.observability.zipkin.customizer.ZipkinRestTemplateCustomizer;
import org.apache.dubbo.spring.boot.autoconfigure.observability.zipkin.customizer.ZipkinWebClientBuilderCustomizer;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ClientHttpConnector;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.reactive.function.client.ClientResponse;
import reactor.core.publisher.Mono;
import zipkin2.Span;
import zipkin2.codec.SpanBytesDecoder;
import zipkin2.reporter.AsyncReporter;
import zipkin2.reporter.Sender;
import zipkin2.reporter.urlconnection.URLConnectionSender;

import static org.apache.dubbo.spring.boot.autoconfigure.observability.ObservabilityUtils.DUBBO_TRACING_ZIPKIN_CONFIG_PREFIX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;

class ZipkinAutoConfigurationTest {

    private static final String ENDPOINT = DUBBO_TRACING_ZIPKIN_CONFIG_PREFIX + ".endpoint=";
    private static final String LOCAL_ENDPOINT = "http://localhost:9411/api/v2/spans";
    private static final String URL_SENDER = "zipkin2.reporter.urlconnection";
    private static final String WEB_CLIENT = "org.springframework.web.reactive.function.client";
    private static final String LEGACY_BUILDER = "org.springframework.boot.web.client.RestTemplateBuilder";

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ZipkinAutoConfiguration.class))
            .withPropertyValues("dubbo.tracing.enabled=true");

    private final ApplicationContextRunner senderRunner =
            new ApplicationContextRunner().withUserConfiguration(SenderConfiguration.class);

    @Test
    @SuppressWarnings("unchecked")
    void sendsSpansWhenOnlyRestTemplateIsAvailable() throws Exception {
        CompletableFuture<byte[]> requestBody = new CompletableFuture<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v2/spans", exchange -> {
            try {
                if ("POST".equals(exchange.getRequestMethod())) {
                    requestBody.complete(StreamUtils.copyToByteArray(exchange.getRequestBody()));
                }
                exchange.sendResponseHeaders(202, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v2/spans";
            contextRunner
                    .withClassLoader(new FilteredClassLoader(URL_SENDER, WEB_CLIENT, LEGACY_BUILDER))
                    .withPropertyValues(ENDPOINT + endpoint)
                    .run(context -> {
                        // The parent loader still sees the legacy builder. Its configuration must be skipped.
                        assertThat(context).doesNotHaveBean(RestTemplateSenderConfiguration.class);
                        assertThat(context).hasSingleBean(Sender.class).hasSingleBean(AsyncReporter.class);
                        assertThat(context.getBean(Sender.class)).isInstanceOf(ZipkinRestTemplateSender.class);
                        Span span = Span.newBuilder()
                                .traceId("0000000000000001")
                                .id("0000000000000002")
                                .name("dubbo-test")
                                .build();
                        AsyncReporter<Span> reporter = context.getBean(AsyncReporter.class);
                        reporter.report(span);
                        byte[] body = requestBody.get(10, TimeUnit.SECONDS);
                        assertThat(SpanBytesDecoder.JSON_V2.decodeList(body)).containsExactly(span);
                    });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void runsTemplateCustomizersInOrderWithoutLegacyBuilder() {
        List<String> calls = new ArrayList<>();
        senderRunner
                .withClassLoader(new FilteredClassLoader(URL_SENDER, WEB_CLIENT, LEGACY_BUILDER))
                .withPropertyValues(ENDPOINT + LOCAL_ENDPOINT)
                .withBean("last", ZipkinRestTemplateCustomizer.class, () -> template -> calls.add("last"))
                .withBean(FirstCustomizer.class, () -> new FirstCustomizer(calls))
                .run(context -> {
                    assertThat(context).hasSingleBean(ZipkinRestTemplateSender.class);
                    assertThat(calls).containsExactly("first", "last");
                });
    }

    @Order(1)
    static class FirstCustomizer implements ZipkinRestTemplateCustomizer {
        private final List<String> calls;

        FirstCustomizer(List<String> calls) {
            this.calls = calls;
        }

        @Override
        public void customize(RestTemplate restTemplate) {
            calls.add("first");
        }
    }

    @Test
    void runsLegacyBuilderBeforeTemplateCustomizers() {
        List<String> calls = new ArrayList<>();
        senderRunner
                .withClassLoader(new FilteredClassLoader(URL_SENDER, WEB_CLIENT))
                .withPropertyValues(ENDPOINT + LOCAL_ENDPOINT)
                .withBean(ZipkinRestTemplateBuilderCustomizer.class, () -> builder -> {
                    calls.add("builder");
                    return builder;
                })
                .withBean(ZipkinRestTemplateCustomizer.class, () -> template -> calls.add("template"))
                .run(context -> {
                    assertThat(context).hasSingleBean(ZipkinRestTemplateSender.class);
                    assertThat(calls).containsExactly("builder", "template");
                });
    }

    @Test
    void createsRestTemplateSenderWithTimeoutsBeyondIntegerRange() {
        senderRunner
                .withClassLoader(new FilteredClassLoader(URL_SENDER, WEB_CLIENT, LEGACY_BUILDER))
                .withPropertyValues(
                        ENDPOINT + LOCAL_ENDPOINT,
                        DUBBO_TRACING_ZIPKIN_CONFIG_PREFIX + ".connect-timeout=2147483648ms",
                        DUBBO_TRACING_ZIPKIN_CONFIG_PREFIX + ".read-timeout=30d")
                .run(context -> assertThat(context).hasSingleBean(ZipkinRestTemplateSender.class));
    }

    @Test
    void capsTimeoutsBeforeConvertingToMilliseconds() {
        assertThat(ZipkinConfigurations.timeoutMillis(Duration.ZERO)).isZero();
        assertThat(ZipkinConfigurations.timeoutMillis(Duration.ofSeconds(3))).isEqualTo(3000);
        Duration limit = Duration.ofMillis(Integer.MAX_VALUE);
        assertThat(ZipkinConfigurations.timeoutMillis(limit)).isEqualTo(Integer.MAX_VALUE);
        assertThat(ZipkinConfigurations.timeoutMillis(limit.plusMillis(1))).isEqualTo(Integer.MAX_VALUE);
        assertThat(ZipkinConfigurations.timeoutMillis(Duration.ofSeconds(Long.MAX_VALUE)))
                .isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    void rejectsNegativeTimeouts() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ZipkinConfigurations.timeoutMillis(Duration.ofMillis(-1)))
                .withMessageContaining("Zipkin timeout");
    }

    @Test
    void prefersUrlConnectionWhenLegacyBuilderIsMissing() {
        senderRunner
                .withClassLoader(new FilteredClassLoader(LEGACY_BUILDER))
                .withPropertyValues(ENDPOINT + LOCAL_ENDPOINT)
                .run(context -> {
                    assertThat(context).hasSingleBean(Sender.class);
                    assertThat(context.getBean(Sender.class)).isInstanceOf(URLConnectionSender.class);
                });
    }

    @Test
    void prefersWebClientAndForwardsZipkinHeaders() {
        AtomicReference<HttpHeaders> headers = new AtomicReference<>();
        senderRunner
                .withClassLoader(new FilteredClassLoader(URL_SENDER, LEGACY_BUILDER))
                .withPropertyValues(ENDPOINT + LOCAL_ENDPOINT)
                .withBean(
                        ZipkinWebClientBuilderCustomizer.class,
                        () -> builder -> builder.clientConnector(mock(ClientHttpConnector.class))
                                .exchangeFunction(request -> {
                                    headers.set(request.headers());
                                    return Mono.just(ClientResponse.create(HttpStatus.ACCEPTED)
                                            .build());
                                }))
                .run(context -> {
                    assertThat(context).hasSingleBean(Sender.class);
                    Sender sender = context.getBean(Sender.class);
                    assertThat(sender).isInstanceOf(ZipkinWebClientSender.class);
                    sender.sendSpans(Collections.emptyList()).execute();
                    assertThat(headers.get().getFirst("b3")).isEqualTo("0");
                    assertThat(headers.get().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
                });
    }

    @Test
    void backsOffForUserDefinedSender() {
        Sender custom = new ZipkinRestTemplateSender(LOCAL_ENDPOINT, new RestTemplate());
        senderRunner
                .withClassLoader(new FilteredClassLoader(URL_SENDER, WEB_CLIENT, LEGACY_BUILDER))
                .withPropertyValues(ENDPOINT + LOCAL_ENDPOINT)
                .withBean(Sender.class, () -> custom)
                .run(context -> {
                    assertThat(context).hasSingleBean(Sender.class);
                    assertThat(context.getBean(Sender.class)).isSameAs(custom);
                });
    }

    @Test
    void doesNotCreateSenderWithoutEndpoint() {
        contextRunner
                .withClassLoader(new FilteredClassLoader(URL_SENDER, WEB_CLIENT, LEGACY_BUILDER))
                .run(context -> assertThat(context).doesNotHaveBean(Sender.class));
    }
}

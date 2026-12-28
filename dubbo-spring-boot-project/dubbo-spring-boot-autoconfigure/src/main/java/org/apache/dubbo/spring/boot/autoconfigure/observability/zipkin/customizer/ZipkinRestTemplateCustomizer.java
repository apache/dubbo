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
package org.apache.dubbo.spring.boot.autoconfigure.observability.zipkin.customizer;

import org.springframework.web.client.RestTemplate;

/**
 * Customizes the RestTemplate that Dubbo uses to publish spans to Zipkin.
 * Beans run in order after Dubbo applies the timeouts and any builder customizers.
 *
 * <p>On Spring Boot 4, register a bean like the following to use the relocated
 * builder without replacing the request factory configured with Dubbo's timeouts:
 * <pre>{@code
 * @Bean
 * ZipkinRestTemplateCustomizer zipkinHeaders() {
 *     return new org.springframework.boot.restclient.RestTemplateBuilder()
 *             .detectRequestFactory(false)
 *             .defaultHeader("X-Service", "orders")::configure;
 * }
 * }</pre>
 */
@FunctionalInterface
public interface ZipkinRestTemplateCustomizer {

    void customize(RestTemplate restTemplate);
}

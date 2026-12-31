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

import org.springframework.boot.web.client.RestTemplateBuilder;

/**
 * Callback interface that can be implemented by beans wishing to customize the
 * {@link RestTemplateBuilder} used to send spans to Zipkin.
 *
 * <p>This callback depends on the Spring Boot 2/3 builder and is not invoked
 * on Spring Boot 4, where the builder moved to a different package.
 * Use {@link ZipkinRestTemplateCustomizer} to customize the template across versions.
 *
 * @since 3.2.0
 */
@FunctionalInterface
public interface ZipkinRestTemplateBuilderCustomizer {

    /**
     * Customize the rest template builder.
     *
     * @param restTemplateBuilder the {@code RestTemplateBuilder} to customize
     * @return the customized {@code RestTemplateBuilder}
     */
    RestTemplateBuilder customize(RestTemplateBuilder restTemplateBuilder);
}

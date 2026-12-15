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
package org.apache.dubbo.tracing.filter;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.Filter;
import org.apache.dubbo.rpc.cluster.filter.ClusterFilter;
import org.apache.dubbo.rpc.model.ApplicationModel;

import org.junit.jupiter.api.Test;

import static org.apache.dubbo.common.constants.CommonConstants.CONSUMER;
import static org.apache.dubbo.common.constants.CommonConstants.PROVIDER;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that tracing filters are discovered by the default SPI activation path.
 *
 * Added 2026-12-15.
 */
class ObservationFilterActivationTest {

    private static final URL URL_WITHOUT_EXPLICIT_FILTERS = URL.valueOf("tri://127.0.0.1:20880/org.example.Echo");

    @Test
    void activatesReceiverWithMicrometerOnClasspath() {
        assertTrue(
                ApplicationModel.defaultModel()
                        .getDefaultModule()
                        .getExtensionLoader(Filter.class)
                        .getActivateExtension(URL_WITHOUT_EXPLICIT_FILTERS, "service.filter", PROVIDER)
                        .stream()
                        .anyMatch(ObservationReceiverFilter.class::isInstance),
                "The provider tracing filter should be activated without explicit configuration");
    }

    @Test
    void activatesSenderWithMicrometerOnClasspath() {
        assertTrue(
                ApplicationModel.defaultModel()
                        .getDefaultModule()
                        .getExtensionLoader(ClusterFilter.class)
                        .getActivateExtension(URL_WITHOUT_EXPLICIT_FILTERS, "reference.filter", CONSUMER)
                        .stream()
                        .anyMatch(ObservationSenderFilter.class::isInstance),
                "The consumer tracing filter should be activated without explicit configuration");
    }
}

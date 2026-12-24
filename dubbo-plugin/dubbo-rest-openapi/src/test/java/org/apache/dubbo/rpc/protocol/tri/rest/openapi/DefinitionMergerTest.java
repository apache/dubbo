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
package org.apache.dubbo.rpc.protocol.tri.rest.openapi;

import org.apache.dubbo.remoting.http12.rest.OpenAPIRequest;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.protocol.tri.rest.openapi.model.OpenAPI;
import org.apache.dubbo.rpc.protocol.tri.rest.openapi.model.SecurityRequirement;
import org.apache.dubbo.rpc.protocol.tri.rest.openapi.model.SecurityScheme;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Unit tests for {@link DefinitionMerger} verifying OpenAPI security configuration parsing.
 *
 * @date 2026-12-19
 */
class DefinitionMergerTest {

    private static final String SECURITY_SCHEME_KEY = "dubbo.protocol.triple.rest.openapi.security-scheme";
    private static final String SECURITY_KEY = "dubbo.protocol.triple.rest.openapi.security";

    private FrameworkModel frameworkModel;

    @AfterEach
    void tearDown() {
        System.clearProperty(SECURITY_SCHEME_KEY);
        System.clearProperty(SECURITY_KEY);
        if (frameworkModel != null) {
            frameworkModel.destroy();
            frameworkModel = null;
        }
    }

    @Test
    void applyConfigParsesSecurityWhenSecuritySchemeIsAbsent() {
        System.setProperty(SECURITY_KEY, "[{\"requirements\":{\"bearerAuth\":[\"read\",\"write\"]}}]");

        frameworkModel = new FrameworkModel();
        DefinitionMerger merger = new DefinitionMerger(frameworkModel);

        OpenAPI target = merger.merge(Collections.<OpenAPI>emptyList(), new OpenAPIRequest());

        assertNull(target.getComponents().getSecuritySchemes());
        List<SecurityRequirement> security = target.getSecurity();
        assertNotNull(security);
        assertEquals(1, security.size());
        Map<String, List<String>> requirements = security.get(0).getRequirements();
        assertNotNull(requirements);
        assertEquals(Arrays.asList("read", "write"), requirements.get("bearerAuth"));
    }

    @Test
    void applyConfigParsesSecurityAndSecuritySchemeIndependently() {
        System.setProperty(SECURITY_SCHEME_KEY, "{\"bearerAuth\":{\"type\":\"HTTP\",\"scheme\":\"bearer\"}}");
        System.setProperty(SECURITY_KEY, "[{\"requirements\":{\"bearerAuth\":[]}}]");

        frameworkModel = new FrameworkModel();
        DefinitionMerger merger = new DefinitionMerger(frameworkModel);

        OpenAPI target = merger.merge(Collections.<OpenAPI>emptyList(), new OpenAPIRequest());

        Map<String, SecurityScheme> schemes = target.getComponents().getSecuritySchemes();
        assertNotNull(schemes);
        SecurityScheme bearerScheme = schemes.get("bearerAuth");
        assertNotNull(bearerScheme);
        assertEquals(SecurityScheme.Type.HTTP, bearerScheme.getType());
        assertEquals("bearer", bearerScheme.getScheme());

        List<SecurityRequirement> security = target.getSecurity();
        assertNotNull(security);
        assertEquals(1, security.size());
        Map<String, List<String>> requirements = security.get(0).getRequirements();
        assertNotNull(requirements);
        assertEquals(Collections.emptyList(), requirements.get("bearerAuth"));
    }

    @Test
    void defaultOpenAPIServiceAppliesConfiguredSecurity() {
        System.setProperty(
                SECURITY_SCHEME_KEY, "{\"apiKeyAuth\":{\"type\":\"APIKEY\",\"name\":\"X-API-Key\",\"in\":\"HEADER\"}}");
        System.setProperty(SECURITY_KEY, "[{\"requirements\":{\"apiKeyAuth\":[\"admin\"]}}]");

        frameworkModel = new FrameworkModel();
        DefaultOpenAPIService service = new DefaultOpenAPIService(frameworkModel);

        OpenAPI openAPI = service.getOpenAPI(new OpenAPIRequest());

        Map<String, SecurityScheme> schemes = openAPI.getComponents().getSecuritySchemes();
        assertNotNull(schemes);
        SecurityScheme apiKeyScheme = schemes.get("apiKeyAuth");
        assertNotNull(apiKeyScheme);
        assertEquals(SecurityScheme.Type.APIKEY, apiKeyScheme.getType());
        assertEquals("X-API-Key", apiKeyScheme.getName());
        assertEquals(SecurityScheme.In.HEADER, apiKeyScheme.getIn());

        List<SecurityRequirement> security = openAPI.getSecurity();
        assertNotNull(security);
        assertEquals(1, security.size());
        Map<String, List<String>> requirements = security.get(0).getRequirements();
        assertNotNull(requirements);
        assertEquals(Collections.singletonList("admin"), requirements.get("apiKeyAuth"));
    }
}

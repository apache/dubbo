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
package org.apache.dubbo.registry.client;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TripleMediaCapabilitiesTest {
    private final Map<String, String> params = new HashMap<>();

    private static boolean supports(Map<String, String> params, String method, String request, boolean http1) {
        return new TripleMediaCapabilities(method, request, http1).supports(params);
    }

    @Test
    void reusesOnlyRequestKeysAcrossReplicasAndReexports() {
        TripleMediaCapabilities media = new TripleMediaCapabilities("say", "application/grpc+json", false);
        params.put("tri.content-types", " application/grpc , APPLICATION/GRPC+JSON ");
        assertTrue(media.supports(params));
        params.put("Say.tri.content-types.h2", "application/grpc+json-extra");
        assertFalse(media.supports(params));
        params.put("Say.tri.content-types.h2", "application/grpc+json");
        assertTrue(media.supports(params));
        params.clear();
        assertFalse(media.supports(params));
    }

    @Test
    void extensionsRequireSeparateDeclarationsAndTheRequestedHttpVersion() {
        String fixed = "application/triple+hessian2";
        String custom = "application/vnd.triple.sample";
        params.put("tri.content-types", "application/triple+wrapper");
        params.put("tri.serializations", "hessian2");
        assertFalse(supports(params, "say", fixed, false));
        params.put("tri.content-types", fixed + "," + custom);
        assertTrue(supports(params, "say", fixed, false));
        params.remove("tri.serializations");
        assertFalse(supports(params, "say", fixed, false));
        assertTrue(supports(params, "say", custom, false));
        assertFalse(supports(params, "say", custom, true));
        params.put("tri.content-types.h1", custom);
        assertTrue(supports(params, "say", custom, true));
        assertFalse(supports(params, "say", "application/vnd.triple.other", true));
    }

    @Test
    void missingCapabilitiesPreserveOnlyKnownLegacyCalls() {
        assertTrue(supports(null, "say", null, false));
        assertTrue(supports(params, "say", "application/grpc", false));
        assertFalse(supports(params, "say", "application/grpc+json", false));
        assertFalse(supports(params, "say", "application/proto", false));
        assertFalse(supports(params, "say", "application/triple+wrapper", false));
    }

    @Test
    void intersectVersionAndWireMethodWithService() {
        params.put("tri.content-types", "application/grpc,application/json,application/proto");
        params.put("tri.content-types.h2", "application/grpc+proto,application/proto");
        params.put("tri.content-types.h1", "application/json");
        params.put("Say.tri.content-types", "application/json");
        params.put("Say.tri.content-types.h1", "application/json");
        assertFalse(supports(params, "say", null, false));
        assertFalse(supports(params, "say", "application/json", false));
        assertTrue(supports(params, "say", "application/json", true));
        assertTrue(supports(params, "other", "application/grpc+proto", false));
        assertFalse(supports(params, "other", "application/proto", true));
        params.put("tri.http1.port", "65536");
        assertFalse(supports(params, "say", "application/json", true));
    }

    @Test
    void wrapperRequiresCompatibleSerialization() {
        String wrapper = "application/triple+wrapper";
        params.put("tri.content-types", wrapper);
        assertFalse(supports(params, "say", wrapper, false));
        params.put("tri.serializations", "hessian4");
        assertTrue(supports(params, "say", wrapper + "; serialization=hessian2", false));
        params.put("say.tri.serializations", "other");
        assertFalse(supports(params, "say", wrapper, false));
    }
}

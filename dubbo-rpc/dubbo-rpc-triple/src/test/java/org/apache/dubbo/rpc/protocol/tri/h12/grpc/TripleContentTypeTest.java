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
package org.apache.dubbo.rpc.protocol.tri.h12.grpc;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.remoting.http12.exception.UnsupportedMediaTypeException;
import org.apache.dubbo.rpc.protocol.tri.TripleContentType;

import java.util.Collections;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TripleContentTypeTest {
    private final URL service = URL.valueOf("tri://localhost:20880/Test");

    @Test
    void explicitWrapperRequiresOptInAndHessian() {
        String wrapper = "application/triple+wrapper";
        assertThrows(UnsupportedMediaTypeException.class, () -> TripleContentType.inbound(service, "say", wrapper));
        URL enabled = service.addParameter(TripleContentType.ACCEPTED_TYPES, wrapper);
        for (String suffix : new String[] {"", "; serialization=hessian2", "; Serialization = \"HESSIAN4\""}) {
            assertEquals(TripleContentType.WRAPPER, TripleContentType.inbound(enabled, "say", wrapper + suffix));
            assertEquals(TripleContentType.WRAPPER, TripleContentType.outbound(service, "say", wrapper + suffix));
        }
        for (String suffix : new String[] {
            "; serialization=other",
            "; serialization=hessian2; serialization=hessian2",
            "; charset=utf8",
            "; serialization=hessian2\r\n"
        }) {
            assertNull(TripleContentType.parse(wrapper + suffix));
            assertThrows(
                    IllegalArgumentException.class, () -> TripleContentType.outbound(service, "say", wrapper + suffix));
        }
    }

    @Test
    void hessianMediaRequiresItsOwnDeclaration() {
        String fixed = "application/triple+hessian2";
        URL wrapperOnly = service.addParameter(TripleContentType.ACCEPTED_TYPES, "application/triple+wrapper");
        assertThrows(UnsupportedMediaTypeException.class, () -> TripleContentType.inbound(wrapperOnly, "say", fixed));
        URL enabled = service.addParameter(TripleContentType.ACCEPTED_TYPES, fixed);
        assertEquals(TripleContentType.HESSIAN2, TripleContentType.inbound(enabled, "say", fixed));
        assertThrows(
                UnsupportedMediaTypeException.class,
                () -> TripleContentType.inbound(enabled, "say", "application/triple+wrapper"));
        assertNull(TripleContentType.parse(fixed + ";serialization=hessian2"));
        assertNull(TripleContentType.parse("application/hessian2"));
    }

    @Test
    void customCodecNamesAreBoundedAndRequireLocalRegistration() {
        String type = "application/vnd.triple.sample";
        TripleContentType media = TripleContentType.parse(type);
        assertEquals(media, TripleContentType.parse(" Application/Vnd.Triple.Sample "));
        assertNull(TripleContentType.parseGrpc(type));
        assertThrows(IllegalArgumentException.class, () -> media.codec(service));
        URL allowed = service.addParameter(TripleContentType.ACCEPTED_TYPES, type + ",application/json")
                .addParameter("echo.tri.content-types", type);
        assertEquals(Collections.singleton(media), TripleContentType.allowed(allowed, "echo"));
        assertThrows(
                IllegalArgumentException.class,
                () -> TripleContentType.allowed(
                        allowed.addParameter("other.tri.content-types", "application/vnd.triple.other"), "other"));
        for (String invalid : new String[] {
            "",
            "0x",
            "a/b",
            "a.b",
            "sample;charset=utf8",
            "a,b",
            "abcde1234567890123456789012345678901234567890123456789"
        }) {
            assertNull(TripleContentType.parse("application/vnd.triple." + invalid));
        }
    }

    @Test
    void acceptOnlySupportedGrpcFrameFormats() {
        assertEquals(TripleContentType.PROTO, TripleContentType.parse("application/grpc"));
        assertEquals(TripleContentType.PROTO, TripleContentType.parse("Application/GRPC+PROTO"));
        assertEquals(TripleContentType.JSON, TripleContentType.parse("Application/Grpc+Json ; charset = \"UTF-8\""));
        assertEquals(TripleContentType.JSON, TripleContentType.parse("application/grpc+json;charset=utf8"));
        assertNull(TripleContentType.parse(null));
        for (String invalid : new String[] {
            "application/json; charset=gbk",
            "application/proto; charset=utf8",
            "application/grpc-web",
            "application/grpcjunk",
            "application/grpc+json; charset=GBK",
            "application/grpc+proto; charset=UTF-8",
            "application/grpc+json;charset=utf8;charset=utf8",
            "application/grpc+proto,application/grpc+json"
        }) {
            assertNull(TripleContentType.parse(invalid), invalid);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> TripleContentType.outbound(
                            service.addParameter(TripleContentType.REQUEST_TYPE, invalid), "say"));
        }
    }

    @Test
    void enableStrictDecodingOnlyForConfiguredProviders() {
        String json = "application/grpc+json";
        assertEquals(TripleContentType.PROTO, TripleContentType.inbound(service, "say", json));
        URL strict = service.addParameter(TripleContentType.ACCEPTED_TYPES, "application/grpc+proto, " + json)
                .addParameter("say." + TripleContentType.ACCEPTED_TYPES, json);
        assertEquals(TripleContentType.PROTO, TripleContentType.inbound(strict, "echo", "application/grpc"));
        assertEquals(TripleContentType.JSON, TripleContentType.inbound(strict, "echo", json));
        assertThrows(
                UnsupportedMediaTypeException.class,
                () -> TripleContentType.inbound(strict, "say", "application/grpc"));
        assertThrows(
                UnsupportedMediaTypeException.class,
                () -> TripleContentType.inbound(strict, "echo", "application/grpc-other"));
    }

    @Test
    void restrictBareHttpAcrossScopesAndKeepOverridesLocal() {
        URL url = service.addParameter(
                        "tri.protocol.content-types", "application/grpc,application/json,application/proto")
                .addParameter("tri.provider.content-types", "application/json,application/proto")
                .addParameter(TripleContentType.ACCEPTED_TYPES, "application/proto,application/grpc")
                .addParameter(TripleContentType.REQUEST_TYPE, "application/json")
                .addParameter("say." + TripleContentType.REQUEST_TYPE, "application/proto");
        assertEquals(Collections.singleton(TripleContentType.HTTP_PROTO), TripleContentType.allowed(url, "say"));
        assertThrows(
                IllegalArgumentException.class,
                () -> TripleContentType.allowed(
                        url.addParameter("say." + TripleContentType.ACCEPTED_TYPES, "application/json"), "say"));
        assertEquals("method", TripleContentType.source(url, "say", null));
        assertEquals("call", TripleContentType.source(url, "say", "application/json"));
        assertEquals(TripleContentType.HTTP_JSON, TripleContentType.outbound(url, "say", "application/json"));
        assertEquals(TripleContentType.HTTP_PROTO, TripleContentType.outbound(url, "say"));
        assertEquals(TripleContentType.HTTP_JSON, TripleContentType.outbound(url, "echo"));
    }

    @Test
    void methodOverridesServiceWithoutChangingDefault() {
        assertEquals(TripleContentType.LEGACY, TripleContentType.outbound(service, "say"));
        URL consumer = service.addParameter(TripleContentType.REQUEST_TYPE, "application/grpc+json")
                .addParameter("say." + TripleContentType.REQUEST_TYPE, "application/grpc");
        assertEquals(TripleContentType.JSON, TripleContentType.outbound(consumer, "echo"));
        assertEquals(TripleContentType.JSON, TripleContentType.outbound(consumer, "say", "application/grpc+json"));
        assertEquals(TripleContentType.PROTO, TripleContentType.outbound(consumer, "say"));
        TripleContentType.PROTO.validateAttachments(Collections.singletonMap("Content-Type", "application/grpc"));
        assertThrows(
                IllegalArgumentException.class,
                () -> TripleContentType.JSON.validateAttachments(
                        Collections.singletonMap("Content-Type", "application/grpc+proto")));
        URL narrow = service.addParameter(TripleContentType.ACCEPTED_TYPES, "application/grpc")
                .addParameter("say." + TripleContentType.ACCEPTED_TYPES, "application/grpc+json");
        assertThrows(
                IllegalArgumentException.class,
                () -> TripleContentType.inbound(narrow, "say", "application/grpc+json"));
    }
}

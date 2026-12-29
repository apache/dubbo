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
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.ReflectionMethodDescriptor;
import org.apache.dubbo.rpc.model.ReflectionServiceDescriptor;
import org.apache.dubbo.rpc.protocol.tri.TripleContentType;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaJsonPackableMethodTest {
    interface Catalog {
        List<Item> items(List<Item> values);

        void ping();

        String find(long id);

        String find(String name);
    }

    public static class Item {
        public long id;
    }

    private PackableMethod codec(String name, Class<?>... arguments) throws Exception {
        return JavaJsonPackableMethod.create(
                new ReflectionMethodDescriptor(Catalog.class.getMethod(name, arguments)),
                FrameworkModel.defaultModel());
    }

    private ByteArrayInputStream body(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void preserveDeclaredListElementsAndLargeIntegers() throws Exception {
        PackableMethod codec = codec("items", List.class);
        Object[] request = (Object[]) codec.parseRequest(body("[{\"id\":\"9007199254740993\"}]"));
        assertEquals(1, request.length);
        Item first = (Item) ((List<?>) request[0]).get(0);
        assertEquals(9007199254740993L, first.id);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        codec.packResponse(Collections.singletonList(first), encoded);
        List<?> response = (List<?>) codec.parseResponse(new ByteArrayInputStream(encoded.toByteArray()));
        assertEquals(first.id, ((Item) response.get(0)).id);
    }

    @Test
    void voidAndArgumentCountUseAnExplicitJsonShape() throws Exception {
        PackableMethod codec = codec("ping");
        assertEquals(0, ((Object[]) codec.parseRequest(body("[]"))).length);
        assertThrows(IllegalArgumentException.class, () -> codec.parseRequest(body("[1]")));
        assertThrows(
                CharacterCodingException.class, () -> codec.parseRequest(new ByteArrayInputStream(new byte[] {-1})));
        assertNull(codec.parseResponse(body("null")));
        assertThrows(IllegalArgumentException.class, () -> codec.parseResponse(body("[]")));
    }

    @Test
    void exportOnlyEffectiveFormatsAndRejectAmbiguousJson() {
        ReflectionServiceDescriptor service = new ReflectionServiceDescriptor(Catalog.class);
        URL base = URL.valueOf("tri://localhost:50051/catalog");
        assertTrue(TripleContentType.capabilities(base, service, true).isEmpty());
        URL enabled = base.addParameter("tri.content-types", "application/grpc,application/json,application/grpc+json")
                .addParameter("tri.http1.port", "8100");
        Map<String, String> params = TripleContentType.capabilities(enabled, service, true);
        assertEquals(
                "application/grpc+json,application/grpc+proto,application/json", params.get("tri.content-types.h2"));
        assertEquals("application/grpc+proto,application/json", params.get("find.tri.content-types.h2"));
        assertEquals("8100", params.get("tri.http1.port"));
        assertFalse(TripleContentType.capabilities(enabled, service, false).containsKey("tri.http1.port"));
        assertThrows(
                IllegalArgumentException.class,
                () -> TripleContentType.capabilities(
                        base.addParameter("tri.content-types", "application/grpc+json"), service, true));
    }
}

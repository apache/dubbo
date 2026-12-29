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
package org.apache.dubbo.rpc.protocol.tri;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.utils.IOUtils;
import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.remoting.http12.exception.DecodeException;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.ProviderModel;
import org.apache.dubbo.rpc.model.ReflectionMethodDescriptor;
import org.apache.dubbo.rpc.model.ReflectionServiceDescriptor;
import org.apache.dubbo.rpc.model.ServiceMetadata;
import org.apache.dubbo.rpc.protocol.tri.compressor.Identity;
import org.apache.dubbo.rpc.protocol.tri.h12.grpc.GrpcCompositeCodec;
import org.apache.dubbo.rpc.protocol.tri.h12.grpc.ProtoJsonPackableMethod;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import io.netty.handler.codec.http2.Http2Headers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Shared with dubbo-js/packages/dubbo-node-test/java/content-type-vectors.json. */
class TripleWireCompatibilityTest {
    private static Map<String, String> wire;
    private final FrameworkModel framework = new FrameworkModel();
    private final URL url = URL.valueOf("tri://localhost:20880/Test?serialization=hessian2")
            .setScopeModel(framework.newApplication().getDefaultModule())
            .setServiceModel(new ProviderModel(
                    "Test",
                    this,
                    new ReflectionServiceDescriptor(Methods.class),
                    new ServiceMetadata(),
                    Methods.class.getClassLoader()));

    interface Methods {
        EnumValueDescriptorProto unary(EnumValueDescriptorProto request);

        String describe(String name, int count);
    }

    @BeforeAll
    static void loadVectors() throws Exception {
        try (InputStream in = TripleWireCompatibilityTest.class.getResourceAsStream("/content-type-vectors.json")) {
            assertNotNull(in);
            byte[] bytes = IOUtils.toByteArray(in);
            assertArrayEquals(
                    hex("8d7a404b65fe5e51eb1f803e4c51950a38cc9a650e80420405e8287c64a8695d"),
                    MessageDigest.getInstance("SHA-256").digest(bytes));
            wire = JsonUtils.toJavaObject(new String(bytes, StandardCharsets.UTF_8), Map.class);
            assertEquals("1", wire.get("format"));
        }
    }

    @AfterEach
    void destroy() {
        framework.destroy();
    }

    @Test
    void extensionMediaNamesAreDistinctFromTheDefaultAndFromEachOther() {
        assertEquals(TripleContentType.WRAPPER, TripleContentType.parseGrpc(wire.get("wrapperContentType")));
        assertEquals(TripleContentType.HESSIAN2, TripleContentType.parseGrpc(wire.get("fixedHessianContentType")));
        TripleContentType extension = TripleContentType.parse(wire.get("codecContentType"));
        assertNotNull(extension);
        assertTrue(extension.isCustom());
        assertTrue(extension.isHttp());
        assertEquals(wire.get("codecContentType"), extension.mediaType().getName());
    }

    @Test
    void protobufAndHessianUseTheSameDefaultMediaType() throws Exception {
        assertHeaders(
                new ReflectionMethodDescriptor(Methods.class.getMethod("unary", EnumValueDescriptorProto.class)),
                wire.get("service"));
        assertHeaders(describe(), wire.get("legacy"));
    }

    private void assertHeaders(MethodDescriptor method, String service) {
        RequestMetadata request = new RequestMetadata();
        request.method = method;
        request.scheme = TripleConstants.HTTP_SCHEME;
        request.service = service;
        request.address = url.getAddress();
        request.group = wire.get("group");
        request.version = wire.get("version");
        request.compressor = Identity.IDENTITY;
        Http2Headers headers = request.toHeaders();
        assertEquals(wire.get("contentType"), headers.get("content-type").toString());
        assertEquals(
                "/" + service + "/" + method.getMethodName(), headers.path().toString());
        assertEquals(request.group, headers.get("tri-service-group").toString());
        assertEquals(request.version, headers.get("tri-service-version").toString());
        assertEquals("trailers", headers.get("te").toString());
    }

    @Test
    void idlUsesBareProtobufInsideTheGrpcFrame() throws Exception {
        // Same field numbers and wire types as Payload { string text = 1; int64 count = 2; } for this sample.
        EnumValueDescriptorProto value =
                EnumValueDescriptorProto.newBuilder().setName("OK").setNumber(7).build();
        MethodDescriptor method =
                new ReflectionMethodDescriptor(Methods.class.getMethod("unary", EnumValueDescriptorProto.class));
        PackableMethod client = ReflectionPackableMethod.init(method, url);
        assertFalse(client.needWrapper());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        client.packRequest(new Object[] {value}, out);
        assertArrayEquals(hex(wire.get("proto")), out.toByteArray());
        assertArrayEquals(out.toByteArray(), message("protoFrame"));
        GrpcCompositeCodec provider = codec(method);
        assertEquals(
                value,
                provider.decode(
                        new ByteArrayInputStream(message("protoFrame")),
                        EnumValueDescriptorProto.class,
                        StandardCharsets.UTF_8));
        out.reset();
        provider.encode(out, value, StandardCharsets.UTF_8);
        assertArrayEquals(hex(wire.get("protoFrame")), out.toByteArray());
    }

    @Test
    void wrapperRoundTripsThroughBothJavaCodecs() throws Exception {
        MethodDescriptor method = describe();
        PackableMethod client = ReflectionPackableMethod.init(method, url);
        assertTrue(client.needWrapper());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Object[] arguments = {"Ada", 3};
        client.packRequest(arguments, out);
        assertArrayEquals(message("wrapperFrame"), out.toByteArray());
        GrpcCompositeCodec provider = codec(method);
        assertArrayEquals(
                arguments,
                provider.decode(
                        new ByteArrayInputStream(message("wrapperFrame")),
                        method.getParameterClasses(),
                        StandardCharsets.UTF_8));
        out.reset();
        provider.encode(out, "Ada:3", StandardCharsets.UTF_8);
        assertArrayEquals(hex(wire.get("wrapperReplyFrame")), out.toByteArray());
        assertEquals("Ada:3", client.parseResponse(new ByteArrayInputStream(message("wrapperReplyFrame"))));
    }

    @Test
    void concurrentWrapperCallsKeepTheirOwnSerializationTag() throws Exception {
        MethodDescriptor method = describe();
        GrpcCompositeCodec first = codec(method);
        GrpcCompositeCodec second = codec(method);
        byte[] original = message("wrapperFrame");
        byte[] alias = original.clone();
        // Hessian2 and the historical Hessian4 spelling are both accepted on input.
        alias[9] = '2';
        first.decode(new ByteArrayInputStream(original), method.getParameterClasses(), StandardCharsets.UTF_8);
        second.decode(new ByteArrayInputStream(alias), method.getParameterClasses(), StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        second.encode(out, "Ada:3", StandardCharsets.UTF_8);
        byte[] aliasReply = hex(wire.get("wrapperReplyFrame"));
        aliasReply[14] = '2';
        assertArrayEquals(aliasReply, out.toByteArray());
        out.reset();
        first.encode(out, "Ada:3", StandardCharsets.UTF_8);
        assertArrayEquals(hex(wire.get("wrapperReplyFrame")), out.toByteArray());
    }

    @Test
    void jsonUsesItsOwnCodecAndNeverFallsBackToBinary() throws Exception {
        MethodDescriptor method =
                new ReflectionMethodDescriptor(Methods.class.getMethod("unary", EnumValueDescriptorProto.class));
        GrpcCompositeCodec binary = codec(method);
        URL strict = url.addParameter(TripleContentType.ACCEPTED_TYPES, "application/grpc,application/grpc+json");
        GrpcCompositeCodec json = new GrpcCompositeCodec(strict, framework, "application/grpc+json");
        json.loadPackableMethod(method);
        assertEquals("application/grpc+json", json.mediaType().getName());
        EnumValueDescriptorProto value =
                EnumValueDescriptorProto.newBuilder().setName("OK").setNumber(7).build();
        ProtoJsonPackableMethod client = new ProtoJsonPackableMethod(method);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        client.packRequest(new Object[] {value}, out);
        assertEquals("{\"name\":\"OK\",\"number\":7}", out.toString("UTF-8"));
        assertEquals(
                value,
                json.decode(
                        new ByteArrayInputStream(out.toByteArray()),
                        EnumValueDescriptorProto.class,
                        StandardCharsets.UTF_8));
        assertThrows(
                DecodeException.class,
                () -> json.decode(
                        new ByteArrayInputStream(message("protoFrame")),
                        EnumValueDescriptorProto.class,
                        StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () -> new ProtoJsonPackableMethod(describe()));
        out.reset();
        json.encode(out, value, StandardCharsets.UTF_8);
        assertEquals(value, client.parseResponse(new ByteArrayInputStream(out.toByteArray(), 5, out.size() - 5)));
        out.reset();
        binary.encode(out, value, StandardCharsets.UTF_8);
        assertArrayEquals(hex(wire.get("protoFrame")), out.toByteArray());
    }

    private GrpcCompositeCodec codec(MethodDescriptor method) {
        GrpcCompositeCodec codec = new GrpcCompositeCodec(url, framework, wire.get("contentType"));
        codec.loadPackableMethod(method);
        return codec;
    }

    private static MethodDescriptor describe() throws Exception {
        return new ReflectionMethodDescriptor(
                Methods.class.getMethod(wire.get("legacyMethod"), String.class, int.class));
    }

    private static byte[] message(String name) {
        ByteBuffer frame = ByteBuffer.wrap(hex(wire.get(name)));
        assertEquals(0, frame.get());
        int length = frame.getInt();
        assertEquals(frame.remaining(), length);
        byte[] body = new byte[length];
        frame.get(body);
        return body;
    }

    private static byte[] hex(String text) {
        byte[] result = new byte[text.length() / 2];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) Integer.parseInt(text.substring(i * 2, i * 2 + 2), 16);
        }
        return result;
    }
}

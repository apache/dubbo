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
package org.apache.dubbo.xds.security;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.function.UnaryOperator;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.UnknownFieldSet;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.ApiVersion;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.GrpcService;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.http.ext_authz.v3.ExtAuthz;
import io.grpc.xds.shaded.io.envoyproxy.envoy.type.matcher.v3.MetadataMatcher;
import io.grpc.xds.shaded.io.envoyproxy.envoy.type.matcher.v3.StringMatcher;
import io.grpc.xds.shaded.io.envoyproxy.envoy.type.matcher.v3.ValueMatcher;
import io.grpc.xds.shaded.io.envoyproxy.envoy.type.v3.HttpStatus;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ExtAuthzPolicyTest {
    /*
     * External goldens generated in JDK21 JShell using the REAL unshaded api-1.0.45.jar
     * and protobuf-java-4.33.4.jar, with ExtAuthz/GrpcService/MetadataMatcher/ValueMatcher/
     * StringMatcher/HttpStatus generated builders, not a locally invented protobuf schema.
     * Mirrors Istio 1.31.1 extauthz.go:313-345,397-417 and builder.go's provider replacement.
     * CLOSED: EnvoyGrpc(cluster, authority), explicit Istio default 600s, V3, provider gate.
     * OPEN: same, failure_mode_allow=true, status_on_error=503.
     * GENERIC: generateGRPCConfig's initial istio-ext-authz prefix before provider replacement.
     * BODY: real optional with_request_body; deliberately unsupported even though Istio emits it.
     * Unshaded API is fixture/descriptor evidence only: no production or test dependency added.
     */
    private static final String CLOSED =
            "CmIKWwozb3V0Ym91bmR8OTAwMHx8ZXh0LWF1dGh6LnNlY3VyaXR5LnN2Yy5jbHVzdGVyLmxvY2FsEiRleHQtYXV0aHouc2VjdXJpdHkuc3ZjLmNsdXN0ZXIubG9jYWwaAwjYBGACcmoKF2Vudm95LmZpbHRlcnMuaHR0cC5yYmFjEiwKKmlzdGlvX2V4dF9hdXRoel9zaGFkb3dfZWZmZWN0aXZlX3BvbGljeV9pZBohGh8SHWlzdGlvLWV4dC1hdXRoei1ncnBjLXByb3ZpZGVy";
    private static final String OPEN =
            "CmIKWwozb3V0Ym91bmR8OTAwMHx8ZXh0LWF1dGh6LnNlY3VyaXR5LnN2Yy5jbHVzdGVyLmxvY2FsEiRleHQtYXV0aHouc2VjdXJpdHkuc3ZjLmNsdXN0ZXIubG9jYWwaAwjYBBABOgMI9wNgAnJqChdlbnZveS5maWx0ZXJzLmh0dHAucmJhYxIsCippc3Rpb19leHRfYXV0aHpfc2hhZG93X2VmZmVjdGl2ZV9wb2xpY3lfaWQaIRofEh1pc3Rpby1leHQtYXV0aHotZ3JwYy1wcm92aWRlcg==";
    private static final String GENERIC =
            "CmIKWwozb3V0Ym91bmR8OTAwMHx8ZXh0LWF1dGh6LnNlY3VyaXR5LnN2Yy5jbHVzdGVyLmxvY2FsEiRleHQtYXV0aHouc2VjdXJpdHkuc3ZjLmNsdXN0ZXIubG9jYWwaAwjYBGACclwKF2Vudm95LmZpbHRlcnMuaHR0cC5yYmFjEiwKKmlzdGlvX2V4dF9hdXRoel9zaGFkb3dfZWZmZWN0aXZlX3BvbGljeV9pZBoTGhESD2lzdGlvLWV4dC1hdXRoeg==";
    private static final String BODY =
            "CmIKWwozb3V0Ym91bmR8OTAwMHx8ZXh0LWF1dGh6LnNlY3VyaXR5LnN2Yy5jbHVzdGVyLmxvY2FsEiRleHQtYXV0aHouc2VjdXJpdHkuc3ZjLmNsdXN0ZXIubG9jYWwaAwjYBCoDCIAIYAJyagoXZW52b3kuZmlsdGVycy5odHRwLnJiYWMSLAoqaXN0aW9fZXh0X2F1dGh6X3NoYWRvd19lZmZlY3RpdmVfcG9saWN5X2lkGiEaHxIdaXN0aW8tZXh0LWF1dGh6LWdycGMtcHJvdmlkZXI=";

    @Test
    void compilesActualIstioShapeAndExternalGoldenWithoutExecution() {
        ExtAuthzPolicy policy = ExtAuthzPolicy.parse(any(bytes(CLOSED)));
        assertEquals("outbound|9000||ext-authz.security.svc.cluster.local", policy.getClusterName());
        assertEquals("ext-authz.security.svc.cluster.local", policy.getAuthority());
        assertEquals(Duration.ofSeconds(600), policy.getTimeout());
        assertEquals(ExtAuthzPolicy.DEFAULT_ISTIO_TIMEOUT, policy.getTimeout());
        assertFalse(policy.isFailureModeAllow());
        assertEquals(403, policy.getStatusOnError());
        ExtAuthzPolicy.MetadataGate gate = policy.getFilterEnabledMetadata().get();
        assertEquals("envoy.filters.http.rbac", gate.getNamespace());
        assertEquals("istio_ext_authz_shadow_effective_policy_id", gate.getKey());
        assertEquals("istio-ext-authz-grpc-provider", gate.getPolicyIdPrefix());
        // Independently reproduce the external unshaded builder bytes using the actual shaded API.
        assertArrayEquals(bytes(CLOSED), fixture().build().toByteArray());
        assertEquals(
                "istio-ext-authz",
                ExtAuthzPolicy.parse(bytes(GENERIC))
                        .getFilterEnabledMetadata()
                        .get()
                        .getPolicyIdPrefix());
        assertFalse(ExtAuthzPolicy.parse(
                        fixture().clearFilterEnabledMetadata().build().toByteArray())
                .getFilterEnabledMetadata()
                .isPresent());
        rejected(bytes(BODY));
    }

    @Test
    void crossChecksObservedUnshadedDescriptorSnapshotAgainstActualShadedSchema() {
        // These field-number/type/repeated tuples were read from api-1.0.45's descriptors.
        snapshot(
                ExtAuthz.getDescriptor(),
                "1:grpc_service:MESSAGE:false",
                "2:failure_mode_allow:BOOL:false",
                "3:http_service:MESSAGE:false",
                "5:with_request_body:MESSAGE:false",
                "7:status_on_error:MESSAGE:false",
                "9:filter_enabled:MESSAGE:false",
                "12:transport_api_version:ENUM:false",
                "14:filter_enabled_metadata:MESSAGE:false");
        snapshot(
                GrpcService.getDescriptor(),
                "1:envoy_grpc:MESSAGE:false",
                "2:google_grpc:MESSAGE:false",
                "3:timeout:MESSAGE:false",
                "5:initial_metadata:MESSAGE:true",
                "6:retry_policy:MESSAGE:false");
        snapshot(
                GrpcService.EnvoyGrpc.getDescriptor(),
                "1:cluster_name:STRING:false",
                "2:authority:STRING:false",
                "3:retry_policy:MESSAGE:false",
                "4:max_receive_message_length:MESSAGE:false");
        snapshot(
                MetadataMatcher.getDescriptor(),
                "1:filter:STRING:false",
                "2:path:MESSAGE:true",
                "3:value:MESSAGE:false",
                "4:invert:BOOL:false");
        snapshot(MetadataMatcher.PathSegment.getDescriptor(), "1:key:STRING:false");
        snapshot(ValueMatcher.getDescriptor(), "3:string_match:MESSAGE:false");
        snapshot(StringMatcher.getDescriptor(), "2:prefix:STRING:false", "6:ignore_case:BOOL:false");
        snapshot(HttpStatus.getDescriptor(), "1:code:ENUM:false");
        assertEquals(
                "envoy.extensions.filters.http.ext_authz.v3.ExtAuthz",
                ExtAuthz.getDescriptor().getFullName());
        assertEquals(2, ApiVersion.V3.getNumber());
    }

    @Test
    void failOpenRequiresExplicitLocalPermissionAndPreservesStatus() {
        rejected(bytes(OPEN));
        ExtAuthzPolicy open = ExtAuthzPolicy.parse(bytes(OPEN), ExtAuthzPolicy.FailureModePolicy.ALLOW_FAIL_OPEN);
        assertTrue(open.isFailureModeAllow());
        assertEquals(503, open.getStatusOnError());
        assertTrue(ExtAuthzPolicy.parse(any(bytes(OPEN)), ExtAuthzPolicy.FailureModePolicy.ALLOW_FAIL_OPEN)
                .isFailureModeAllow());
        assertFalse(ExtAuthzPolicy.parse(bytes(CLOSED), ExtAuthzPolicy.FailureModePolicy.ALLOW_FAIL_OPEN)
                .isFailureModeAllow());
        rejected(() -> ExtAuthzPolicy.parse(bytes(CLOSED), null));
        rejected(() -> ExtAuthzPolicy.parse(any(bytes(CLOSED)), null));
        // An encoded boolean must not smuggle non-boolean values into protobuf's truthiness.
        rejected(concat(bytes(CLOSED), number(2, 2)));
    }

    @Test
    void errorStatusesAreKnownErrorsNeverSuccessOrRedirect() {
        for (int status : new int[] {400, 401, 403, 429, 500, 503, 504, 511}) {
            ExtAuthz.Builder config =
                    fixture().setStatusOnError(HttpStatus.newBuilder().setCodeValue(status));
            assertEquals(
                    status, ExtAuthzPolicy.parse(config.build().toByteArray()).getStatusOnError());
        }
        for (int status : new int[] {0, 200, 302, 399, 499, 512, 599, 600, -1}) {
            rejected(fixture()
                    .setStatusOnError(HttpStatus.newBuilder().setCodeValue(status))
                    .build()
                    .toByteArray());
        }
        rejected(fixture()
                .setStatusOnError(HttpStatus.getDefaultInstance())
                .build()
                .toByteArray());
        ExtAuthzPolicy closed = ExtAuthzPolicy.parse(fixture()
                .setStatusOnError(HttpStatus.newBuilder().setCodeValue(503))
                .build()
                .toByteArray());
        assertFalse(closed.isFailureModeAllow());
        assertEquals(503, closed.getStatusOnError());
    }

    @Test
    void acceptsPositiveBoundedDurationsIncludingReal600SecondDefault() {
        for (Duration duration : new Duration[] {
            Duration.ofNanos(1), Duration.ofMillis(200), Duration.ofSeconds(600, 123), ExtAuthzPolicy.MAX_TIMEOUT
        }) {
            assertEquals(
                    duration,
                    ExtAuthzPolicy.parse(withTimeout(duration.getSeconds(), duration.getNano()))
                            .getTimeout());
        }
        for (long[] invalid : new long[][] {
            {0, 0}, {-1, 0}, {0, -1}, {1, -1}, {0, 1000000000L}, {3600, 1}, {3601, 0}, {Long.MAX_VALUE, 0}
        }) {
            rejected(withTimeout(invalid[0], (int) invalid[1]));
        }
        // Istio populates 600s. Absent raw Envoy timeout is not equivalent to Istio's default.
        rejected(fixture()
                .setGrpcService(fixture().getGrpcService().toBuilder().clearTimeout())
                .build()
                .toByteArray());
        rejected(wireAt(bytes(CLOSED), new int[] {1, 3}, d -> concat(d, number(2, 4294967296L))));
    }

    @Test
    void requiresExactlyOneEnvoyGrpcAndExplicitV3() {
        rejected(new byte[0]);
        rejected(fixture().clearGrpcService().build().toByteArray());
        rejected(fixture().clearTransportApiVersion().build().toByteArray());
        rejected(fixture().setTransportApiVersion(ApiVersion.V2).build().toByteArray());
        rejected(fixture().setTransportApiVersionValue(999).build().toByteArray());
        rejected(fixture()
                .setGrpcService(GrpcService.newBuilder()
                        .setTimeout(com.google.protobuf.Duration.newBuilder().setSeconds(600)))
                .build()
                .toByteArray());
        // Original-wire checking rejects duplicate singular targets, even identical values.
        rejected(wireAt(
                bytes(CLOSED),
                new int[] {1},
                g -> concat(g, blob(1, fixture().getGrpcService().getEnvoyGrpc().toByteArray()))));
        rejected(concat(bytes(CLOSED), blob(1, fixture().getGrpcService().toByteArray())));
        rejected(concat(bytes(CLOSED), number(12, ApiVersion.V3.getNumber())));
        rejected(concat(bytes(CLOSED), number(12, 4294967298L)));
    }

    @Test
    void targetNamesAreBoundedReferencesNotRawDialUrisOrCredentials() {
        for (String cluster : new String[] {"authz", "outbound|9000||authz.mesh.local", repeat('a', 1024)}) {
            assertEquals(
                    cluster,
                    ExtAuthzPolicy.parse(withTarget(cluster, "authz.mesh.local"))
                            .getClusterName());
        }
        for (String cluster : new String[] {
            "",
            " ",
            "https://authz.mesh.local",
            "dns:///authz.mesh.local",
            "unix:/tmp/authz",
            "user:secret@host",
            "authz\r\nheader",
            "authz/key",
            "authz?x=y",
            "授权",
            repeat('a', 1025)
        }) {
            rejected(withTarget(cluster, "authz.mesh.local"));
        }
        String maxHost = repeat('a', 63) + "." + repeat('b', 63) + "." + repeat('c', 63) + "." + repeat('d', 61);
        for (String authority : new String[] {"authz", "Ext-Authz.security.svc.cluster.local", maxHost}) {
            assertEquals(
                    authority,
                    ExtAuthzPolicy.parse(withTarget("authz", authority)).getAuthority());
        }
        for (String authority : new String[] {
            "",
            "https://authz.mesh.local",
            "authz.mesh.local:9000",
            "[::1]",
            "user:secret@authz",
            "authz/path",
            "authz?key=secret",
            "authz#fragment",
            "authz\n",
            "authz name",
            "*.mesh.local",
            "-authz",
            "authz-",
            "authz..mesh",
            "authz.",
            "authz_mesh",
            "授权.mesh",
            repeat('a', 64),
            maxHost + "x"
        }) {
            rejected(withTarget("authz", authority));
        }
    }

    @Test
    void gateIsOnlyTheObservedFixedRbacPathAndPrefixNotAttachmentVerification() {
        MetadataMatcher original = fixture().getFilterEnabledMetadata();
        rejected(withGate(
                original.toBuilder().setFilter("envoy.filters.network.rbac").build()));
        rejected(withGate(original.toBuilder().setFilter("request.headers").build()));
        rejected(withGate(original.toBuilder().clearPath().build()));
        rejected(withGate(original.toBuilder().addPath(original.getPath(0)).build()));
        rejected(withGate(original.toBuilder()
                .setPath(0, MetadataMatcher.PathSegment.newBuilder().setKey("authorization"))
                .build()));
        rejected(withGate(original.toBuilder().clearValue().build()));
        rejected(withGate(
                original.toBuilder().setValue(ValueMatcher.getDefaultInstance()).build()));
        rejected(withGate(original.toBuilder()
                .setValue(ValueMatcher.newBuilder().setPresentMatch(true))
                .build()));
        for (String prefix : new String[] {
            "",
            "istio",
            "istio-ext-authz-",
            "other-provider",
            "istio-ext-authz-provider/secret",
            "istio-ext-authz-" + repeat('a', 254)
        }) {
            rejected(withGate(original.toBuilder()
                    .setValue(ValueMatcher.newBuilder()
                            .setStringMatch(StringMatcher.newBuilder().setPrefix(prefix)))
                    .build()));
        }
        rejected(withGate(original.toBuilder()
                .setValue(ValueMatcher.newBuilder()
                        .setStringMatch(StringMatcher.newBuilder().setExact("istio-ext-authz-grpc-provider")))
                .build()));
        rejected(withGate(original.toBuilder().setInvert(true).build()));
        rejected(withGate(original.toBuilder()
                .setValue(ValueMatcher.newBuilder()
                        .setStringMatch(
                                original.getValue().getStringMatch().toBuilder().setIgnoreCase(true)))
                .build()));
    }

    @Test
    void rejectsEveryUnsupportedOptionIncludingExplicitFalseOrEmptyOriginalWire() {
        unsupported(
                ExtAuthz.getDescriptor(),
                new int[0],
                "grpc_service",
                "transport_api_version",
                "failure_mode_allow",
                "status_on_error",
                "filter_enabled_metadata");
        unsupported(GrpcService.getDescriptor(), new int[] {1}, "envoy_grpc", "timeout");
        unsupported(GrpcService.EnvoyGrpc.getDescriptor(), new int[] {1, 1}, "cluster_name", "authority");
        unsupported(MetadataMatcher.getDescriptor(), new int[] {14}, "filter", "path", "value");
        unsupported(ValueMatcher.getDescriptor(), new int[] {14, 3}, "string_match");
        unsupported(StringMatcher.getDescriptor(), new int[] {14, 3, 3}, "prefix");
        // HTTP/GoogleGrpc, body, credentials, initial metadata, retries, mutations, fractions,
        // arbitrary metadata contexts, peer certificates, header forwarding and ingest are all outside the model.
    }

    @Test
    void rejectsUnknownFieldsAtEverySupportedNestedMessageAndAnyEnvelope() {
        for (int[] path : new int[][] {{}, {1}, {1, 1}, {1, 3}, {14}, {14, 2}, {14, 3}, {14, 3, 3}}) {
            rejected(wireAt(bytes(CLOSED), path, b -> concat(b, number(999, 0))));
        }
        byte[] withStatus = fixture()
                .setStatusOnError(HttpStatus.newBuilder().setCodeValue(503))
                .build()
                .toByteArray();
        rejected(wireAt(withStatus, new int[] {7}, b -> concat(b, number(999, 0))));
        UnknownFieldSet unknown = UnknownFieldSet.newBuilder()
                .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(0).build())
                .build();
        rejected(() -> ExtAuthzPolicy.parse(
                any(bytes(CLOSED)).toBuilder().setUnknownFields(unknown).build()));
        rejected(() -> ExtAuthzPolicy.parse(any(bytes(CLOSED)).toBuilder()
                .setTypeUrl("type.googleapis.com/envoy.extensions.filters.network.ext_authz.v3.ExtAuthz")
                .build()));
        rejected(() -> ExtAuthzPolicy.parse(any(bytes(CLOSED)).toBuilder()
                .setTypeUrl("https://arbitrary/" + ExtAuthz.getDescriptor().getFullName())
                .build()));
    }

    @Test
    void malformedWireUtf8AndOversizeInputsHaveOneSafeFixedError() {
        rejected(() -> ExtAuthzPolicy.parse((Any) null));
        rejected(() -> ExtAuthzPolicy.parse((byte[]) null));
        rejected(new byte[ExtAuthzPolicy.MAX_CONFIG_BYTES + 1]);
        rejected(() -> ExtAuthzPolicy.parse(any(new byte[ExtAuthzPolicy.MAX_CONFIG_BYTES + 1])));
        rejected(withTarget(repeat('a', ExtAuthzPolicy.MAX_STRING_BYTES + 1), "authz"));
        rejected(Arrays.copyOf(bytes(CLOSED), bytes(CLOSED).length - 1));
        rejected(concat(bytes(CLOSED), new byte[] {0}));
        rejected(concat(bytes(CLOSED), new byte[] {(byte) 0x80}));
        rejected(concat(bytes(CLOSED), blob(12, new byte[0]))); // Wrong wire type for enum.
        rejected(wireAt(bytes(CLOSED), new int[] {1, 1}, b -> blob(1, new byte[] {(byte) 0xff})));
        rejected(concat(bytes(CLOSED), new byte[] {11, 12})); // Groups cannot replace grpc_service.
        rejected(wireAt(bytes(CLOSED), new int[] {1, 3}, b -> concat(b, number(1, 600))));
    }

    @Test
    void modelOwnsInputAndAllStateIsImmutable() {
        byte[] source = bytes(CLOSED);
        ExtAuthzPolicy policy = ExtAuthzPolicy.parse(source);
        Arrays.fill(source, (byte) 0);
        assertEquals("ext-authz.security.svc.cluster.local", policy.getAuthority());
        assertEquals(Duration.ofSeconds(600), policy.getTimeout());
        assertEquals(
                "istio-ext-authz-grpc-provider",
                policy.getFilterEnabledMetadata().get().getPolicyIdPrefix());
        for (Class<?> type : new Class<?>[] {ExtAuthzPolicy.class, ExtAuthzPolicy.MetadataGate.class}) {
            assertTrue(Modifier.isFinal(type.getModifiers()));
            Arrays.stream(type.getDeclaredFields())
                    .filter(f -> !Modifier.isStatic(f.getModifiers()))
                    .forEach(f ->
                            assertTrue(Modifier.isPrivate(f.getModifiers()) && Modifier.isFinal(f.getModifiers())));
        }
    }

    private static ExtAuthz.Builder fixture() {
        return ExtAuthz.newBuilder()
                .setGrpcService(GrpcService.newBuilder()
                        .setEnvoyGrpc(GrpcService.EnvoyGrpc.newBuilder()
                                .setClusterName("outbound|9000||ext-authz.security.svc.cluster.local")
                                .setAuthority("ext-authz.security.svc.cluster.local"))
                        .setTimeout(com.google.protobuf.Duration.newBuilder().setSeconds(600)))
                .setTransportApiVersion(ApiVersion.V3)
                .setFilterEnabledMetadata(MetadataMatcher.newBuilder()
                        .setFilter("envoy.filters.http.rbac")
                        .addPath(MetadataMatcher.PathSegment.newBuilder()
                                .setKey("istio_ext_authz_shadow_effective_policy_id"))
                        .setValue(ValueMatcher.newBuilder()
                                .setStringMatch(
                                        StringMatcher.newBuilder().setPrefix("istio-ext-authz-grpc-provider"))));
    }

    private static byte[] withTarget(String cluster, String authority) {
        return fixture()
                .setGrpcService(fixture().getGrpcService().toBuilder()
                        .setEnvoyGrpc(GrpcService.EnvoyGrpc.newBuilder()
                                .setClusterName(cluster)
                                .setAuthority(authority)))
                .build()
                .toByteArray();
    }

    private static byte[] withTimeout(long seconds, int nanos) {
        return fixture()
                .setGrpcService(fixture().getGrpcService().toBuilder()
                        .setTimeout(com.google.protobuf.Duration.newBuilder()
                                .setSeconds(seconds)
                                .setNanos(nanos)))
                .build()
                .toByteArray();
    }

    private static byte[] withGate(MetadataMatcher matcher) {
        return fixture().setFilterEnabledMetadata(matcher).build().toByteArray();
    }

    private static void snapshot(Descriptor descriptor, String... expected) {
        for (String tuple : expected) {
            int number = Integer.parseInt(tuple.substring(0, tuple.indexOf(':')));
            FieldDescriptor field = descriptor.findFieldByNumber(number);
            assertNotNull(field, descriptor.getFullName() + ":" + tuple);
            assertEquals(
                    tuple,
                    field.getNumber() + ":" + field.getName() + ":" + field.getType() + ":" + field.isRepeated());
        }
    }

    private static void unsupported(Descriptor schema, int[] path, String... allowed) {
        Set<String> names = new HashSet<>(Arrays.asList(allowed));
        for (FieldDescriptor field : schema.getFields()) {
            if (!names.contains(field.getName())) {
                byte[] encoded;
                switch (field.getType()) {
                    case MESSAGE:
                    case STRING:
                        encoded = blob(field.getNumber(), new byte[0]);
                        break;
                    case BOOL:
                    case UINT32:
                    case ENUM:
                        encoded = number(field.getNumber(), 0);
                        break;
                    default:
                        throw new AssertionError("Unhandled actual schema field: " + field.getFullName());
                }
                rejected(wireAt(bytes(CLOSED), path, node -> concat(node, encoded)));
            }
        }
    }

    private static byte[] wireAt(byte[] bytes, int[] path, UnaryOperator<byte[]> edit) {
        if (path.length == 0) {
            return edit.apply(bytes);
        }
        try {
            CodedInputStream input = CodedInputStream.newInstance(bytes);
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            boolean found = false;
            while (!input.isAtEnd()) {
                int start = input.getTotalBytesRead();
                int tag = input.readTag();
                if ((tag >>> 3) == path[0]) {
                    assertEquals(2, tag & 7);
                    byte[] node = input.readByteArray();
                    result.write(blob(path[0], wireAt(node, Arrays.copyOfRange(path, 1, path.length), edit)));
                    found = true;
                } else {
                    assertTrue(input.skipField(tag));
                    result.write(bytes, start, input.getTotalBytesRead() - start);
                }
            }
            assertTrue(found, "Missing golden path " + Arrays.toString(path));
            return result.toByteArray();
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }

    private static byte[] number(int field, long value) {
        try {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            CodedOutputStream output = CodedOutputStream.newInstance(result);
            output.writeInt64(field, value);
            output.flush();
            return result.toByteArray();
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }

    private static byte[] blob(int field, byte[] value) {
        try {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            CodedOutputStream output = CodedOutputStream.newInstance(result);
            output.writeByteArray(field, value);
            output.flush();
            return result.toByteArray();
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }

    private static byte[] concat(byte[] left, byte[] right) {
        byte[] result = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, result, left.length, right.length);
        return result;
    }

    private static String repeat(char value, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, value);
        return new String(chars);
    }

    private static byte[] bytes(String fixture) {
        return Base64.getDecoder().decode(fixture);
    }

    private static Any any(byte[] bytes) {
        return Any.newBuilder()
                .setTypeUrl(ExtAuthzPolicy.TYPE_URL)
                .setValue(ByteString.copyFrom(bytes))
                .build();
    }

    private static void rejected(byte[] config) {
        rejected(() -> ExtAuthzPolicy.parse(config));
    }

    private static void rejected(Runnable action) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, action::run);
        assertEquals("Invalid or unsupported ext_authz policy", error.getMessage());
        assertNull(error.getCause());
        assertEquals(0, error.getSuppressed().length);
    }
}

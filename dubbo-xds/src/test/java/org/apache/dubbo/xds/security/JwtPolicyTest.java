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
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.function.UnaryOperator;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.UnknownFieldSet;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class JwtPolicyTest {
    /*
     * External golden bytes: generated with the actual unshaded controlplane api-1.0.45.jar
     * and protobuf-java-4.33.4.jar in a standalone Java 21 harness, not JwtWireSchema.
     * The harness used JwtAuthentication/JwtProvider/JwtRequirement/RequirementRule descriptors
     * and their named nested fields to build DynamicMessages. No unshaded API test dependency.
     * REMOTE: provider p, issuer https://issuer.example, audiences book/store, Bearer header,
     * forward=true, metadata verified, normalize scope, remote cache 300s+123ns, timeout 5s.
     * COMBINED: named ANY(ALL(provider p, p with audience override), ALLOW_MISSING).
     * INLINE_BYTES: real DataSource.inline_bytes and real google.protobuf.Empty allow_missing.
     */
    private static final String REMOTE =
            "CpUBCgFwEo8BChZodHRwczovL2lzc3Vlci5leGFtcGxlEgRib29rEgVzdG9yZRo4Ci8KG2h0dHBzOi8vaXNzdWVyLmV4YW1wbGUva2V5cxIMandrcy1jbHVzdGVyGgIIBRIFCKwCEHsoATIYCg1BdXRob3JpemF0aW9uEgdCZWFyZXIgSgh2ZXJpZmllZJIBBwoFc2NvcGUSCgoDCgEvEgMKAXA=";
    private static final String INLINE =
            "Cp0BCgFwEpcBChZodHRwczovL2lzc3Vlci5leGFtcGxlEgRib29rEgVzdG9yZSJAGj57ImtleXMiOlt7Imt0eSI6IlJTQSIsImtpZCI6ImZpeHR1cmUiLCJuIjoiQVFBQiIsImUiOiJBUUFCIn1dfSgBMhgKDUF1dGhvcml6YXRpb24SB0JlYXJlciBKCHZlcmlmaWVkkgEHCgVzY29wZRIKCgMKAS8SAwoBcA==";
    private static final String COMBINED =
            "CpUBCgFwEo8BChZodHRwczovL2lzc3Vlci5leGFtcGxlEgRib29rEgVzdG9yZRo4Ci8KG2h0dHBzOi8vaXNzdWVyLmV4YW1wbGUva2V5cxIMandrcy1jbHVzdGVyGgIIBRIFCKwCEHsoATIYCg1BdXRob3JpemF0aW9uEgdCZWFyZXIgSgh2ZXJpZmllZJIBBwoFc2NvcGUSDAoDCgEvGgVuYW1lZCopCgVuYW1lZBIgGh4KGCIWCgMKAXAKDxINCgFwEghvdmVycmlkZQoCMgA=";
    private static final String DEFAULTS =
            "CmoKAXASZQoWaHR0cHM6Ly9pc3N1ZXIuZXhhbXBsZRoxCi8KG2h0dHBzOi8vaXNzdWVyLmV4YW1wbGUva2V5cxIMandrcy1jbHVzdGVyGgIIBTIYCg1BdXRob3JpemF0aW9uEgdCZWFyZXIgEgcKAwoBLxIA";
    private static final String EMPTY_OVERRIDE =
            "CpUBCgFwEo8BChZodHRwczovL2lzc3Vlci5leGFtcGxlEgRib29rEgVzdG9yZRo4Ci8KG2h0dHBzOi8vaXNzdWVyLmV4YW1wbGUva2V5cxIMandrcy1jbHVzdGVyGgIIBRIFCKwCEHsoATIYCg1BdXRob3JpemF0aW9uEgdCZWFyZXIgSgh2ZXJpZmllZJIBBwoFc2NvcGUSDAoDCgEvEgUSAwoBcA==";
    private static final String INLINE_BYTES =
            "CnUKAXAScAoWaHR0cHM6Ly9pc3N1ZXIuZXhhbXBsZRIEYm9vaxIFc3RvcmUiGRIXeyJrZXlzIjpbeyJrdHkiOiJFQyJ9XX0oATIYCg1BdXRob3JpemF0aW9uEgdCZWFyZXIgSgh2ZXJpZmllZJIBBwoFc2NvcGUSCQoDCgEvEgIyAA==";
    private static final String NO_HEADERS =
            "CnoKAXASdQoWaHR0cHM6Ly9pc3N1ZXIuZXhhbXBsZRIEYm9vaxIFc3RvcmUaOAovChtodHRwczovL2lzc3Vlci5leGFtcGxlL2tleXMSDGp3a3MtY2x1c3RlchoCCAUSBQisAhB7KAFKCHZlcmlmaWVkkgEHCgVzY29wZRIKCgMKAS8SAwoBcA==";
    private static final String UNSAFE_MISSING =
            "CpUBCgFwEo8BChZodHRwczovL2lzc3Vlci5leGFtcGxlEgRib29rEgVzdG9yZRo4Ci8KG2h0dHBzOi8vaXNzdWVyLmV4YW1wbGUva2V5cxIMandrcy1jbHVzdGVyGgIIBRIFCKwCEHsoATIYCg1BdXRob3JpemF0aW9uEgdCZWFyZXIgSgh2ZXJpZmllZJIBBwoFc2NvcGUSCQoDCgEvEgIqAA==";

    @Test
    void compilesExternallyGeneratedRemoteGoldenWithoutDoingIo() {
        JwtPolicy policy = JwtPolicy.parse(Any.newBuilder()
                .setTypeUrl(JwtPolicy.TYPE_URL)
                .setValue(ByteString.copyFrom(bytes(REMOTE)))
                .build());
        JwtPolicy.Provider provider = policy.getProviders().get("p");
        assertEquals("https://issuer.example", provider.getIssuer());
        assertEquals(Arrays.asList("book", "store"), provider.getAudiences());
        assertEquals("authorization", provider.getFromHeaders().get(0).getName());
        assertEquals("Bearer ", provider.getFromHeaders().get(0).getValuePrefix());
        assertTrue(provider.isForward());
        assertEquals("verified", provider.getPayloadInMetadata());
        assertEquals(Collections.singletonList("scope"), provider.getSpaceDelimitedClaims());
        assertEquals(60, provider.getClockSkewSeconds());
        JwtPolicy.JwksSource source = provider.getJwksSource();
        assertTrue(source.isRemote());
        assertEquals("https://issuer.example/keys", source.getUri());
        assertEquals("jwks-cluster", source.getCluster());
        assertEquals(Duration.ofSeconds(5), source.getTimeout());
        assertEquals(Duration.ofSeconds(300, 123), source.getCacheDuration());
        assertTrue(source.getInlineJwks().isEmpty());
        assertEquals(
                JwtPolicy.Kind.PROVIDER,
                policy.getRules().get(0).getRequirement().getKind());
        assertEquals("p", policy.getRules().get(0).getRequirement().getProviderName());
        assertEquals("/", policy.getRules().get(0).getRoutePrefix());
        assertTrue(policy.getRules().get(0).isCaseSensitive());
    }

    @Test
    void keepsNamedAnyAllAllowMissingAndAudienceOverrideDistinct() {
        JwtPolicy policy = JwtPolicy.parse(bytes(COMBINED));
        JwtPolicy.Rule rule = policy.getRules().get(0);
        assertEquals("named", rule.getRequirementName());
        assertSame(policy.getNamedRequirements().get("named"), rule.getRequirement());
        JwtPolicy.Requirement any = rule.getRequirement();
        assertEquals(JwtPolicy.Kind.ANY, any.getKind());
        JwtPolicy.Requirement all = any.getChildren().get(0);
        assertEquals(JwtPolicy.Kind.ALL, all.getKind());
        assertFalse(all.getChildren().get(0).hasAudienceOverride());
        assertTrue(all.getChildren().get(1).hasAudienceOverride());
        assertEquals(
                Collections.singletonList("override"), all.getChildren().get(1).getAudiences());
        assertEquals(JwtPolicy.Kind.ALLOW_MISSING, any.getChildren().get(1).getKind());
        JwtPolicy.Requirement empty =
                JwtPolicy.parse(bytes(EMPTY_OVERRIDE)).getRules().get(0).getRequirement();
        assertTrue(empty.hasAudienceOverride());
        assertTrue(empty.getAudiences().isEmpty());
    }

    @Test
    void supportsInlineStringAndBytesButDoesNotClaimKeyVerification() {
        JwtPolicy.JwksSource inline =
                JwtPolicy.parse(bytes(INLINE)).getProviders().get("p").getJwksSource();
        assertFalse(inline.isRemote());
        assertTrue(inline.getInlineJwks().toStringUtf8().contains("\"kid\":\"fixture\""));
        JwtPolicy policy = JwtPolicy.parse(bytes(INLINE_BYTES));
        assertEquals(
                "{\"keys\":[{\"kty\":\"EC\"}]}",
                policy.getProviders().get("p").getJwksSource().getInlineJwks().toStringUtf8());
        assertEquals(
                JwtPolicy.Kind.ALLOW_MISSING,
                policy.getRules().get(0).getRequirement().getKind());
    }

    @Test
    void defaultsAreExplicitAndDoNotSilentlyEnableUnsupportedQueryExtraction() {
        JwtPolicy policy = JwtPolicy.parse(bytes(DEFAULTS));
        JwtPolicy.Provider provider = policy.getProviders().get("p");
        assertFalse(provider.isForward());
        assertTrue(provider.getAudiences().isEmpty());
        assertEquals("", provider.getPayloadInMetadata());
        assertTrue(provider.getSpaceDelimitedClaims().isEmpty());
        assertEquals(Duration.ofMinutes(10), provider.getJwksSource().getCacheDuration());
        assertEquals(
                JwtPolicy.Kind.NONE, policy.getRules().get(0).getRequirement().getKind());
        assertTrue(JwtPolicy.parse(new byte[0]).getRules().isEmpty());
        rejected(bytes(NO_HEADERS));
        rejected(bytes(UNSAFE_MISSING));
        byte[] absentRequirement = at(bytes(REMOTE), new int[] {2}, rule -> replace(rule, 2, new byte[0]));
        assertEquals(
                JwtPolicy.Kind.NONE,
                JwtPolicy.parse(absentRequirement)
                        .getRules()
                        .get(0)
                        .getRequirement()
                        .getKind());
    }

    @Test
    void modelCollectionsAndSourceBytesCannotBeMutated() {
        byte[] input = bytes(COMBINED);
        JwtPolicy policy = JwtPolicy.parse(input);
        Arrays.fill(input, (byte) 0);
        assertEquals("https://issuer.example", policy.getProviders().get("p").getIssuer());
        assertThrows(
                UnsupportedOperationException.class, () -> policy.getProviders().clear());
        assertThrows(
                UnsupportedOperationException.class, () -> policy.getRules().clear());
        assertThrows(UnsupportedOperationException.class, () -> policy.getNamedRequirements()
                .clear());
        JwtPolicy.Provider p = policy.getProviders().get("p");
        assertThrows(UnsupportedOperationException.class, () -> p.getAudiences().clear());
        assertThrows(
                UnsupportedOperationException.class, () -> p.getFromHeaders().clear());
        assertThrows(UnsupportedOperationException.class, () -> p.getSpaceDelimitedClaims()
                .clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> policy.getRules().get(0).getRequirement().getChildren().clear());
        byte[] copy = JwtPolicy.parse(bytes(INLINE))
                .getProviders()
                .get("p")
                .getJwksSource()
                .getInlineJwks()
                .toByteArray();
        Arrays.fill(copy, (byte) 0);
        assertFalse(p.getIssuer().isEmpty());
    }

    @Test
    void rejectsEveryUnsupportedSecurityFieldEvenWhenEncodedWithDefaultValues() {
        for (int field : new int[] {7, 8, 11, 12, 13, 14, 15, 16, 17, 19, 20, 21}) {
            byte[] unsupported =
                    (field == 11 || field == 17 || field == 20) ? number(field, 0) : blob(field, new byte[0]);
            rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> concat(p, unsupported)));
        }
        for (int field : new int[] {3, 4}) {
            rejected(at(bytes(REMOTE), new int[] {1, 2, 3}, r -> concat(r, blob(field, new byte[0]))));
        }
        rejected(concat(bytes(REMOTE), blob(3, new byte[0]))); // filter_state_rules
        rejected(concat(bytes(REMOTE), number(4, 0))); // even explicit false CORS bypass is outside the subset
        for (int field : new int[] {1, 4}) { // DataSource filename / environment variable
            rejected(at(bytes(INLINE), new int[] {1, 2, 4}, d -> replace(d, 3, string(field, "never-read"))));
        }
        rejected(at(bytes(REMOTE), new int[] {2, 1}, m -> concat(m, blob(8, new byte[0])))); // grpc match
        rejected(at(bytes(REMOTE), new int[] {2, 2}, r -> replace(r, 1, blob(5, new byte[0]))));
    }

    @Test
    void rejectsUnknownFieldsAtEverySupportedNestingLevel() {
        for (int[] path : new int[][] {
            {}, {1}, {1, 2}, {1, 2, 3}, {1, 2, 3, 1}, {1, 2, 3, 1, 3}, {1, 2, 6}, {1, 2, 18}, {2}, {2, 1}, {2, 2}
        }) {
            rejected(at(bytes(REMOTE), path, node -> concat(node, number(10000, 1))));
        }
        rejected(at(bytes(INLINE), new int[] {1, 2, 4}, n -> concat(n, number(10000, 1))));
        rejected(at(bytes(INLINE_BYTES), new int[] {2, 2, 6}, n -> concat(n, number(1, 1))));
        for (int[] path : new int[][] {{5}, {5, 2}, {5, 2, 3}, {5, 2, 3, 1}, {5, 2, 3, 1, 4}}) {
            rejected(at(bytes(COMBINED), path, n -> concat(n, number(10000, 1))));
        }
        rejected(at(bytes(EMPTY_OVERRIDE), new int[] {2, 2, 2}, n -> concat(n, number(10000, 1))));
        byte[] explicitCase = at(bytes(REMOTE), new int[] {2, 1}, n -> concat(n, blob(4, number(1, 1))));
        rejected(at(explicitCase, new int[] {2, 1, 4}, n -> concat(n, number(10000, 1))));
    }

    @Test
    void rejectsWrongWireTypesDuplicatesAndOneofConflictsInsteadOfMerging() {
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> replace(p, 1, number(1, 1))));
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> replace(p, 5, blob(5, new byte[0]))));
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> concat(p, string(1, "second-issuer"))));
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> concat(p, blob(3, new byte[0]))));
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> concat(p, blob(4, new byte[0]))));
        rejected(at(bytes(INLINE), new int[] {1, 2, 4}, d -> concat(d, blob(2, new byte[0]))));
        rejected(at(bytes(REMOTE), new int[] {2}, r -> concat(r, string(3, "named"))));
        rejected(at(bytes(REMOTE), new int[] {2, 2}, r -> concat(r, blob(6, new byte[0]))));
        rejected(concat(bytes(REMOTE), blob(1, payload(bytes(REMOTE), 1)))); // duplicate provider map key
        rejected(concat(bytes(COMBINED), blob(5, payload(bytes(COMBINED), 5)))); // duplicate named map key
    }

    @Test
    void rejectsMalformedWireUtf8AndUnsafeExceptionDetails() {
        rejected(null);
        for (byte[] malformed : new byte[][] {
            {0},
            {10},
            {10, 5},
            {10, 1, 0},
            {11, 12},
            {(byte) 0x80},
            {10, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x7f},
            {(byte) 0x8a, 0, 0},
            {(byte) 0x8a, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x10, 0}
        }) {
            rejected(malformed);
        }
        rejected(at(
                bytes(REMOTE), new int[] {1, 2}, p -> replace(p, 1, blob(1, new byte[] {(byte) 0xc0, (byte) 0xaf}))));
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> replace(p, 5, number(5, 2))));
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> concat(p, number(10, 0x100000000L))));
        rejected(at(
                bytes(REMOTE),
                new int[] {1, 2},
                p -> concat(p, new byte[] {
                    80,
                    (byte) 0xff,
                    (byte) 0xff,
                    (byte) 0xff,
                    (byte) 0xff,
                    (byte) 0xff,
                    (byte) 0xff,
                    (byte) 0xff,
                    (byte) 0xff,
                    (byte) 0xff,
                    2
                })));
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> replace(p, 1, string(1, "secret-token\nsecret-payload"))));
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> JwtPolicy.parse(
                        Any.newBuilder().setTypeUrl("secret-token").build()));
        assertEquals("Invalid or unsupported JWT policy", error.getMessage());
        assertNull(error.getCause());
        UnknownFieldSet unknown = UnknownFieldSet.newBuilder()
                .addField(10000, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                .build();
        assertThrows(
                IllegalArgumentException.class,
                () -> JwtPolicy.parse(Any.newBuilder()
                        .setTypeUrl(JwtPolicy.TYPE_URL)
                        .setValue(ByteString.copyFrom(bytes(REMOTE)))
                        .setUnknownFields(unknown)
                        .build()));
    }

    @Test
    void validatesNormalizationHeaderNamesSourcesDurationsAndNamedReferences() {
        rejected(at(bytes(REMOTE), new int[] {1, 2, 18}, n -> replace(n, 1, string(1, "roles"))));
        rejected(at(bytes(REMOTE), new int[] {1, 2}, n -> replace(n, 9, new byte[0])));
        rejected(at(bytes(REMOTE), new int[] {1, 2, 18}, n -> concat(n, string(1, "scope"))));
        rejected(at(bytes(REMOTE), new int[] {1, 2, 6}, h -> replace(h, 1, string(1, ":authorization"))));
        rejected(at(bytes(REMOTE), new int[] {1, 2, 6}, h -> replace(h, 2, string(2, "bearer "))));
        byte[] wholeHeader = at(bytes(REMOTE), new int[] {1, 2, 6}, h -> replace(h, 2, new byte[0]));
        assertEquals(
                "",
                JwtPolicy.parse(wholeHeader)
                        .getProviders()
                        .get("p")
                        .getFromHeaders()
                        .get(0)
                        .getValuePrefix());
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> replace(p, 3, new byte[0])));
        for (String uri : Arrays.asList(
                "file:///secret", "https://u:p@host/keys", "https://host/keys#payload", "https://host:65536/keys")) {
            rejected(at(bytes(REMOTE), new int[] {1, 2, 3, 1}, h -> replace(h, 1, string(1, uri))));
        }
        for (byte[] duration : new byte[][] {
            number(1, -1), number(1, 315576000001L), number(2, -1), number(2, 1000000000L), new byte[0]
        }) {
            rejected(at(bytes(REMOTE), new int[] {1, 2, 3, 1}, h -> replace(h, 3, blob(3, duration))));
            rejected(at(bytes(REMOTE), new int[] {1, 2, 3}, h -> replace(h, 2, blob(2, duration))));
        }
        rejected(at(bytes(COMBINED), new int[] {2}, r -> replace(r, 3, string(3, "unknown"))));
        rejected(at(bytes(REMOTE), new int[] {2, 2}, r -> replace(r, 1, string(1, "unknown"))));
        rejected(at(bytes(REMOTE), new int[] {2, 1}, m -> replace(m, 1, string(1, "/service"))));
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> concat(p, number(10, 3601))));
        byte[] skew = at(bytes(REMOTE), new int[] {1, 2}, p -> concat(p, number(10, 30)));
        assertEquals(30, JwtPolicy.parse(skew).getProviders().get("p").getClockSkewSeconds());
    }

    @Test
    void enforcesExactProviderRuleStringJwksAndRecursiveBounds() {
        byte[] provider = payload(bytes(REMOTE), 1);
        byte[] many = new byte[0];
        for (int i = 0; i < 64; i++) {
            many = concat(many, blob(1, replace(provider, 1, string(1, "p" + i))));
        }
        assertEquals(64, JwtPolicy.parse(many).getProviders().size());
        rejected(concat(many, blob(1, replace(provider, 1, string(1, "p64")))));
        byte[] rule = blob(2, payload(bytes(DEFAULTS), 2));
        many = blob(1, provider);
        for (int i = 0; i < 128; i++) {
            many = concat(many, rule);
        }
        assertEquals(128, JwtPolicy.parse(many).getRules().size());
        rejected(concat(many, rule));
        rejected(new byte[JwtPolicy.MAX_CONFIG_BYTES + 1]);
        char[] longText = new char[8193];
        Arrays.fill(longText, 'a');
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> replace(p, 1, string(1, new String(longText)))));
        byte[] child = string(1, "p");
        for (int level = 1; level < 16; level++) {
            child = blob(4, concat(blob(1, child), blob(1, string(1, "p"))));
        }
        final byte[] depth16 = child;
        byte[] valid = at(bytes(REMOTE), new int[] {2}, r -> replace(r, 2, blob(2, depth16)));
        assertNotNull(JwtPolicy.parse(valid));
        rejected(at(
                bytes(REMOTE),
                new int[] {2},
                r -> replace(r, 2, blob(2, blob(3, concat(blob(1, depth16), blob(1, string(1, "p"))))))));
        for (String json : Arrays.asList(
                "secret-key", "{}", "{\"keys\":[]}", "{\"keys\":[1]}", "{\"keys\":[{}]}", "{\"keys\":[{\"kty\":1}]}")) {
            rejected(at(bytes(INLINE), new int[] {1, 2}, p -> replace(p, 4, blob(4, string(3, json)))));
        }
        byte[] oversized = new byte[JwtPolicy.MAX_JWKS_BYTES + 1];
        rejected(at(bytes(INLINE), new int[] {1, 2}, p -> replace(p, 4, blob(4, blob(2, oversized)))));
        for (int field : new int[] {3, 4}) {
            rejected(at(bytes(REMOTE), new int[] {2}, r -> replace(r, 2, blob(2, blob(field, new byte[0])))));
            rejected(at(
                    bytes(REMOTE), new int[] {2}, r -> replace(r, 2, blob(2, blob(field, blob(1, string(1, "p")))))));
        }
    }

    @Test
    void boundsRepeatedHeadersAudiencesAndNamedRequirements() {
        byte[] provider = payload(payload(bytes(REMOTE), 1), 2);
        byte[] headers = new byte[0];
        for (int i = 0; i < 16; i++) {
            headers = concat(headers, blob(6, concat(string(1, "x-token-" + i), string(2, "Bearer "))));
        }
        final byte[] validHeaders = headers;
        byte[] valid = at(bytes(REMOTE), new int[] {1, 2}, p -> replace(p, 6, validHeaders));
        assertEquals(
                16,
                JwtPolicy.parse(valid).getProviders().get("p").getFromHeaders().size());
        rejected(at(valid, new int[] {1, 2}, p -> concat(p, blob(6, string(1, "x-token-17")))));
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> concat(p, blob(6, payload(provider, 6)))));
        byte[] audiences = new byte[0];
        for (int i = 0; i < 64; i++) {
            audiences = concat(audiences, string(2, "aud-" + i));
        }
        final byte[] validAudiences = audiences;
        valid = at(bytes(REMOTE), new int[] {1, 2}, p -> replace(p, 2, validAudiences));
        assertEquals(
                64,
                JwtPolicy.parse(valid).getProviders().get("p").getAudiences().size());
        rejected(at(valid, new int[] {1, 2}, p -> concat(p, string(2, "aud-65"))));
        byte[] named = new byte[0];
        for (int i = 0; i < 128; i++) {
            named = concat(named, blob(5, concat(string(1, "named-" + i), blob(2, string(1, "p")))));
        }
        valid = concat(blob(1, payload(bytes(REMOTE), 1)), named);
        assertEquals(128, JwtPolicy.parse(valid).getNamedRequirements().size());
        rejected(concat(valid, blob(5, concat(string(1, "named-129"), blob(2, string(1, "p"))))));
    }

    @Test
    void rejectsInvalidMapEntriesAndStrictlyBoundsInlineJson() {
        for (int field : new int[] {1, 2}) {
            rejected(at(bytes(REMOTE), new int[] {1}, p -> replace(p, field, new byte[0])));
            rejected(at(bytes(COMBINED), new int[] {5}, n -> replace(n, field, new byte[0])));
        }
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> replace(p, 1, new byte[0])));
        rejected(at(bytes(REMOTE), new int[] {2}, r -> replace(r, 1, new byte[0])));
        rejected(at(bytes(REMOTE), new int[] {1, 2}, p -> replace(p, 9, string(9, "payload\u0000raw"))));
        for (String json : Arrays.asList(
                "{'keys':[{'kty':'RSA'}]}",
                "{keys:[{kty:'RSA'}]}",
                "{\"keys\":[{\"kty\":\"RSA\"}]} trailing",
                "{\"keys\":[{\"kty\":\"RSA\"}],}",
                "{\"keys\":[],\"keys\":[{\"kty\":\"RSA\"}]}",
                "{\"keys\":[{\"kty\":\"RSA\",\"kty\":\"EC\"}]}",
                "{\"keys\":[{\"kty\":\"RSA\"}]} // comment")) {
            rejected(at(bytes(INLINE), new int[] {1, 2}, p -> replace(p, 4, blob(4, string(3, json)))));
        }
        String nested = "0";
        for (int i = 0; i < 17; i++) {
            nested = "[" + nested + "]";
        }
        final String deep = "{\"keys\":[{\"kty\":\"RSA\"}],\"extra\":" + nested + "}";
        rejected(at(bytes(INLINE), new int[] {1, 2}, p -> replace(p, 4, blob(4, string(3, deep)))));
        byte[] invalidUtf8 = {(byte) 0xc0, (byte) 0xaf};
        rejected(at(bytes(INLINE), new int[] {1, 2}, p -> replace(p, 4, blob(4, blob(2, invalidUtf8)))));
        byte[] zeroSkew = at(bytes(REMOTE), new int[] {1, 2}, p -> concat(p, number(10, 0)));
        assertEquals(60, JwtPolicy.parse(zeroSkew).getProviders().get("p").getClockSkewSeconds());
    }

    private static void rejected(byte[] bytes) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> JwtPolicy.parse(bytes));
        assertEquals("Invalid or unsupported JWT policy", error.getMessage());
        assertNull(error.getCause());
    }

    private static byte[] bytes(String golden) {
        return Base64.getDecoder().decode(golden);
    }

    private static byte[] string(int field, String value) {
        return blob(field, ByteString.copyFromUtf8(value).toByteArray());
    }

    private static byte[] blob(int field, byte[] bytes) {
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            CodedOutputStream output = CodedOutputStream.newInstance(buffer);
            output.writeByteArray(field, bytes);
            output.flush();
            return buffer.toByteArray();
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }

    private static byte[] number(int field, long value) {
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            CodedOutputStream output = CodedOutputStream.newInstance(buffer);
            output.writeUInt64(field, value);
            output.flush();
            return buffer.toByteArray();
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }

    private static byte[] concat(byte[] left, byte[] right) {
        byte[] joined = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, joined, left.length, right.length);
        return joined;
    }

    // Mutate independently generated goldens, never construct fixtures using the production adapter.
    private static byte[] at(byte[] message, int[] path, UnaryOperator<byte[]> operation) {
        if (path.length == 0) {
            return operation.apply(message);
        }
        byte[] child = at(payload(message, path[0]), Arrays.copyOfRange(path, 1, path.length), operation);
        return replace(message, path[0], blob(path[0], child));
    }

    private static byte[] payload(byte[] message, int field) {
        try {
            CodedInputStream input = CodedInputStream.newInstance(message);
            while (!input.isAtEnd()) {
                int tag = input.readTag();
                if ((tag >>> 3) == field && (tag & 7) == 2) {
                    return input.readByteArray();
                }
                input.skipField(tag);
            }
            throw new AssertionError("Missing golden field " + field);
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }

    private static byte[] replace(byte[] message, int field, byte[] replacement) {
        try {
            CodedInputStream input = CodedInputStream.newInstance(message);
            byte[] retained = new byte[0];
            while (!input.isAtEnd()) {
                int start = input.getTotalBytesRead();
                int tag = input.readTag();
                input.skipField(tag);
                if ((tag >>> 3) != field) {
                    retained = concat(retained, Arrays.copyOfRange(message, start, input.getTotalBytesRead()));
                }
            }
            return concat(retained, replacement);
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }
}

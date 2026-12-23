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

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAKeyGenParameterSpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwtVerifierTest {
    private static final String HEADER = "{\"alg\":\"RS256\",\"kid\":\"one\"}";
    private static final String CLAIMS = "{\"iss\":\"issuer\",\"aud\":\"service\",\"exp\":1100,\"nbf\":900}";
    private static final Instant NOW = Instant.ofEpochSecond(1000);
    private static KeyPair first;
    private static KeyPair second;
    private static String firstJwk;
    private static String jwks;

    @BeforeAll
    static void generateRealKeys() throws Exception {
        first = rsa(2048);
        second = rsa(2048);
        firstJwk = jwk(first, "one");
        jwks = keySet(firstJwk);
    }

    @Test
    void verifiesRealRs256AndOriginalSigningBytes() throws Exception {
        String header = " { \"kid\" : \"one\", \"typ\" : \"JWT\", \"alg\" : \"RS256\" } ";
        String payload = "{ \"nbf\":9e2, \"aud\":[\"other\",\"service\"], \"iss\":\"issuer\",\"exp\":1100.5,";
        payload += "\"name\":\"雪𐐀\",\"escaped\":\"\\uD801\\uDC00\",\"iat\":9999999999}";
        JwtVerifier.VerifiedClaims verified = verify(token(header, payload, first));
        assertEquals("issuer", verified.getClaims().get("iss"));
        assertEquals(new BigDecimal("1100.5"), verified.getClaims().get("exp"));
        assertEquals("雪𐐀", verified.getClaims().get("name"));
        assertEquals("𐐀", verified.getClaims().get("escaped"));
        assertEquals(new BigDecimal("9999999999"), verified.getClaims().get("iat"));
        assertFalse(verified.getClaims().containsKey("principal"));
        assertFalse(verified.toString().contains("issuer"));
        assertFalse(verified.toString().contains("雪"));
    }

    @Test
    void rejectsTamperedPayloadHeaderAndSignature() throws Exception {
        String valid = token(HEADER, CLAIMS, first);
        String[] segments = valid.split("\\.");
        reject(segments[0] + "." + encode(CLAIMS.replace("1100", "9999")) + "." + segments[2]);
        reject(encode(HEADER.replace("one", "two")) + "." + segments[1] + "." + segments[2]);
        byte[] signature = Base64.getUrlDecoder().decode(segments[2]);
        signature[0] ^= 1;
        reject(segments[0] + "." + segments[1] + "." + encode(signature));
        reject(segments[0] + "." + segments[1] + "." + encode(new byte[256]));
    }

    @Test
    void rejectsWrongKeyAndSignatureAlgorithm() throws Exception {
        reject(token(HEADER, CLAIMS, second));
        String input = encode(HEADER) + "." + encode(CLAIMS);
        Signature signer = Signature.getInstance("SHA512withRSA");
        signer.initSign(first.getPrivate());
        signer.update(input.getBytes(StandardCharsets.US_ASCII));
        reject(input + "." + encode(signer.sign()));
        reject(token(HEADER, CLAIMS, first), keySet(jwk(second, "one")));
    }

    @Test
    void rejectsUnsupportedAlgorithmsAndKeySelectionAmbiguity() throws Exception {
        for (String alg : Arrays.asList("none", "HS256", "RS512", "PS256", "rs256", "")) {
            reject(token("{\"alg\":\"" + alg + "\",\"kid\":\"one\"}", CLAIMS, first));
        }
        for (String header : Arrays.asList(
                "{}",
                "{\"alg\":null}",
                "{\"alg\":256}",
                "{\"alg\":\"RS256\",\"kid\":null}",
                "{\"alg\":\"RS256\",\"kid\":123}",
                "{\"alg\":\"RS256\",\"kid\":\"\"}",
                "{\"alg\":\"RS256\",\"kid\":\"unknown\"}")) {
            reject(token(header, CLAIMS, first));
        }
        String noKid = token("{\"alg\":\"RS256\"}", CLAIMS, first);
        assertEquals("issuer", verify(noKid).getClaims().get("iss"));
        reject(noKid, keySet(firstJwk, jwk(second, "two")));
        verifyWith(token(HEADER, CLAIMS, first), keySet(firstJwk, jwk(second, "two")));
        verifyWith(noKid, keySet(jwk(first, null)));
        verifyWith(noKid, keySet(firstJwk, "{\"kty\":\"EC\",\"kid\":\"ec\"}"));
        reject(token(HEADER, CLAIMS, first), keySet(jwk(first, null)));
    }

    @Test
    void rejectsDuplicateKidEvenOnUnusableKeys() throws Exception {
        String valid = token(HEADER, CLAIMS, first);
        reject(valid, keySet(firstJwk, jwk(second, "one")));
        reject(valid, keySet(firstJwk, "{\"kty\":\"EC\",\"kid\":\"one\"}"));
        reject(valid, keySet(firstJwk, jwk(second, "one").replace("one", "\\u006fne")));
        reject(valid, keySet(firstJwk, firstJwk.replace("\"RS256\"", "\"RS512\"")));
    }

    @Test
    void keyMetadataMustPermitOnlyRs256PublicVerification() throws Exception {
        String valid = token(HEADER, CLAIMS, first);
        for (String extra : Arrays.asList(
                "\"use\":\"enc\"",
                "\"use\":null",
                "\"alg\":\"HS256\"",
                "\"alg\":null",
                "\"key_ops\":[\"sign\"]",
                "\"key_ops\":[\"verify\",\"sign\"]",
                "\"key_ops\":[\"verify\",\"encrypt\"]",
                "\"key_ops\":[\"verify\",\"verify\"]",
                "\"key_ops\":[]",
                "\"key_ops\":null",
                "\"key_ops\":\"verify\"",
                "\"key_ops\":[1]")) {
            reject(valid, keySet(add(bareJwk(first, "one"), extra)));
        }
        verifyWith(valid, keySet(bareJwk(first, "one")));
        verifyWith(
                valid,
                keySet(add(bareJwk(first, "one"), "\"use\":\"sig\",\"alg\":\"RS256\",\"key_ops\":[\"verify\"]")));
        assertThrows(
                JwtVerifier.JwtVerificationException.class,
                () -> JwtVerifier.verify(valid, keySet("{\"kty\":\"EC\",\"kid\":\"one\"}"), policy(false, 0), NOW));
    }

    @Test
    void rejectsPrivateMaterialAndExternalKeySourcesWithoutFetching() throws Exception {
        String valid = token(HEADER, CLAIMS, first);
        for (String field : Arrays.asList("d", "p", "q", "dp", "dq", "qi", "oth", "k")) {
            reject(valid, keySet(add(firstJwk, "\"" + field + "\":null")));
        }
        for (String field : Arrays.asList("jku", "x5u")) {
            String source = "\"" + field + "\":\"https://127.0.0.1:1/never-fetch\"";
            reject(token(add(HEADER, source), CLAIMS, first));
            reject(valid, keySet(add(firstJwk, source)));
            reject(valid, add(jwks, source));
            reject(token(add(HEADER, "\"" + field + "\":null"), CLAIMS, first));
        }
        reject(token(add(HEADER, "\"jwk\":" + firstJwk), CLAIMS, first));
        reject(valid, keySet(firstJwk, "{\"kty\":\"EC\",\"d\":\"secret\"}"));
    }

    @Test
    void rejectsAllUnsupportedCriticalAndUnencodedPayloadHeaders() throws Exception {
        for (String extra : Arrays.asList(
                "\"crit\":[\"unknown\"],\"unknown\":true",
                "\"crit\":[]",
                "\"crit\":null",
                "\"crit\":[\"b64\"],\"b64\":true",
                "\"b64\":false",
                "\"b64\":true")) {
            reject(token(add(HEADER, extra), CLAIMS, first));
        }
    }

    @Test
    void rejectsInvalidModuliAndExponents() throws Exception {
        String valid = token(HEADER, CLAIMS, first);
        String modulus = integer(((RSAPublicKey) first.getPublic()).getModulus());
        for (String n : Arrays.asList(
                "",
                "AA",
                "AQ",
                "Ag",
                "bad=",
                "////",
                "A",
                "A" + modulus,
                integer(BigInteger.ONE.shiftLeft(2047)),
                integer(BigInteger.ONE.shiftLeft(8192).add(BigInteger.ONE)))) {
            reject(valid, keySet("{\"kty\":\"RSA\",\"kid\":\"one\",\"n\":\"" + n + "\",\"e\":\"AQAB\"}"));
        }
        byte[] leadingZero = new byte[257];
        byte[] proper = Base64.getUrlDecoder().decode(modulus);
        System.arraycopy(proper, 0, leadingZero, 1, proper.length);
        reject(valid, keySet(bareJwk(first, "one").replace(modulus, encode(leadingZero))));
        for (String exponent : Arrays.asList("AA", "AQ", "Ag", "BA", "AAEAAQ", "AQAAAAE", "AQAB=")) {
            reject(valid, keySet(bareJwk(first, "one").replace("AQAB", exponent)));
        }
        reject(valid, keySet("{\"kty\":\"RSA\",\"kid\":\"one\",\"e\":\"AQAB\"}"));
        reject(valid, keySet("{\"kty\":\"RSA\",\"kid\":\"one\",\"n\":null,\"e\":\"AQAB\"}"));
        KeyPair tooSmall = rsa(1024);
        reject(token(HEADER, CLAIMS, tooSmall), keySet(jwk(tooSmall, "one")));
    }

    @Test
    void supportsLargerRealRsaKeysIncluding8192BitBoundary() throws Exception {
        for (int bits : new int[] {4096, 8192}) {
            KeyPair larger = rsa(bits);
            String signed = token(HEADER, CLAIMS, larger);
            assertEquals(bits / 8, Base64.getUrlDecoder().decode(signed.split("\\.")[2]).length);
            verifyWith(signed, keySet(jwk(larger, "one")));
        }
    }

    @Test
    void supportsRealRsaPublicExponentsWithoutAssuming65537() throws Exception {
        for (BigInteger exponent : Arrays.asList(
                BigInteger.valueOf(3), BigInteger.ONE.shiftLeft(32).add(BigInteger.ONE))) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(new RSAKeyGenParameterSpec(2048, exponent));
            KeyPair key = generator.generateKeyPair();
            verifyWith(token(HEADER, CLAIMS, key), keySet(jwk(key, "one")));
        }
    }

    @Test
    void validatesExactIssuerAndAudienceStringOrList() throws Exception {
        for (String issuer : Arrays.asList("\"wrong\"", "\"Issuer\"", "null", "123", "[]", "\"\"")) {
            reject(token(HEADER, "{\"iss\":" + issuer + ",\"aud\":\"service\"}", first));
        }
        reject(token(HEADER, "{\"aud\":\"service\"}", first));
        for (String audience : Arrays.asList(
                "\"wrong\"",
                "[\"wrong\",\"also-wrong\"]",
                "[]",
                "null",
                "123",
                "{}",
                "[\"service\",null]",
                "[\"service\",123]",
                "\"\"",
                "[\"\"]")) {
            reject(token(HEADER, "{\"iss\":\"issuer\",\"aud\":" + audience + "}", first));
        }
        reject(token(HEADER, "{\"iss\":\"issuer\"}", first));
        verify(token(HEADER, "{\"iss\":\"issuer\",\"aud\":[\"other\",\"service\"]}", first));
        JwtVerifier.Policy unrestricted = new JwtVerifier.Policy("issuer", Collections.emptyList(), false, 0);
        JwtVerifier.verify(token(HEADER, "{\"iss\":\"issuer\"}", first), jwks, unrestricted, NOW);
        assertThrows(
                JwtVerifier.JwtVerificationException.class,
                () -> JwtVerifier.verify(
                        token(HEADER, "{\"iss\":\"issuer\",\"aud\":123}", first), jwks, unrestricted, NOW));
    }

    @Test
    void expirationPresenceIsControlledOnlyByPolicy() throws Exception {
        String missing = token(HEADER, "{\"iss\":\"issuer\",\"aud\":\"service\"}", first);
        verify(missing);
        reject(missing, policy(true, 0), NOW);
        JwtVerifier.verify(token(HEADER, CLAIMS, first), jwks, policy(true, 0), NOW);
    }

    @Test
    void expirationAndNotBeforeUseControlledClockAndExactSkewBoundaries() throws Exception {
        String exactExpiration = token(HEADER, CLAIMS.replace("1100", "1000"), first);
        reject(exactExpiration);
        JwtVerifier.verify(exactExpiration, jwks, policy(false, 1), NOW);
        reject(exactExpiration, policy(false, 1), NOW.plusSeconds(1));
        String expired = token(HEADER, CLAIMS.replace("1100", "700"), first);
        reject(expired, policy(false, 300), NOW);
        JwtVerifier.verify(expired, jwks, policy(false, 300), NOW.minusNanos(1));
        String future = token(HEADER, CLAIMS.replace("900", "1300"), first);
        reject(future);
        reject(future, policy(false, 299), NOW);
        JwtVerifier.verify(future, jwks, policy(false, 300), NOW);
        reject(future, policy(false, 300), NOW.minusNanos(1));
        verify(token(HEADER, CLAIMS.replace("900", "1000"), first));
    }

    @Test
    void numericDatesAreStrictNumbersIncludingFractionsWithoutOverflow() throws Exception {
        String fraction = token(HEADER, CLAIMS.replace("1100", "1000.5").replace("900", "1000.25"), first);
        reject(fraction);
        JwtVerifier.verify(fraction, jwks, policy(false, 0), NOW.plusNanos(250000000));
        reject(fraction, policy(false, 0), NOW.plusNanos(500000000));
        for (String value :
                Arrays.asList("null", "\"1100\"", "true", "[]", "{}", "9223372036854775808", "-9223372036854775809")) {
            reject(token(HEADER, CLAIMS.replace("1100", value), first));
            reject(token(HEADER, CLAIMS.replace("900", value), first));
        }
        String maxDate = token(HEADER, CLAIMS.replace("1100", "9223372036854775807"), first);
        JwtVerifier.verify(maxDate, jwks, policy(false, 300), Instant.MAX);
        String minDate = token(HEADER, CLAIMS.replace("900", "-9223372036854775808"), first);
        JwtVerifier.verify(minDate, jwks, policy(false, 300), Instant.MIN);
    }

    @Test
    void trustedPolicyIsBoundedAndDefensivelyCopied() throws Exception {
        for (long skew : new long[] {-1, 301, Long.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> policy(false, skew));
        }
        assertThrows(
                IllegalArgumentException.class, () -> new JwtVerifier.Policy(null, Collections.emptyList(), false, 0));
        assertThrows(
                IllegalArgumentException.class, () -> new JwtVerifier.Policy("", Collections.emptyList(), false, 0));
        assertThrows(IllegalArgumentException.class, () -> new JwtVerifier.Policy("issuer", null, false, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> new JwtVerifier.Policy("issuer", Arrays.asList("service", null), false, 0));
        List<String> audiences = new ArrayList<>(Collections.singletonList("service"));
        JwtVerifier.Policy policy = new JwtVerifier.Policy("issuer", audiences, false, 0);
        audiences.clear();
        audiences.add("wrong");
        JwtVerifier.verify(token(HEADER, CLAIMS, first), jwks, policy, NOW);
        reject(token(HEADER, CLAIMS.replace("service", "wrong"), first), policy, NOW);
    }

    @Test
    void rejectsDuplicateJsonMembersIncludingEscapedAndNestedNullMembers() throws Exception {
        for (String header : Arrays.asList(add(HEADER, "\"alg\":\"RS256\""), add(HEADER, "\"\\u0061lg\":\"HS256\""))) {
            reject(token(header, CLAIMS, first));
        }
        for (String payload : Arrays.asList(
                add(CLAIMS, "\"iss\":\"issuer\""),
                add(CLAIMS, "\"\\u0069ss\":\"issuer\""),
                add(CLAIMS, "\"nested\":{\"x\":null,\"x\":1}"),
                add(CLAIMS, "\"nested\":[{\"x\":1,\"x\":2}]"))) {
            reject(token(HEADER, payload, first));
        }
        String valid = token(HEADER, CLAIMS, first);
        reject(valid, add(jwks, "\"keys\":[]"));
        reject(valid, keySet(add(firstJwk, "\"kid\":\"one\"")));
        reject(valid, keySet(add(firstJwk, "\"\\u006e\":\"AQ\"")));
    }

    @Test
    void rejectsMalformedJsonAndMaliciousNumbers() throws Exception {
        for (String invalid : Arrays.asList(
                "NaN",
                "Infinity",
                "-Infinity",
                "+1",
                "01",
                "-01",
                ".1",
                "1.",
                "1e",
                "1e+",
                "1e2147483648",
                "1e-2147483648",
                "1e129",
                "1e-129",
                repeat('9', 65))) {
            reject(token(HEADER, add(CLAIMS, "\"arbitrary\":" + invalid), first));
        }
        for (String payload : Arrays.asList(
                "[]",
                "null",
                "true",
                "1",
                CLAIMS + "{}",
                "\uFEFF" + CLAIMS,
                CLAIMS.substring(0, CLAIMS.length() - 1) + ",}",
                "{\"iss\":\"issuer\",}",
                "{\"a\":/*comment*/1}",
                "{\"a\":[1,]}",
                "{\"a\":truefalse}",
                "{\"a\":'single'}",
                "{\"a\":\"raw\nline\"}")) {
            reject(token(HEADER, payload, first));
        }
    }

    @Test
    void rejectsInvalidUtf8AndUnpairedUnicodeSurrogates() throws Exception {
        byte[] prefix = "{\"iss\":\"issuer\",\"aud\":\"service\",\"x\":\"".getBytes(StandardCharsets.UTF_8);
        byte[] suffix = "\"}".getBytes(StandardCharsets.UTF_8);
        for (byte[] bad : Arrays.asList(
                new byte[] {(byte) 0xc3, 0x28},
                new byte[] {(byte) 0xc0, (byte) 0xaf},
                new byte[] {(byte) 0xed, (byte) 0xa0, (byte) 0x80},
                new byte[] {(byte) 0xff})) {
            reject(token(HEADER.getBytes(StandardCharsets.UTF_8), join(prefix, bad, suffix), first));
            reject(token(bad, CLAIMS.getBytes(StandardCharsets.UTF_8), first));
        }
        for (String bad : Arrays.asList("\\uD800", "\\uDC00", "\\uD800x", "\\uD800\\uD800", "\\uZZZZ", "\\x41")) {
            reject(token(HEADER, add(CLAIMS, "\"x\":\"" + bad + "\""), first));
            reject(token(HEADER, CLAIMS, first), keySet(add(firstJwk, "\"x\":\"" + bad + "\"")));
        }
        reject(token(HEADER, CLAIMS, first), jwks + '\uD800');
    }

    @Test
    void rejectsNoncanonicalBase64urlAndInvalidCompactShape() throws Exception {
        String valid = token(HEADER, CLAIMS, first);
        String[] segments = valid.split("\\.");
        for (String invalid : Arrays.asList(
                "",
                ".",
                "..",
                valid + ".extra",
                "Bearer " + valid,
                " " + valid,
                valid + "\n",
                segments[0] + "." + segments[1] + ".",
                "." + segments[1] + "." + segments[2],
                segments[0] + ".." + segments[2],
                segments[0] + "." + segments[1] + ".A")) {
            reject(invalid);
        }
        for (int i = 0; i < segments.length; i++) {
            String[] changed = segments.clone();
            changed[i] += "=";
            reject(String.join(".", changed));
            changed[i] = "+" + segments[i].substring(1);
            reject(String.join(".", changed));
            changed[i] = "/" + segments[i].substring(1);
            reject(String.join(".", changed));
            changed[i] = "é" + segments[i].substring(1);
            reject(String.join(".", changed));
        }
        // A 2048-bit signature has two unused base64 bits in its last character.
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        char last = segments[2].charAt(segments[2].length() - 1);
        int canonical = alphabet.indexOf(last);
        assertEquals(0, canonical % 16);
        String noncanonical = segments[2].substring(0, segments[2].length() - 1) + alphabet.charAt(canonical + 1);
        assertTrue(Arrays.equals(
                Base64.getUrlDecoder().decode(segments[2]),
                Base64.getUrlDecoder().decode(noncanonical)));
        reject(segments[0] + "." + segments[1] + "." + noncanonical);
    }

    @Test
    void enforcesDecodedSegmentAndCompactByteLimits() throws Exception {
        verify(token(pad(HEADER, JwtVerifier.MAX_HEADER_BYTES), CLAIMS, first));
        verify(token(HEADER, pad(CLAIMS, JwtVerifier.MAX_PAYLOAD_BYTES), first));
        reject(token(pad(HEADER, JwtVerifier.MAX_HEADER_BYTES + 1), CLAIMS, first));
        reject(token(HEADER, pad(CLAIMS, JwtVerifier.MAX_PAYLOAD_BYTES + 1), first));
        String[] segments = token(HEADER, CLAIMS, first).split("\\.");
        reject(segments[0] + "." + segments[1] + "." + encode(new byte[JwtVerifier.MAX_SIGNATURE_BYTES + 1]));
        reject(segments[0] + "." + segments[1] + "." + encode(new byte[255]));
        String oversized =
                token(pad(HEADER, JwtVerifier.MAX_HEADER_BYTES), pad(CLAIMS, JwtVerifier.MAX_PAYLOAD_BYTES), first);
        assertTrue(oversized.length() > JwtVerifier.MAX_TOKEN_BYTES);
        reject(oversized);
        String exact = token(pad(HEADER, 3838), pad(CLAIMS, 8191), first);
        assertEquals(JwtVerifier.MAX_TOKEN_BYTES, exact.length());
        verify(exact);
        String overByOne = token(pad(HEADER, 3839), pad(CLAIMS, 8191), first);
        assertEquals(JwtVerifier.MAX_TOKEN_BYTES + 1, overByOne.length());
        reject(overByOne);
        reject(repeat('a', JwtVerifier.MAX_TOKEN_BYTES + 1));
    }

    @Test
    void enforcesJwksByteStringAndKeyCountLimits() throws Exception {
        String valid = token(HEADER, CLAIMS, first);
        verifyWith(valid, pad(jwks, JwtVerifier.MAX_JWKS_BYTES));
        reject(valid, pad(jwks, JwtVerifier.MAX_JWKS_BYTES + 1));
        String labels = "[" + String.join(",", Collections.nCopies(400, "\"" + repeat('雪', 1024) + "\"")) + "]";
        String multibyte = add(jwks, "\"labels\":" + labels);
        assertTrue(multibyte.length() < JwtVerifier.MAX_JWKS_BYTES);
        assertTrue(multibyte.getBytes(StandardCharsets.UTF_8).length > JwtVerifier.MAX_JWKS_BYTES);
        reject(valid, multibyte);
        reject(valid, keySet(add(firstJwk, "\"note\":\"" + repeat('a', JwtStrictJson.MAX_STRING_CHARS + 1) + "\"")));
        verifyWith(valid, keySet(add(firstJwk, "\"note\":\"" + repeat('a', JwtStrictJson.MAX_STRING_CHARS) + "\"")));
        List<String> keys = new ArrayList<>();
        keys.add(firstJwk);
        for (int i = 1; i < JwtVerifier.MAX_KEYS; i++) {
            keys.add("{\"kty\":\"EC\",\"kid\":\"ec" + i + "\"}");
        }
        verifyWith(valid, keySet(keys.toArray(new String[0])));
        keys.add("{\"kty\":\"EC\",\"kid\":\"extra\"}");
        reject(valid, keySet(keys.toArray(new String[0])));
        for (String invalid :
                Arrays.asList("{}", "{\"keys\":[]}", "{\"keys\":null}", "{\"keys\":{}}", "{\"keys\":[null]}")) {
            reject(valid, invalid);
        }
    }

    @Test
    void enforcesDepthAndNodeBudgetsForAllJsonInputs() throws Exception {
        String allowed = nested(15);
        verify(token(HEADER, add(CLAIMS, "\"nested\":" + allowed), first));
        reject(token(HEADER, add(CLAIMS, "\"nested\":" + nested(16)), first));
        reject(token(add(HEADER, "\"nested\":" + nested(16)), CLAIMS, first));
        String valid = token(HEADER, CLAIMS, first);
        verifyWith(valid, keySet(add(firstJwk, "\"nested\":" + nested(13))));
        reject(valid, keySet(add(firstJwk, "\"nested\":" + nested(14))));
        String many = "[" + String.join(",", Collections.nCopies(JwtStrictJson.MAX_NODES, "0")) + "]";
        assertTrue(add(CLAIMS, "\"many\":" + many).length() > JwtVerifier.MAX_PAYLOAD_BYTES);
        // JWKS and direct JWT-only parser checks exercise the node bound separately from byte limits.
        reject(valid, keySet(add(firstJwk, "\"many\":" + many)));
        assertThrows(
                JwtVerifier.JwtVerificationException.class,
                () -> JwtStrictJson.object(("{\"many\":" + many + "}").getBytes(StandardCharsets.UTF_8)));
        String within = "[" + String.join(",", Collections.nCopies(4000, "0")) + "]";
        verify(token(HEADER, add(CLAIMS, "\"many\":" + within), first));
    }

    @Test
    void normalizesOnlyVerifiedClaimsWithoutChangingOriginalPayload() throws Exception {
        String payload = add(CLAIMS, "\"scope\":\" read  write\\tadmin\\n \",\"nested\":{\"roles\":[\"user\"]}");
        String compact = token(HEADER, payload, first);
        JwtVerifier.VerifiedClaims original = verify(compact);
        JwtVerifier.VerifiedClaims normalized = original.normalizeSpaceDelimited("scope");
        assertEquals(" read  write\tadmin\n ", original.getClaims().get("scope"));
        assertEquals(
                Arrays.asList("read", "write", "admin"), normalized.getClaims().get("scope"));
        assertNotEquals(original.getClaims(), normalized.getClaims());
        assertEquals(original.getClaims(), verify(compact).getClaims());
        assertSame(original, original.normalizeSpaceDelimited("absent"));
        assertFalse(normalized.getClaims().containsKey("principal"));
        assertFalse(normalized.getClaims().containsKey("authorization"));
        JwtVerifier.VerifiedClaims blank = verify(token(HEADER, add(CLAIMS, "\"scope\":\" \""), first));
        assertEquals(
                Collections.emptyList(),
                blank.normalizeSpaceDelimited("scope").getClaims().get("scope"));
        assertThrows(JwtVerifier.JwtVerificationException.class, () -> original.normalizeSpaceDelimited("exp"));
        assertThrows(JwtVerifier.JwtVerificationException.class, () -> original.normalizeSpaceDelimited(null));
    }

    @Test
    @SuppressWarnings("unchecked")
    void returnedClaimsAndAllNestedCollectionsAreImmutable() throws Exception {
        JwtVerifier.VerifiedClaims verified = verify(token(
                HEADER,
                add(
                        CLAIMS,
                        "\"scope\":\"read write\",\"nested\":{\"roles\":[\"user\",{\"enabled\":true}]},\"nullable\":null"),
                first));
        Map<String, Object> claims = verified.getClaims();
        Map<String, Object> nested = (Map<String, Object>) claims.get("nested");
        List<Object> roles = (List<Object>) nested.get("roles");
        Map<String, Object> role = (Map<String, Object>) roles.get(1);
        assertThrows(UnsupportedOperationException.class, () -> claims.put("principal", "spoof"));
        assertThrows(UnsupportedOperationException.class, claims::clear);
        assertThrows(
                UnsupportedOperationException.class,
                () -> claims.entrySet().iterator().next().setValue("spoof"));
        assertThrows(UnsupportedOperationException.class, () -> nested.put("roles", Collections.emptyList()));
        assertThrows(UnsupportedOperationException.class, () -> roles.add("admin"));
        assertThrows(UnsupportedOperationException.class, () -> role.put("enabled", false));
        List<Object> scope = (List<Object>)
                verified.normalizeSpaceDelimited("scope").getClaims().get("scope");
        assertThrows(UnsupportedOperationException.class, () -> scope.add("admin"));
        assertTrue(claims.containsKey("nullable"));
        assertNull(claims.get("nullable"));
    }

    @Test
    void errorsHaveFixedSafeMessageNoCauseStackOrSensitiveData() throws Exception {
        String invalid = token(HEADER, add(CLAIMS.replace("1100", "1"), "\"secret\":\"private-claim-value\""), first);
        JwtVerifier.JwtVerificationException failure =
                assertThrows(JwtVerifier.JwtVerificationException.class, () -> verify(invalid));
        assertEquals("JWT verification failed", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getStackTrace().length);
        assertFalse(failure.toString().contains(invalid));
        assertFalse(failure.toString().contains("private-claim-value"));
        assertFalse(failure.toString().contains(firstJwk));
        reject(null);
        reject(token(HEADER, CLAIMS, first), (String) null);
        assertThrows(JwtVerifier.JwtVerificationException.class, () -> JwtVerifier.verify(invalid, jwks, null, NOW));
        assertThrows(
                JwtVerifier.JwtVerificationException.class,
                () -> JwtVerifier.verify(invalid, jwks, policy(false, 0), null));
    }

    private static JwtVerifier.Policy policy(boolean requireExpiration, long skew) {
        return new JwtVerifier.Policy("issuer", Collections.singletonList("service"), requireExpiration, skew);
    }

    private static JwtVerifier.VerifiedClaims verify(String token) {
        return JwtVerifier.verify(token, jwks, policy(false, 0), NOW);
    }

    private static void verifyWith(String token, String keys) {
        assertEquals(
                "issuer",
                JwtVerifier.verify(token, keys, policy(false, 0), NOW)
                        .getClaims()
                        .get("iss"));
    }

    private static void reject(String token) {
        reject(token, jwks);
    }

    private static void reject(String token, String keys) {
        JwtVerifier.JwtVerificationException failure = assertThrows(
                JwtVerifier.JwtVerificationException.class,
                () -> JwtVerifier.verify(token, keys, policy(false, 0), NOW));
        assertEquals("JWT verification failed", failure.getMessage());
        assertNull(failure.getCause());
    }

    private static void reject(String token, JwtVerifier.Policy policy, Instant now) {
        assertThrows(JwtVerifier.JwtVerificationException.class, () -> JwtVerifier.verify(token, jwks, policy, now));
    }

    private static KeyPair rsa(int bits) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(bits);
        return generator.generateKeyPair();
    }

    private static String jwk(KeyPair pair, String kid) {
        return add(bareJwk(pair, kid), "\"alg\":\"RS256\",\"use\":\"sig\",\"key_ops\":[\"verify\"]");
    }

    private static String bareJwk(KeyPair pair, String kid) {
        RSAPublicKey key = (RSAPublicKey) pair.getPublic();
        return "{\"kty\":\"RSA\",\"n\":\"" + integer(key.getModulus()) + "\",\"e\":\""
                + integer(key.getPublicExponent()) + "\"" + (kid == null ? "" : ",\"kid\":\"" + kid + "\"") + "}";
    }

    private static String integer(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes[0] == 0 && bytes.length > 1) {
            bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return encode(bytes);
    }

    private static String keySet(String... keys) {
        return "{\"keys\":[" + String.join(",", keys) + "]}";
    }

    private static String token(String header, String payload, KeyPair key) throws Exception {
        return token(header.getBytes(StandardCharsets.UTF_8), payload.getBytes(StandardCharsets.UTF_8), key);
    }

    private static String token(byte[] header, byte[] payload, KeyPair key) throws Exception {
        String input = encode(header) + "." + encode(payload);
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key.getPrivate());
        signature.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + encode(signature.sign());
    }

    private static String encode(String value) {
        return encode(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String encode(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static String add(String object, String members) {
        return object.substring(0, object.length() - 1) + "," + members + "}";
    }

    private static String repeat(char character, int count) {
        char[] characters = new char[count];
        Arrays.fill(characters, character);
        return new String(characters);
    }

    private static String pad(String json, int bytes) {
        return json + repeat(' ', bytes - json.getBytes(StandardCharsets.UTF_8).length);
    }

    private static String nested(int depth) {
        return repeat('[', depth) + "0" + repeat(']', depth);
    }

    private static byte[] join(byte[]... arrays) {
        int size = 0;
        for (byte[] array : arrays) {
            size += array.length;
        }
        byte[] joined = new byte[size];
        int offset = 0;
        for (byte[] array : arrays) {
            System.arraycopy(array, 0, joined, offset, array.length);
            offset += array.length;
        }
        return joined;
    }
}

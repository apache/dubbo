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
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bounded RS256 verification only. The caller supplies trusted policy, time and accepted JWKS;
 * this core performs no I/O, caching, request extraction, or transport authentication.
 */
public final class JwtVerifier {
    public static final int MAX_TOKEN_BYTES = 16 * 1024;
    public static final int MAX_HEADER_BYTES = 4 * 1024;
    public static final int MAX_PAYLOAD_BYTES = 8 * 1024;
    public static final int MAX_SIGNATURE_BYTES = 1024;
    public static final int MAX_JWKS_BYTES = 1024 * 1024;
    public static final int MAX_KEYS = 64;
    public static final int MAX_CLOCK_SKEW_SECONDS = 300;

    private JwtVerifier() {}

    /**
     * Verifies the original compact header.payload bytes with a public key from acceptedJwks.
     * All token/key/claim failures have the same safe exception, without an attacker-controlled cause.
     * Empty policy audiences means no audience restriction; requireExpiration is never implicit.
     */
    public static VerifiedClaims verify(String compactJwt, String acceptedJwks, Policy policy, Instant now) {
        try {
            if (compactJwt == null || compactJwt.length() > MAX_TOKEN_BYTES || policy == null || now == null) {
                throw invalid();
            }
            int first = compactJwt.indexOf('.');
            int second = compactJwt.indexOf('.', first + 1);
            if (first <= 0 || second <= first + 1 || compactJwt.indexOf('.', second + 1) >= 0) {
                throw invalid();
            }
            byte[] headerBytes = decode(compactJwt.substring(0, first), MAX_HEADER_BYTES);
            byte[] payloadBytes = decode(compactJwt.substring(first + 1, second), MAX_PAYLOAD_BYTES);
            byte[] signatureBytes = decode(compactJwt.substring(second + 1), MAX_SIGNATURE_BYTES);
            Map<String, Object> header = JwtStrictJson.object(headerBytes);
            if (!"RS256".equals(header.get("alg"))
                    || header.containsKey("crit")
                    || header.containsKey("b64")
                    || header.containsKey("jku")
                    || header.containsKey("x5u")
                    || header.containsKey("jwk")) {
                throw invalid();
            }
            String kid = optionalString(header, "kid");
            Map<String, Object> claims = JwtStrictJson.object(payloadBytes);
            RSAPublicKey key = selectKey(acceptedJwks, kid);
            if (signatureBytes.length != (key.getModulus().bitLength() + 7) / 8) {
                throw invalid();
            }
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(key);
            // Every segment has already been restricted to ASCII base64url; do not reserialize JSON.
            verifier.update(compactJwt.substring(0, second).getBytes(StandardCharsets.US_ASCII));
            if (!verifier.verify(signatureBytes)) {
                throw invalid();
            }
            validateClaims(claims, policy, now);
            return new VerifiedClaims(claims);
        } catch (GeneralSecurityException | RuntimeException error) {
            throw invalid();
        }
    }

    private static RSAPublicKey selectKey(String acceptedJwks, String kid) throws GeneralSecurityException {
        Map<String, Object> jwks = JwtStrictJson.object(utf8(acceptedJwks));
        rejectKeySources(jwks);
        Object entries = jwks.get("keys");
        if (!(entries instanceof List) || ((List<?>) entries).isEmpty() || ((List<?>) entries).size() > MAX_KEYS) {
            throw invalid();
        }
        Set<String> kids = new HashSet<>();
        List<RSAPublicKey> usable = new ArrayList<>();
        RSAPublicKey selected = null;
        for (Object entry : (List<?>) entries) {
            Map<String, Object> jwk = JwtStrictJson.object(entry);
            rejectKeySources(jwk);
            String keyKid = optionalString(jwk, "kid");
            if (keyKid != null && !kids.add(keyKid)) {
                throw invalid();
            }
            String kty = requiredString(jwk, "kty");
            String use = optionalString(jwk, "use");
            String alg = optionalString(jwk, "alg");
            boolean operationsPermitVerification = verificationOperations(jwk);
            if (!"RSA".equals(kty)
                    || (use != null && !"sig".equals(use))
                    || (alg != null && !"RS256".equals(alg))
                    || !operationsPermitVerification) {
                continue;
            }
            BigInteger modulus = unsignedInteger(requiredString(jwk, "n"), MAX_SIGNATURE_BYTES);
            BigInteger exponent = unsignedInteger(requiredString(jwk, "e"), MAX_SIGNATURE_BYTES);
            if (modulus.bitLength() < 2048
                    || modulus.bitLength() > 8192
                    || !modulus.testBit(0)
                    || exponent.compareTo(BigInteger.valueOf(3)) < 0
                    || exponent.compareTo(modulus) >= 0
                    || !exponent.testBit(0)) {
                throw invalid();
            }
            RSAPublicKey key = (RSAPublicKey)
                    KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent));
            usable.add(key);
            if (kid != null && kid.equals(keyKid)) {
                selected = key;
            }
        }
        if (kid == null) {
            if (usable.size() != 1) {
                throw invalid();
            }
            selected = usable.get(0);
        }
        if (selected == null) {
            throw invalid();
        }
        return selected;
    }

    private static boolean verificationOperations(Map<String, Object> jwk) {
        if (!jwk.containsKey("key_ops")) {
            return true;
        }
        Object operations = jwk.get("key_ops");
        if (!(operations instanceof List) || ((List<?>) operations).isEmpty()) {
            throw invalid();
        }
        Set<String> unique = new HashSet<>();
        for (Object operation : (List<?>) operations) {
            if (!(operation instanceof String) || ((String) operation).isEmpty() || !unique.add((String) operation)) {
                throw invalid();
            }
        }
        // This verification-only subset never accepts signing/encryption-capable key metadata.
        return unique.size() == 1 && unique.contains("verify");
    }

    private static void rejectKeySources(Map<String, Object> jwk) {
        for (String member : new String[] {"jku", "x5u", "d", "p", "q", "dp", "dq", "qi", "oth", "k"}) {
            if (jwk.containsKey(member)) {
                throw invalid();
            }
        }
    }

    private static BigInteger unsignedInteger(String encoded, int limit) {
        byte[] bytes = decode(encoded, limit);
        if (bytes[0] == 0) {
            throw invalid();
        }
        return new BigInteger(1, bytes);
    }

    private static byte[] decode(String encoded, int limit) {
        if (encoded.isEmpty() || encoded.length() > (limit * 4 + 2) / 3 || encoded.length() % 4 == 1) {
            throw invalid();
        }
        for (int i = 0; i < encoded.length(); i++) {
            char c = encoded.charAt(i);
            if (!(c >= 'A' && c <= 'Z') && !(c >= 'a' && c <= 'z') && !(c >= '0' && c <= '9') && c != '-' && c != '_') {
                throw invalid();
            }
        }
        byte[] decoded = Base64.getUrlDecoder().decode(encoded);
        if (decoded.length > limit
                || !Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(decoded)
                        .equals(encoded)) {
            throw invalid();
        }
        return decoded;
    }

    private static byte[] utf8(String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_JWKS_BYTES) {
            throw invalid();
        }
        try {
            java.nio.ByteBuffer encoded = StandardCharsets.UTF_8
                    .newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(text));
            if (encoded.remaining() > MAX_JWKS_BYTES) {
                throw invalid();
            }
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException error) {
            throw invalid();
        }
    }

    private static String requiredString(Map<String, Object> object, String name) {
        String value = optionalString(object, name);
        if (value == null) {
            throw invalid();
        }
        return value;
    }

    private static String optionalString(Map<String, Object> object, String name) {
        if (!object.containsKey(name)) {
            return null;
        }
        Object value = object.get(name);
        if (!(value instanceof String) || ((String) value).isEmpty()) {
            throw invalid();
        }
        return (String) value;
    }

    private static void validateClaims(Map<String, Object> claims, Policy policy, Instant now) {
        if (!policy.issuer.equals(requiredString(claims, "iss"))) {
            throw invalid();
        }
        List<String> audiences = new ArrayList<>();
        if (claims.containsKey("aud")) {
            Object audience = claims.get("aud");
            if (audience instanceof String) {
                audiences.add(requiredString(claims, "aud"));
            } else if (audience instanceof List && !((List<?>) audience).isEmpty()) {
                for (Object item : (List<?>) audience) {
                    if (!(item instanceof String) || ((String) item).isEmpty()) {
                        throw invalid();
                    }
                    audiences.add((String) item);
                }
            } else {
                throw invalid();
            }
        }
        if (!policy.audiences.isEmpty() && Collections.disjoint(policy.audiences, audiences)) {
            throw invalid();
        }
        BigDecimal current = BigDecimal.valueOf(now.getEpochSecond()).add(BigDecimal.valueOf(now.getNano(), 9));
        BigDecimal skew = BigDecimal.valueOf(policy.clockSkewSeconds);
        BigDecimal expiration = numericDate(claims, "exp");
        BigDecimal notBefore = numericDate(claims, "nbf");
        if ((policy.requireExpiration && expiration == null)
                || (expiration != null && current.compareTo(expiration.add(skew)) >= 0)
                || (notBefore != null && current.add(skew).compareTo(notBefore) < 0)) {
            throw invalid();
        }
        // iat is preserved, not used for age/authentication decisions by this contract.
    }

    private static BigDecimal numericDate(Map<String, Object> claims, String name) {
        if (!claims.containsKey(name)) {
            return null;
        }
        Object value = claims.get(name);
        if (!(value instanceof BigDecimal)) {
            throw invalid();
        }
        BigDecimal number = (BigDecimal) value;
        if (number.compareTo(BigDecimal.valueOf(Long.MIN_VALUE)) < 0
                || number.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) > 0) {
            throw invalid();
        }
        return number;
    }

    static JwtVerificationException invalid() {
        return new JwtVerificationException();
    }

    /** Trusted, immutable verifier configuration; no Envoy wire-model dependency. */
    public static final class Policy {
        private final String issuer;
        private final Set<String> audiences;
        private final boolean requireExpiration;
        private final long clockSkewSeconds;

        public Policy(String issuer, Collection<String> audiences, boolean requireExpiration, long clockSkewSeconds) {
            if (issuer == null
                    || issuer.isEmpty()
                    || issuer.length() > JwtStrictJson.MAX_STRING_CHARS
                    || audiences == null
                    || audiences.size() > JwtStrictJson.MAX_NODES
                    || clockSkewSeconds < 0
                    || clockSkewSeconds > MAX_CLOCK_SKEW_SECONDS) {
                throw new IllegalArgumentException("Invalid JWT verification policy");
            }
            Set<String> copy = new LinkedHashSet<>();
            for (String audience : audiences) {
                if (audience == null || audience.isEmpty() || audience.length() > JwtStrictJson.MAX_STRING_CHARS) {
                    throw new IllegalArgumentException("Invalid JWT verification policy");
                }
                copy.add(audience);
            }
            this.issuer = issuer;
            this.audiences = Collections.unmodifiableSet(copy);
            this.requireExpiration = requireExpiration;
            this.clockSkewSeconds = clockSkewSeconds;
        }
    }

    /**
     * Verified claims for internal RBAC evaluation only, never logs/metrics or request headers.
     * Only successful verification can construct this type; no TLS principal is added to claims.
     */
    public static final class VerifiedClaims {
        private final Map<String, Object> claims;

        private VerifiedClaims(Map<String, Object> claims) {
            this.claims = immutableObject(claims);
        }

        public Map<String, Object> getClaims() {
            return claims;
        }

        /**
         * Trusted normalization configuration only: split the named string on ASCII whitespace.
         * Produces a separate immutable RBAC view without modifying the verified payload view.
         */
        public VerifiedClaims normalizeSpaceDelimited(String field) {
            if (field == null || field.isEmpty() || field.length() > JwtStrictJson.MAX_STRING_CHARS) {
                throw invalid();
            }
            if (!claims.containsKey(field)) {
                return this;
            }
            Object value = claims.get(field);
            if (!(value instanceof String)) {
                throw invalid();
            }
            String text = (String) value;
            List<String> normalized = new ArrayList<>();
            int position = 0;
            while (position < text.length()) {
                while (position < text.length() && asciiWhitespace(text.charAt(position))) {
                    position++;
                }
                int start = position;
                while (position < text.length() && !asciiWhitespace(text.charAt(position))) {
                    position++;
                }
                if (start < position) {
                    normalized.add(text.substring(start, position));
                }
            }
            Map<String, Object> copy = new LinkedHashMap<>(claims);
            copy.put(field, normalized);
            return new VerifiedClaims(copy);
        }

        private static boolean asciiWhitespace(char c) {
            return c == ' ' || (c >= '\t' && c <= '\r');
        }

        private static Map<String, Object> immutableObject(Map<String, Object> input) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : input.entrySet()) {
                copy.put(entry.getKey(), immutable(entry.getValue()));
            }
            return Collections.unmodifiableMap(copy);
        }

        private static Object immutable(Object value) {
            if (value instanceof Map) {
                return immutableObject(JwtStrictJson.object(value));
            }
            if (value instanceof List) {
                List<Object> copy = new ArrayList<>();
                for (Object element : (List<?>) value) {
                    copy.add(immutable(element));
                }
                return Collections.unmodifiableList(copy);
            }
            // Parser scalars are only immutable String, BigDecimal, Boolean, or null.
            return value;
        }
    }

    public static final class JwtVerificationException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private JwtVerificationException() {
            super("JWT verification failed", null, false, false);
        }
    }
}

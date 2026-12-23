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

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import com.google.protobuf.util.JsonFormat;

import static org.apache.dubbo.xds.security.JwtWireSchema.invalid;

/**
 * Immutable, bounded JWT policy compilation only. Parsing does not fetch keys, verify tokens,
 * publish metadata, accept xDS resources or authenticate a TLS principal. InboundPolicy must
 * continue to NACK mandatory JWT filters until a separate enforcement implementation is wired.
 */
public final class JwtPolicy {
    public static final String TYPE_URL =
            "type.googleapis.com/envoy.extensions.filters.http.jwt_authn.v3.JwtAuthentication";
    public static final String METADATA_NAMESPACE = "envoy.filters.http.jwt_authn";
    public static final int MAX_CONFIG_BYTES = 1024 * 1024;
    public static final int MAX_JWKS_BYTES = 1024 * 1024;
    public static final int MAX_REQUIREMENT_DEPTH = 16;

    private final Map<String, Provider> providers;
    private final Map<String, Requirement> namedRequirements;
    private final List<Rule> rules;

    private JwtPolicy(Map<String, Provider> providers, Map<String, Requirement> namedRequirements, List<Rule> rules) {
        this.providers = Collections.unmodifiableMap(new LinkedHashMap<>(providers));
        this.namedRequirements = Collections.unmodifiableMap(new LinkedHashMap<>(namedRequirements));
        this.rules = immutable(rules);
    }

    public static JwtPolicy parse(Any config) {
        if (config == null
                || !TYPE_URL.equals(config.getTypeUrl())
                || !config.getUnknownFields().asMap().isEmpty()
                || config.getValue().size() > MAX_CONFIG_BYTES) {
            throw invalid();
        }
        return parse(config.getValue().toByteArray());
    }

    public static JwtPolicy parse(byte[] config) {
        try {
            JwtWireSchema.Node root = JwtWireSchema.decode(config);
            Map<String, Provider> providers = new LinkedHashMap<>();
            for (Object entry : root.values(1)) {
                JwtWireSchema.Node item = (JwtWireSchema.Node) entry;
                String name = nonempty(item.string(1));
                if (!item.has(2) || providers.putIfAbsent(name, provider(item.node(2))) != null) {
                    throw invalid();
                }
            }
            Map<String, Requirement> named = new LinkedHashMap<>();
            for (Object entry : root.values(5)) {
                JwtWireSchema.Node item = (JwtWireSchema.Node) entry;
                String name = nonempty(item.string(1));
                if (!item.has(2) || named.putIfAbsent(name, requirement(item.node(2), providers)) != null) {
                    throw invalid();
                }
            }
            List<Rule> rules = new ArrayList<>();
            for (Object entry : root.values(2)) {
                JwtWireSchema.Node item = (JwtWireSchema.Node) entry;
                JwtWireSchema.Node match = item.node(1);
                if (!item.has(1) || !match.has(1) || !"/".equals(match.string(1))) {
                    throw invalid();
                }
                String name = item.string(3);
                Requirement requirement;
                if (item.has(3)) {
                    requirement = named.get(nonempty(name));
                    if (requirement == null) {
                        throw invalid();
                    }
                } else {
                    // Envoy's empty requirement (including a rule with no requirement) disables verification.
                    requirement = requirement(item.node(2), providers);
                }
                boolean caseSensitive = !match.has(4) || match.node(4).number(1) == 1;
                rules.add(new Rule(requirement, name, caseSensitive));
            }
            return new JwtPolicy(providers, named, rules);
        } catch (RuntimeException error) {
            throw invalid();
        }
    }

    public Map<String, Provider> getProviders() {
        return providers;
    }

    public Map<String, Requirement> getNamedRequirements() {
        return namedRequirements;
    }
    /** Ordered first-match rules; no matching rule means no JWT requirement, not ALLOW_MISSING. */
    public List<Rule> getRules() {
        return rules;
    }

    private static Provider provider(JwtWireSchema.Node node) {
        String issuer = nonempty(node.string(1));
        List<String> audiences = strings(node, 2);
        List<Header> headers = new ArrayList<>();
        for (Object entry : node.values(6)) {
            JwtWireSchema.Node header = (JwtWireSchema.Node) entry;
            String name = nonempty(header.string(1)).toLowerCase(Locale.ROOT);
            String prefix = header.string(2);
            if (!name.matches("[a-z0-9!#$%&'*+.^_`|~-]+") || (!prefix.isEmpty() && !"Bearer ".equals(prefix))) {
                throw invalid();
            }
            for (Header previous : headers) {
                if (previous.name.equals(name)) {
                    throw invalid();
                }
            }
            headers.add(new Header(name, prefix));
        }
        // Envoy's implicit locations include query access_token, which this subset cannot enforce.
        if (headers.isEmpty()) {
            throw invalid();
        }
        String metadata = text(node.string(9));
        List<String> normalized = strings(node.node(18), 1);
        if (!normalized.isEmpty()
                && (metadata.isEmpty() || normalized.size() != 1 || !"scope".equals(normalized.get(0)))) {
            throw invalid();
        }
        long skew = node.number(10);
        // Envoy uses zero/unset as its 60-second default. Bound the supported subset to one hour.
        if (skew > 3600) {
            throw invalid();
        }
        JwksSource jwks;
        if (node.has(3)) {
            JwtWireSchema.Node remote = node.node(3);
            JwtWireSchema.Node http = remote.node(1);
            String uri = nonempty(http.string(1));
            String cluster = nonempty(http.string(2));
            try {
                URI parsed = new URI(uri);
                if ((!"https".equals(parsed.getScheme()) && !"http".equals(parsed.getScheme()))
                        || parsed.getHost() == null
                        || parsed.getRawUserInfo() != null
                        || parsed.getRawFragment() != null
                        || parsed.getPort() > 65535
                        || parsed.getPort() == 0) {
                    throw invalid();
                }
            } catch (Exception error) {
                throw invalid();
            }
            if (!remote.has(1) || !http.has(3)) {
                throw invalid();
            }
            Duration timeout = duration(http.node(3));
            Duration cache = remote.has(2) ? duration(remote.node(2)) : Duration.ofSeconds(600);
            jwks = new JwksSource(uri, cluster, timeout, cache, ByteString.EMPTY);
        } else if (node.has(4)) {
            JwtWireSchema.Node local = node.node(4);
            ByteString bytes;
            if (local.has(2)) {
                bytes = ByteString.copyFrom((byte[]) local.first(2, new byte[0]));
            } else if (local.has(3)) {
                bytes = ByteString.copyFromUtf8(local.string(3));
            } else {
                throw invalid();
            }
            validateInlineJwks(bytes);
            jwks = new JwksSource("", "", Duration.ZERO, Duration.ZERO, bytes);
        } else {
            throw invalid();
        }
        return new Provider(
                issuer, audiences, jwks, headers, node.number(5) == 1, metadata, normalized, skew == 0 ? 60 : skew);
    }

    private static void validateInlineJwks(ByteString bytes) {
        if (bytes.isEmpty() || bytes.size() > MAX_JWKS_BYTES || !bytes.isValidUtf8()) {
            throw invalid();
        }
        // Validate only the JSON key-set envelope. Key algorithms/material are a future verifier's responsibility.
        try {
            String document = bytes.toStringUtf8();
            try (JsonReader reader = new JsonReader(new StringReader(document))) {
                reader.setStrictness(Strictness.STRICT);
                jsonValue(reader, 0, new int[1]);
                if (reader.peek() != JsonToken.END_DOCUMENT) {
                    throw invalid();
                }
            }
            Struct.Builder json = Struct.newBuilder();
            JsonFormat.parser().merge(document, json);
            Value keys = json.getFieldsMap().get("keys");
            if (keys == null
                    || keys.getKindCase() != Value.KindCase.LIST_VALUE
                    || keys.getListValue().getValuesCount() == 0
                    || keys.getListValue().getValuesCount() > 64) {
                throw invalid();
            }
            for (Value key : keys.getListValue().getValuesList()) {
                Value type = key.getStructValue().getFieldsMap().get("kty");
                if (key.getKindCase() != Value.KindCase.STRUCT_VALUE
                        || type == null
                        || type.getKindCase() != Value.KindCase.STRING_VALUE
                        || type.getStringValue().isEmpty()) {
                    throw invalid();
                }
            }
        } catch (Exception error) {
            throw invalid();
        }
    }

    private static void jsonValue(JsonReader reader, int depth, int[] nodes) throws IOException {
        if (depth > MAX_REQUIREMENT_DEPTH || ++nodes[0] > 16384) {
            throw invalid();
        }
        switch (reader.peek()) {
            case BEGIN_OBJECT:
                reader.beginObject();
                HashSet<String> names = new HashSet<>();
                while (reader.hasNext()) {
                    if (!names.add(reader.nextName())) {
                        throw invalid();
                    }
                    jsonValue(reader, depth + 1, nodes);
                }
                reader.endObject();
                break;
            case BEGIN_ARRAY:
                reader.beginArray();
                while (reader.hasNext()) {
                    jsonValue(reader, depth + 1, nodes);
                }
                reader.endArray();
                break;
            case STRING:
            case NUMBER:
                reader.nextString();
                break;
            case BOOLEAN:
                reader.nextBoolean();
                break;
            case NULL:
                reader.nextNull();
                break;
            default:
                throw invalid();
        }
    }

    private static Duration duration(JwtWireSchema.Node node) {
        long seconds = node.number(1);
        long nanos = node.number(2);
        if (seconds < 0 || seconds > 315576000000L || nanos < 0 || nanos > 999999999 || (seconds == 0 && nanos == 0)) {
            throw invalid();
        }
        return Duration.ofSeconds(seconds, nanos);
    }

    private static Requirement requirement(JwtWireSchema.Node node, Map<String, Provider> providers) {
        if (node.has(1) || node.has(2)) {
            boolean override = node.has(2);
            JwtWireSchema.Node source = override ? node.node(2) : node;
            String provider = nonempty(source.string(1));
            if (!providers.containsKey(provider)) {
                throw invalid();
            }
            return new Requirement(
                    Kind.PROVIDER,
                    provider,
                    override,
                    override ? strings(source, 2) : Collections.emptyList(),
                    Collections.emptyList());
        }
        if (node.has(3) || node.has(4)) {
            List<Requirement> children = new ArrayList<>();
            for (Object entry : node.node(node.has(3) ? 3 : 4).values(1)) {
                children.add(requirement((JwtWireSchema.Node) entry, providers));
            }
            if (children.size() < 2) {
                throw invalid();
            }
            return new Requirement(node.has(3) ? Kind.ANY : Kind.ALL, "", false, Collections.emptyList(), children);
        }
        return new Requirement(
                node.has(6) ? Kind.ALLOW_MISSING : Kind.NONE,
                "",
                false,
                Collections.emptyList(),
                Collections.emptyList());
    }

    private static List<String> strings(JwtWireSchema.Node node, int field) {
        List<String> strings = new ArrayList<>();
        for (Object entry : node.values(field)) {
            String value = nonempty((String) entry);
            if (strings.contains(value)) {
                throw invalid();
            }
            strings.add(value);
        }
        return strings;
    }

    private static String text(String value) {
        if (value.length() > 8192) {
            throw invalid();
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                throw invalid();
            }
        }
        return value;
    }

    private static String nonempty(String value) {
        if (text(value).isEmpty()) {
            throw invalid();
        }
        return value;
    }

    private static <T> List<T> immutable(List<T> source) {
        return Collections.unmodifiableList(new ArrayList<>(source));
    }

    public enum Kind {
        /** Verification disabled; distinct from accepting missing but rejecting invalid tokens. */
        NONE,
        PROVIDER,
        ANY,
        ALL,
        /** Verify all extracted tokens: absence succeeds, any invalid token fails. Never fail-open. */
        ALLOW_MISSING
    }

    public static final class Provider {
        private final String issuer;
        private final List<String> audiences;
        private final JwksSource jwks;
        private final List<Header> headers;
        private final boolean forward;
        private final String metadata;
        private final List<String> normalized;
        private final long skew;

        private Provider(
                String issuer,
                List<String> audiences,
                JwksSource jwks,
                List<Header> headers,
                boolean forward,
                String metadata,
                List<String> normalized,
                long skew) {
            this.issuer = issuer;
            this.audiences = immutable(audiences);
            this.jwks = jwks;
            this.headers = immutable(headers);
            this.forward = forward;
            this.metadata = metadata;
            this.normalized = immutable(normalized);
            this.skew = skew;
        }

        public String getIssuer() {
            return issuer;
        }
        /** Empty means no audience restriction, not an empty acceptable audience set. */
        public List<String> getAudiences() {
            return audiences;
        }

        public JwksSource getJwksSource() {
            return jwks;
        }

        public List<Header> getFromHeaders() {
            return headers;
        }

        public boolean isForward() {
            return forward;
        }
        /** Future runtime may write this key only after successful cryptographic verification. */
        public String getPayloadInMetadata() {
            return metadata;
        }

        public List<String> getSpaceDelimitedClaims() {
            return normalized;
        }

        public long getClockSkewSeconds() {
            return skew;
        }
    }

    public static final class Header {
        private final String name;
        private final String prefix;

        private Header(String name, String prefix) {
            this.name = name;
            this.prefix = prefix;
        }

        public String getName() {
            return name;
        }
        /** Exact, case-sensitive prefix; empty means the entire header value is a token. */
        public String getValuePrefix() {
            return prefix;
        }
    }

    public static final class JwksSource {
        private final String uri;
        private final String cluster;
        private final Duration timeout;
        private final Duration cache;
        private final ByteString inline;

        private JwksSource(String uri, String cluster, Duration timeout, Duration cache, ByteString inline) {
            this.uri = uri;
            this.cluster = cluster;
            this.timeout = timeout;
            this.cache = cache;
            this.inline = inline;
        }

        public boolean isRemote() {
            return !uri.isEmpty();
        }

        public String getUri() {
            return uri;
        }

        public String getCluster() {
            return cluster;
        }

        public Duration getTimeout() {
            return timeout;
        }

        public Duration getCacheDuration() {
            return cache;
        }

        public ByteString getInlineJwks() {
            return inline;
        }
    }

    public static final class Requirement {
        private final Kind kind;
        private final String provider;
        private final boolean override;
        private final List<String> audiences;
        private final List<Requirement> children;

        private Requirement(
                Kind kind, String provider, boolean override, List<String> audiences, List<Requirement> children) {
            this.kind = kind;
            this.provider = provider;
            this.override = override;
            this.audiences = immutable(audiences);
            this.children = immutable(children);
        }

        public Kind getKind() {
            return kind;
        }

        public String getProviderName() {
            return provider;
        }

        public boolean hasAudienceOverride() {
            return override;
        }
        /** If override is true, empty explicitly removes the provider's audience restriction. */
        public List<String> getAudiences() {
            return audiences;
        }

        public List<Requirement> getChildren() {
            return children;
        }
    }

    public static final class Rule {
        private final Requirement requirement;
        private final String name;
        private final boolean caseSensitive;

        private Rule(Requirement requirement, String name, boolean caseSensitive) {
            this.requirement = requirement;
            this.name = name;
            this.caseSensitive = caseSensitive;
        }

        public String getRoutePrefix() {
            return "/";
        }

        public boolean isCaseSensitive() {
            return caseSensitive;
        }

        public String getRequirementName() {
            return name;
        }

        public Requirement getRequirement() {
            return requirement;
        }
    }
}

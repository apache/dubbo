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
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.google.protobuf.Any;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.ApiVersion;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.GrpcService;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.filters.http.ext_authz.v3.ExtAuthz;
import io.grpc.xds.shaded.io.envoyproxy.envoy.type.matcher.v3.MetadataMatcher;
import io.grpc.xds.shaded.io.envoyproxy.envoy.type.matcher.v3.StringMatcher;

/**
 * Immutable compilation of a single EnvoyGrpc V3 ext_authz service, not runtime support.
 * Does not dial, resolve CDS/TLS, check authorization, mutate headers or publish metadata.
 * Mandatory filters must remain unsupported until a separate enforcement phase verifies the
 * listener's shadow-RBAC attachment and resolves the service through trusted CDS/TLS state.
 */
public final class ExtAuthzPolicy {
    public static final String TYPE_URL = "type.googleapis.com/envoy.extensions.filters.http.ext_authz.v3.ExtAuthz";
    public static final String METADATA_NAMESPACE = "envoy.filters.http.rbac";
    public static final String METADATA_KEY = "istio_ext_authz_shadow_effective_policy_id";
    public static final String ISTIO_POLICY_PREFIX = "istio-ext-authz";
    public static final int MAX_CONFIG_BYTES = 1024 * 1024;
    public static final int MAX_STRING_BYTES = 4096;
    public static final int MAX_CLUSTER_LENGTH = 1024;
    public static final int MAX_AUTHORITY_LENGTH = 253;
    public static final int MAX_PROVIDER_LENGTH = 253;
    public static final Duration DEFAULT_ISTIO_TIMEOUT = Duration.ofSeconds(600);
    public static final Duration MAX_TIMEOUT = Duration.ofHours(1);

    /** Explicit local compilation permission; an xDS failure_mode_allow flag cannot grant it. */
    public enum FailureModePolicy {
        FAIL_CLOSED_ONLY,
        ALLOW_FAIL_OPEN
    }

    private final String clusterName;
    private final String authority;
    private final Duration timeout;
    private final boolean failureModeAllow;
    private final int statusOnError;
    private final MetadataGate filterEnabledMetadata;

    private ExtAuthzPolicy(
            String clusterName,
            String authority,
            Duration timeout,
            boolean failureModeAllow,
            int statusOnError,
            MetadataGate filterEnabledMetadata) {
        this.clusterName = clusterName;
        this.authority = authority;
        this.timeout = timeout;
        this.failureModeAllow = failureModeAllow;
        this.statusOnError = statusOnError;
        this.filterEnabledMetadata = filterEnabledMetadata;
    }

    public static ExtAuthzPolicy parse(Any config) {
        return parse(config, FailureModePolicy.FAIL_CLOSED_ONLY);
    }

    public static ExtAuthzPolicy parse(Any config, FailureModePolicy permission) {
        if (config == null
                || !TYPE_URL.equals(config.getTypeUrl())
                || !config.getUnknownFields().asMap().isEmpty()
                || config.getValue().size() > MAX_CONFIG_BYTES) {
            throw invalid();
        }
        return parse(config.getValue().toByteArray(), permission);
    }

    public static ExtAuthzPolicy parse(byte[] config) {
        return parse(config, FailureModePolicy.FAIL_CLOSED_ONLY);
    }

    public static ExtAuthzPolicy parse(byte[] config, FailureModePolicy permission) {
        if (config == null || config.length > MAX_CONFIG_BYTES || permission == null) {
            throw invalid();
        }
        // Own the input while validating wire presence and decoding the generated schema.
        byte[] bytes = config.clone();
        try {
            strictWire(CodedInputStream.newInstance(bytes), ExtAuthz.getDescriptor(), 0);
            ExtAuthz message = ExtAuthz.parseFrom(bytes);
            strictFields(message);
            if (!message.hasGrpcService()
                    || message.getTransportApiVersion() != ApiVersion.V3
                    || (message.getFailureModeAllow() && permission != FailureModePolicy.ALLOW_FAIL_OPEN)) {
                throw invalid();
            }
            GrpcService service = message.getGrpcService();
            if (!service.hasEnvoyGrpc() || !service.hasTimeout()) {
                throw invalid();
            }
            GrpcService.EnvoyGrpc target = service.getEnvoyGrpc();
            String cluster = target.getClusterName();
            if (cluster.isEmpty()
                    || cluster.length() > MAX_CLUSTER_LENGTH
                    || !cluster.matches("[A-Za-z0-9_][A-Za-z0-9_.|:-]*")) {
                throw invalid();
            }
            String authority = target.getAuthority();
            dnsName(authority, MAX_AUTHORITY_LENGTH);
            com.google.protobuf.Duration configured = service.getTimeout();
            if (configured.getSeconds() < 0 || configured.getNanos() < 0 || configured.getNanos() > 999999999) {
                throw invalid();
            }
            Duration timeout = Duration.ofSeconds(configured.getSeconds(), configured.getNanos());
            if (timeout.isZero() || timeout.compareTo(MAX_TIMEOUT) > 0) {
                throw invalid();
            }
            int status = message.hasStatusOnError() ? message.getStatusOnError().getCodeValue() : 403;
            // An error response cannot masquerade as authorization success or redirect.
            if (status < 400 || status > 599) {
                throw invalid();
            }
            MetadataGate gate =
                    message.hasFilterEnabledMetadata() ? metadata(message.getFilterEnabledMetadata()) : null;
            return new ExtAuthzPolicy(cluster, authority, timeout, message.getFailureModeAllow(), status, gate);
        } catch (IOException | RuntimeException error) {
            // Never expose protobuf diagnostics, target names, provider names or an exception cause.
            throw invalid();
        }
    }

    public String getClusterName() {
        return clusterName;
    }

    /** DNS authority only, not a URL, dial target, credential or proof of TLS identity. */
    public String getAuthority() {
        return authority;
    }

    /**
     * Configured positive timeout, including Istio's explicit 600s default. Istio always sets it;
     * an absent raw Envoy timeout is rejected rather than inventing an Istio default. A future
     * executor must take min(configured timeout, remaining total RPC budget), never restart it.
     */
    public Duration getTimeout() {
        return timeout;
    }

    public boolean isFailureModeAllow() {
        return failureModeAllow;
    }

    /** Effective fail-closed HTTP error status (Envoy default 403); ignored on permitted fail-open. */
    public int getStatusOnError() {
        return statusOnError;
    }

    /** Empty means unconditional configuration; present is an UNVERIFIED attachment requirement. */
    public Optional<MetadataGate> getFilterEnabledMetadata() {
        return Optional.ofNullable(filterEnabledMetadata);
    }

    /** Data only: no arbitrary metadata lookup or matching against untrusted request headers. */
    public static final class MetadataGate {
        private final String policyIdPrefix;

        private MetadataGate(String policyIdPrefix) {
            this.policyIdPrefix = policyIdPrefix;
        }

        public String getNamespace() {
            return METADATA_NAMESPACE;
        }

        public String getKey() {
            return METADATA_KEY;
        }

        public String getPolicyIdPrefix() {
            return policyIdPrefix;
        }
    }

    private static MetadataGate metadata(MetadataMatcher matcher) {
        if (!METADATA_NAMESPACE.equals(matcher.getFilter())
                || matcher.getPathCount() != 1
                || !METADATA_KEY.equals(matcher.getPath(0).getKey())
                || !matcher.hasValue()
                || !matcher.getValue().hasStringMatch()) {
            throw invalid();
        }
        StringMatcher string = matcher.getValue().getStringMatch();
        if (string.getMatchPatternCase() != StringMatcher.MatchPatternCase.PREFIX) {
            throw invalid();
        }
        String prefix = string.getPrefix();
        // Both generateGRPCConfig's base matcher and BuildListeners' provider-specific matcher.
        if (!ISTIO_POLICY_PREFIX.equals(prefix)) {
            String start = ISTIO_POLICY_PREFIX + "-";
            if (!prefix.startsWith(start)) {
                throw invalid();
            }
            dnsName(prefix.substring(start.length()), MAX_PROVIDER_LENGTH);
        }
        return new MetadataGate(prefix);
    }

    private static void dnsName(String name, int limit) {
        if (name.isEmpty() || name.length() > limit) {
            throw invalid();
        }
        for (String label : name.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63 || !label.matches("[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?")) {
                throw invalid();
            }
        }
    }

    private static void strictFields(Message message) {
        SecurityFields.only(message, supportedFields(message.getDescriptorForType()));
        for (Map.Entry<FieldDescriptor, Object> field : message.getAllFields().entrySet()) {
            if (field.getKey().getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
                if (field.getKey().isRepeated()) {
                    for (Object child : (Iterable<?>) field.getValue()) {
                        strictFields((Message) child);
                    }
                } else {
                    strictFields((Message) field.getValue());
                }
            }
        }
    }

    /*
     * Generated proto3 parsing drops explicitly encoded defaults and merges singular messages.
     * Check ORIGINAL wire presence using the actual shaded descriptors, not a substitute proto:
     * even false/empty unsupported options, duplicate targets and unknown nested fields fail.
     */
    private static void strictWire(CodedInputStream input, Descriptor schema, int depth) throws IOException {
        if (depth > 8) {
            throw invalid();
        }
        Set<String> allowed = new HashSet<>(Arrays.asList(supportedFields(schema)));
        Set<Integer> seen = new HashSet<>();
        while (!input.isAtEnd()) {
            int tag = input.readTag();
            FieldDescriptor field = schema.findFieldByNumber(tag >>> 3);
            // The sole supported repeated field is metadata path, strictly one segment.
            if (field == null || !allowed.contains(field.getName()) || !seen.add(field.getNumber())) {
                throw invalid();
            }
            int wireType = tag & 7;
            switch (field.getType()) {
                case MESSAGE:
                    requireWire(wireType, 2);
                    strictWire(CodedInputStream.newInstance(input.readByteArray()), field.getMessageType(), depth + 1);
                    break;
                case STRING:
                    requireWire(wireType, 2);
                    if (input.readBytes().size() > MAX_STRING_BYTES) {
                        throw invalid();
                    }
                    break;
                case INT64:
                    requireWire(wireType, 0);
                    input.readInt64();
                    break;
                case INT32:
                case ENUM:
                case BOOL:
                    requireWire(wireType, 0);
                    long number = input.readInt64();
                    if (number < Integer.MIN_VALUE
                            || number > Integer.MAX_VALUE
                            || (field.getType() == FieldDescriptor.Type.BOOL && number != 0 && number != 1)
                            || (field.getType() == FieldDescriptor.Type.ENUM
                                    && field.getEnumType().findValueByNumber((int) number) == null)) {
                        throw invalid();
                    }
                    break;
                default:
                    throw invalid();
            }
        }
    }

    private static void requireWire(int actual, int expected) {
        if (actual != expected) {
            throw invalid();
        }
    }

    private static String[] supportedFields(Descriptor schema) {
        switch (schema.getFullName()) {
            case "envoy.extensions.filters.http.ext_authz.v3.ExtAuthz":
                return new String[] {
                    "grpc_service",
                    "transport_api_version",
                    "failure_mode_allow",
                    "status_on_error",
                    "filter_enabled_metadata"
                };
            case "envoy.config.core.v3.GrpcService":
                return new String[] {"envoy_grpc", "timeout"};
            case "envoy.config.core.v3.GrpcService.EnvoyGrpc":
                return new String[] {"cluster_name", "authority"};
            case "google.protobuf.Duration":
                return new String[] {"seconds", "nanos"};
            case "envoy.type.v3.HttpStatus":
                return new String[] {"code"};
            case "envoy.type.matcher.v3.MetadataMatcher":
                return new String[] {"filter", "path", "value"};
            case "envoy.type.matcher.v3.MetadataMatcher.PathSegment":
                return new String[] {"key"};
            case "envoy.type.matcher.v3.ValueMatcher":
                return new String[] {"string_match"};
            case "envoy.type.matcher.v3.StringMatcher":
                return new String[] {"prefix"};
            default:
                throw invalid();
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid or unsupported ext_authz policy");
    }
}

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
package org.apache.dubbo.xds.traffic;

import org.apache.dubbo.xds.security.SecurityFields;

import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster.RingHashLbConfig;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.LoadBalancingPolicy;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.load_balancing_policies.least_request.v3.LeastRequest;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.load_balancing_policies.ring_hash.v3.RingHash;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.load_balancing_policies.round_robin.v3.RoundRobin;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.load_balancing_policies.wrr_locality.v3.WrrLocality;

/** Effective A52 policy tree; the original Cluster remains the routing/security snapshot identity. */
public final class XdsLbPolicy {
    public enum Kind {
        ROUND_ROBIN,
        LEAST_REQUEST,
        RING_HASH,
        WRR_LOCALITY
    }

    private final Kind kind;
    private final int choiceCount;
    private final RingHashLbConfig ringConfig;
    private final XdsLbPolicy child;

    private XdsLbPolicy(Kind kind, int choiceCount, RingHashLbConfig ringConfig, XdsLbPolicy child) {
        this.kind = kind;
        this.choiceCount = choiceCount;
        this.ringConfig = ringConfig;
        this.child = child;
    }

    public static XdsLbPolicy from(Cluster cluster) {
        if (cluster.hasLoadBalancingPolicy()) return typed(cluster.getLoadBalancingPolicy(), 0);
        switch (cluster.getLbPolicy()) {
            case ROUND_ROBIN:
                return locality(new XdsLbPolicy(Kind.ROUND_ROBIN, 0, null, null));
            case LEAST_REQUEST:
                long choices = cluster.getLeastRequestLbConfig().hasChoiceCount()
                        ? Integer.toUnsignedLong(cluster.getLeastRequestLbConfig()
                                .getChoiceCount()
                                .getValue())
                        : 2;
                return locality(new XdsLbPolicy(Kind.LEAST_REQUEST, choices(choices), null, null));
            case RING_HASH:
                return ring(cluster.getRingHashLbConfig());
            default:
                throw new XdsLoadBalance.UnsupportedPolicyException(cluster.getLbPolicy(), false);
        }
    }

    private static XdsLbPolicy typed(LoadBalancingPolicy policy, int depth) {
        if (depth > 16) throw new IllegalArgumentException("Maximum xDS LB policy recursion depth exceeded");
        for (LoadBalancingPolicy.Policy entry : policy.getPoliciesList()) {
            Any config = entry.getTypedExtensionConfig().getTypedConfig();
            try {
                if (config.is(RoundRobin.class)) {
                    // Only empty RR configuration is implemented; never silently drop restrictions.
                    SecurityFields.only(config.unpack(RoundRobin.class));
                    return new XdsLbPolicy(Kind.ROUND_ROBIN, 0, null, null);
                }
                if (config.is(LeastRequest.class)) {
                    LeastRequest least = config.unpack(LeastRequest.class);
                    SecurityFields.only(least, "choice_count");
                    long choices = least.hasChoiceCount()
                            ? Integer.toUnsignedLong(least.getChoiceCount().getValue())
                            : 2;
                    return new XdsLbPolicy(Kind.LEAST_REQUEST, choices(choices), null, null);
                }
                if (config.is(RingHash.class)) {
                    RingHash hash = config.unpack(RingHash.class);
                    SecurityFields.only(hash, "hash_function", "minimum_ring_size", "maximum_ring_size");
                    if (hash.getHashFunction() != RingHash.HashFunction.DEFAULT_HASH
                            && hash.getHashFunction() != RingHash.HashFunction.XX_HASH) {
                        throw new IllegalArgumentException(
                                "Native xDS typed ring hash requires DEFAULT_HASH or XX_HASH");
                    }
                    RingHashLbConfig.Builder effective = RingHashLbConfig.newBuilder();
                    if (hash.hasMinimumRingSize()) effective.setMinimumRingSize(hash.getMinimumRingSize());
                    if (hash.hasMaximumRingSize()) effective.setMaximumRingSize(hash.getMaximumRingSize());
                    return ring(effective.build());
                }
                if (config.is(WrrLocality.class)) {
                    WrrLocality locality = config.unpack(WrrLocality.class);
                    SecurityFields.only(locality, "endpoint_picking_policy");
                    return locality(typed(locality.getEndpointPickingPolicy(), depth + 1));
                }
                // Unknown extensions and both TypedStruct variants have no native custom provider.
                // They are skipped without unpacking; a recognized but invalid extension is not.
            } catch (InvalidProtocolBufferException error) {
                throw new IllegalArgumentException("Unable to unpack supported native xDS LB policy", error);
            }
        }
        throw new XdsLoadBalance.UnsupportedPolicyException(Cluster.LbPolicy.LOAD_BALANCING_POLICY_CONFIG, true);
    }

    private static int choices(long choices) {
        if (choices < 2) throw new IllegalArgumentException("Native xDS least-request choice_count must be at least 2");
        return (int) Math.min(choices, 10);
    }

    private static XdsLbPolicy locality(XdsLbPolicy child) {
        return new XdsLbPolicy(Kind.WRR_LOCALITY, 0, null, child);
    }

    private static XdsLbPolicy ring(RingHashLbConfig config) {
        XdsRingHash.validateConfig(config);
        return new XdsLbPolicy(Kind.RING_HASH, 0, config, null);
    }

    public Kind getKind() {
        return kind;
    }

    public XdsLbPolicy getChild() {
        return child;
    }

    public int getChoiceCount() {
        return child == null ? choiceCount : child.getChoiceCount();
    }

    public RingHashLbConfig getRingConfig() {
        return child == null ? ringConfig : child.getRingConfig();
    }

    public boolean isRingHash() {
        return child == null ? kind == Kind.RING_HASH : child.isRingHash();
    }

    public boolean ignoresEndpointWeights() {
        return !isRingHash();
    }
}

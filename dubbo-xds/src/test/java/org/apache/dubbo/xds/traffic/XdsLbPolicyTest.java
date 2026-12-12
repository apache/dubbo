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

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import com.google.protobuf.UInt32Value;
import com.google.protobuf.UInt64Value;
import com.google.protobuf.UnknownFieldSet;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.LoadBalancingPolicy;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.load_balancing_policies.least_request.v3.LeastRequest;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.load_balancing_policies.ring_hash.v3.RingHash;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.load_balancing_policies.round_robin.v3.RoundRobin;
import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.load_balancing_policies.wrr_locality.v3.WrrLocality;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class XdsLbPolicyTest {
    @Test
    void legacyAndTypedPoliciesHaveEquivalentTreesOnlyWithTheAppropriateWrapper() {
        Cluster legacy = Cluster.newBuilder().setName("cluster").build();
        assertEquivalent(
                XdsLbPolicy.from(legacy), XdsLbPolicy.from(typed(legacy, wrap(RoundRobin.getDefaultInstance()))));
        legacy = legacy.toBuilder()
                .setLbPolicy(Cluster.LbPolicy.LEAST_REQUEST)
                .setLeastRequestLbConfig(
                        Cluster.LeastRequestLbConfig.newBuilder().setChoiceCount(UInt32Value.of(7)))
                .build();
        assertEquivalent(
                XdsLbPolicy.from(legacy),
                XdsLbPolicy.from(typed(
                        legacy,
                        wrap(LeastRequest.newBuilder()
                                .setChoiceCount(UInt32Value.of(7))
                                .build()))));
        legacy = legacy.toBuilder()
                .setLbPolicy(Cluster.LbPolicy.RING_HASH)
                .setRingHashLbConfig(Cluster.RingHashLbConfig.newBuilder()
                        .setMinimumRingSize(UInt64Value.of(128))
                        .setMaximumRingSize(UInt64Value.of(512)))
                .build();
        assertEquivalent(
                XdsLbPolicy.from(legacy),
                XdsLbPolicy.from(typed(
                        legacy,
                        RingHash.newBuilder()
                                .setHashFunction(RingHash.HashFunction.XX_HASH)
                                .setMinimumRingSize(UInt64Value.of(128))
                                .setMaximumRingSize(UInt64Value.of(512))
                                .build())));
    }

    @Test
    void typedTakesPrecedenceWithoutMutatingOrValidatingTheLegacyClusterFields() {
        Cluster original = Cluster.newBuilder()
                .setName("cluster")
                .setLbPolicy(Cluster.LbPolicy.MAGLEV)
                .setRingHashLbConfig(Cluster.RingHashLbConfig.newBuilder().setMinimumRingSize(UInt64Value.of(0)))
                .setLeastRequestLbConfig(
                        Cluster.LeastRequestLbConfig.newBuilder().setChoiceCount(UInt32Value.of(0)))
                .build();
        Cluster cluster = typed(original, RoundRobin.getDefaultInstance());
        byte[] raw = cluster.toByteArray();
        XdsLbPolicy parsed = XdsLbPolicy.from(cluster);
        assertEquals(XdsLbPolicy.Kind.ROUND_ROBIN, parsed.getKind());
        assertNull(parsed.getChild());
        assertArrayEquals(raw, cluster.toByteArray());
        assertEquals(original, cluster.toBuilder().clearLoadBalancingPolicy().build());
        assertTrue(XdsLoadBalance.ignoresEndpointWeights(cluster));
    }

    @Test
    void unknownExtensionsAndTypedStructAreSkippedAndTheFirstSupportedTypeWins() {
        Any unknown = Any.newBuilder()
                .setTypeUrl("example.invalid/unknown")
                .setValue(ByteString.copyFromUtf8("bad"))
                .build();
        Any rr = Any.pack(RoundRobin.getDefaultInstance()).toBuilder()
                .setTypeUrl("custom-prefix/envoy.extensions.load_balancing_policies.round_robin.v3.RoundRobin")
                .build();
        Any invalidLeast = Any.pack(
                LeastRequest.newBuilder().setChoiceCount(UInt32Value.of(1)).build());
        Cluster base = Cluster.getDefaultInstance();
        for (String name : new String[] {"xds.type.v3.TypedStruct", "udpa.type.v1.TypedStruct"}) {
            Any custom = unknown.toBuilder()
                    .setTypeUrl("type.googleapis.com/" + name)
                    .build();
            XdsLbPolicy parsed = XdsLbPolicy.from(base.toBuilder()
                    .setLoadBalancingPolicy(policies(unknown, custom, rr, invalidLeast))
                    .build());
            assertEquals(XdsLbPolicy.Kind.ROUND_ROBIN, parsed.getKind());
        }
        XdsLbPolicy first = XdsLbPolicy.from(base.toBuilder()
                .setLoadBalancingPolicy(policies(Any.pack(LeastRequest.getDefaultInstance()), rr))
                .build());
        assertEquals(XdsLbPolicy.Kind.LEAST_REQUEST, first.getKind());
        assertEquals(2, first.getChoiceCount());
    }

    @Test
    void emptyOrEntirelyUnknownTypedListNeverFallsBackToLegacy() {
        for (LoadBalancingPolicy policy : new LoadBalancingPolicy[] {
            LoadBalancingPolicy.getDefaultInstance(),
            policies(Any.newBuilder().setTypeUrl("unknown/unsupported").build()),
            policies(Any.getDefaultInstance())
        }) {
            assertThrows(
                    XdsLoadBalance.UnsupportedPolicyException.class,
                    () -> XdsLbPolicy.from(
                            Cluster.newBuilder().setLoadBalancingPolicy(policy).build()));
        }
    }

    @Test
    void malformedSupportedProtobufsNackInsteadOfTryingTheNextEntry() {
        for (Message message : new Message[] {
            RoundRobin.getDefaultInstance(), LeastRequest.getDefaultInstance(),
            RingHash.getDefaultInstance(), WrrLocality.getDefaultInstance()
        }) {
            Any malformed = Any.pack(message).toBuilder()
                    .setValue(ByteString.copyFrom(new byte[] {0x0a, 0x7f}))
                    .build();
            assertThrows(
                    IllegalArgumentException.class,
                    () -> XdsLbPolicy.from(Cluster.newBuilder()
                            .setLoadBalancingPolicy(policies(malformed, Any.pack(RoundRobin.getDefaultInstance())))
                            .build()));
        }
    }

    @Test
    void invalidSupportedConfigsIncludingAnInvalidChildDoNotFallback() {
        for (Message invalid : new Message[] {
            LeastRequest.newBuilder().setChoiceCount(UInt32Value.of(1)).build(),
            RingHash.newBuilder().setMinimumRingSize(UInt64Value.of(0)).build(),
            WrrLocality.getDefaultInstance(),
            wrap(LeastRequest.newBuilder().setChoiceCount(UInt32Value.of(0)).build()),
            RoundRobin.newBuilder()
                    .setUnknownFields(UnknownFieldSet.newBuilder()
                            .addField(
                                    99,
                                    UnknownFieldSet.Field.newBuilder()
                                            .addVarint(1)
                                            .build())
                            .build())
                    .build()
        }) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> XdsLbPolicy.from(Cluster.newBuilder()
                            .setLoadBalancingPolicy(
                                    policies(Any.pack(invalid), Any.pack(RoundRobin.getDefaultInstance())))
                            .build()));
        }
    }

    @Test
    void leastRequestKeepsTheLegacySamplingBaselineAndUnsignedWorkCap() {
        for (int count : new int[] {2, 7, 10, 11, -1}) {
            Cluster cluster = typed(
                    Cluster.getDefaultInstance(),
                    LeastRequest.newBuilder()
                            .setChoiceCount(UInt32Value.of(count))
                            .build());
            assertEquals(
                    Math.min(Integer.toUnsignedLong(count), 10),
                    XdsLbPolicy.from(cluster).getChoiceCount());
            assertTrue(XdsLoadBalance.ignoresEndpointWeights(cluster));
        }
        assertEquals(
                2,
                XdsLbPolicy.from(typed(Cluster.getDefaultInstance(), LeastRequest.getDefaultInstance()))
                        .getChoiceCount());
        for (int count : new int[] {0, 1})
            assertThrows(
                    IllegalArgumentException.class,
                    () -> XdsLbPolicy.from(typed(
                            Cluster.getDefaultInstance(),
                            LeastRequest.newBuilder()
                                    .setChoiceCount(UInt32Value.of(count))
                                    .build())));
    }

    @Test
    void typedRingAcceptsDefaultAndXxHashButRejectsOtherFunctionsAndInvalidBounds() {
        for (RingHash.HashFunction function :
                new RingHash.HashFunction[] {RingHash.HashFunction.DEFAULT_HASH, RingHash.HashFunction.XX_HASH}) {
            Cluster cluster = typed(
                    Cluster.getDefaultInstance(),
                    RingHash.newBuilder().setHashFunction(function).build());
            assertFalse(XdsLoadBalance.ignoresEndpointWeights(cluster));
            assertFalse(XdsLoadBalance.ignoresEndpointWeights(typed(cluster, wrap(RingHash.getDefaultInstance()))));
            assertEquals(
                    Cluster.RingHashLbConfig.HashFunction.XX_HASH,
                    XdsLbPolicy.from(cluster).getRingConfig().getHashFunction());
        }
        for (RingHash invalid : new RingHash[] {
            RingHash.newBuilder()
                    .setHashFunction(RingHash.HashFunction.MURMUR_HASH_2)
                    .build(),
            RingHash.newBuilder().setHashFunctionValue(99).build(),
            RingHash.newBuilder().setMinimumRingSize(UInt64Value.of(0)).build(),
            RingHash.newBuilder().setMinimumRingSize(UInt64Value.of(-1)).build(),
            RingHash.newBuilder().setMaximumRingSize(UInt64Value.of(0)).build(),
            RingHash.newBuilder().setMaximumRingSize(UInt64Value.of(8388609)).build(),
            RingHash.newBuilder()
                    .setMinimumRingSize(UInt64Value.of(3))
                    .setMaximumRingSize(UInt64Value.of(2))
                    .build()
        })
            assertThrows(
                    IllegalArgumentException.class,
                    () -> XdsLbPolicy.from(typed(Cluster.getDefaultInstance(), invalid)));
    }

    @Test
    void recursiveLocalityPolicyPreservesEveryLayerAndRejectsDepthAboveSixteen() {
        Message nested = RoundRobin.getDefaultInstance();
        for (int i = 0; i < 16; i++) nested = wrap(nested);
        XdsLbPolicy parsed = XdsLbPolicy.from(typed(Cluster.getDefaultInstance(), nested));
        for (int i = 0; i < 16; i++) {
            assertEquals(XdsLbPolicy.Kind.WRR_LOCALITY, parsed.getKind());
            parsed = parsed.getChild();
        }
        assertEquals(XdsLbPolicy.Kind.ROUND_ROBIN, parsed.getKind());
        Message tooDeep = wrap(nested);
        assertThrows(
                IllegalArgumentException.class, () -> XdsLbPolicy.from(typed(Cluster.getDefaultInstance(), tooDeep)));
    }

    @Test
    void maglevIsExplicitlyRejectedAndNeverBecomesRoundRobin() {
        IllegalArgumentException error = assertThrows(
                XdsLoadBalance.UnsupportedPolicyException.class,
                () -> XdsLoadBalance.validate(Cluster.newBuilder()
                        .setLbPolicy(Cluster.LbPolicy.MAGLEV)
                        .build()));
        assertTrue(error.getMessage().contains("MAGLEV"));
        assertThrows(
                XdsLoadBalance.UnsupportedPolicyException.class,
                () -> XdsLbPolicy.from(Cluster.newBuilder()
                        .setLoadBalancingPolicy(policies(Any.newBuilder()
                                .setTypeUrl(
                                        "type.googleapis.com/envoy.extensions.load_balancing_policies.maglev.v3.Maglev")
                                .build()))
                        .build()));
    }

    static Cluster typed(Cluster cluster, Message policy) {
        return cluster.toBuilder()
                .setLoadBalancingPolicy(policies(Any.pack(policy)))
                .build();
    }

    static WrrLocality wrap(Message child) {
        return WrrLocality.newBuilder()
                .setEndpointPickingPolicy(policies(Any.pack(child)))
                .build();
    }

    static LoadBalancingPolicy policies(Any... configs) {
        LoadBalancingPolicy.Builder builder = LoadBalancingPolicy.newBuilder();
        for (Any config : configs)
            builder.addPolicies(LoadBalancingPolicy.Policy.newBuilder()
                    .setTypedExtensionConfig(TypedExtensionConfig.newBuilder()
                            .setName("not-the-policy-name")
                            .setTypedConfig(config)));
        return builder.build();
    }

    private static void assertEquivalent(XdsLbPolicy first, XdsLbPolicy second) {
        assertEquals(first.getKind(), second.getKind());
        assertEquals(first.getChoiceCount(), second.getChoiceCount());
        assertEquals(first.getRingConfig(), second.getRingConfig());
        if (first.getChild() == null) assertNull(second.getChild());
        else assertEquivalent(first.getChild(), second.getChild());
    }
}

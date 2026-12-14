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
package org.apache.dubbo.xds.registry;

import java.util.HashMap;
import java.util.Map;

import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class GatewayRouteTest {
    private static final String HOST = "echo.b.dubbo.mesh";
    private static final String SUBSET = "p17070-0123456789abcdef0123456789abcdef";
    private final Map<String, String> saved = new HashMap<>();

    @BeforeEach
    void enable() {
        saved.put("dubbo.xds.gateway.host", System.setProperty("dubbo.xds.gateway.host", HOST));
        saved.put("dubbo.xds.gateway.address", System.setProperty("dubbo.xds.gateway.address", "10.0.0.7:15443"));
    }

    @AfterEach
    void restore() {
        saved.forEach((key, value) -> {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        });
    }

    @Test
    void distinguishesWorkloadFromGatewayAndRejectsPlaintext() {
        XdsEndpoint ep = endpoint(SUBSET);
        assertEquals(17070, GatewayRoute.workloadPort(ep));
        assertEquals(15443, ep.getPort());
        assertThrows(IllegalStateException.class, () -> GatewayRoute.serverName(ep, null));
    }

    @Test
    void preventsPodFallbackAndInvalidWorkloadIdentities() {
        XdsEndpoint ep = endpoint(SUBSET);
        when(ep.getHost()).thenReturn("10.1.0.9");
        assertThrows(IllegalStateException.class, () -> GatewayRoute.workloadPort(ep));
        for (String subset : new String[] {"", "v1", SUBSET.replace("17070", "65536"), SUBSET + ".bad"}) {
            assertThrows(IllegalStateException.class, () -> GatewayRoute.workloadPort(endpoint(subset)));
        }
    }

    @Test
    void subscriptionPinsGatewayAndRejectsDifferentMetadataOrNamespace() {
        GatewayRoute first = new GatewayRoute("10.0.0.8:15443", "spiffe://cluster.local/ns/b/sa/inventory");
        GatewayRoute second = new GatewayRoute("10.0.0.9:15443", "spiffe://cluster.local/ns/b/sa/inventory");
        XdsEndpoint ep = endpoint(SUBSET);
        when(ep.gateway()).thenReturn(first);
        first.validate(ep.getTarget(), ep.getTarget());
        assertThrows(IllegalStateException.class, () -> GatewayRoute.workloadPort(ep));
        when(ep.getHost()).thenReturn("10.0.0.8");
        assertEquals(17070, GatewayRoute.workloadPort(ep));
        when(ep.gateway()).thenReturn(second);
        assertThrows(IllegalStateException.class, () -> GatewayRoute.workloadPort(ep));
        when(ep.getHost()).thenReturn("10.0.0.9");
        assertEquals(17070, GatewayRoute.workloadPort(ep));
        DiscoveryTarget other = new DiscoveryTarget("echo.a.dubbo.mesh", 7070, "tri");
        assertThrows(IllegalArgumentException.class, () -> second.validate(other, other));
        assertThrows(IllegalArgumentException.class, () -> first.validate(ep.getTarget(), other));
        assertThrows(
                IllegalArgumentException.class,
                () -> new GatewayRoute("pod:443", "spiffe://cluster.local/ns/b/sa/inventory"));
        assertThrows(IllegalArgumentException.class, () -> new GatewayRoute("10.0.0.5:443", null));
    }

    @Test
    void unrelatedServiceKeepsOriginalIdentity() {
        XdsEndpoint ep = endpoint("");
        when(ep.getTarget()).thenReturn(new DiscoveryTarget("local.b.svc.cluster.local", 7070, "tri"));
        assertEquals(15443, GatewayRoute.workloadPort(ep));
        assertEquals("local", GatewayRoute.serverName(ep, "local"));
    }

    private XdsEndpoint endpoint(String subset) {
        XdsEndpoint ep = mock(XdsEndpoint.class);
        when(ep.getTarget()).thenReturn(new DiscoveryTarget(HOST, 7070, "tri"));
        when(ep.getHost()).thenReturn("10.0.0.7");
        when(ep.getPort()).thenReturn(15443);
        when(ep.getCluster())
                .thenReturn(Cluster.newBuilder()
                        .setName("outbound|7070|" + subset + "|" + HOST)
                        .build());
        return ep;
    }
}

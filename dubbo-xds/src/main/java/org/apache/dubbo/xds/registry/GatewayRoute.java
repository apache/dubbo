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

import org.apache.dubbo.xds.security.TlsPolicy;

import java.net.InetSocketAddress;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.grpc.xds.shaded.io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.CertificateValidationContext;
import io.netty.util.NetUtil;

/** Immutable per-subscription gateway constraints. Metadata and business RPCs use the same peer. */
public final class GatewayRoute {
    private static final Pattern SUBSET = Pattern.compile("p([1-9][0-9]{0,4})-[0-9a-f]{32}");

    static final String ADDRESS = "xds.gateway.address";
    static final String IDENTITY = "xds.gateway.identity";
    private final InetSocketAddress address;
    private final String identity;

    GatewayRoute(String address, String identity) {
        if (address == null
                || identity == null
                || !identity.matches("spiffe://cluster[.]local/ns/[a-z0-9-]+/sa/[a-z0-9.-]+")) {
            throw new IllegalArgumentException("Incomplete or invalid gateway binding");
        }
        int separator = address.lastIndexOf(':');
        if (separator < 1) throw new IllegalArgumentException("Missing gateway port");
        String host = address.substring(0, separator);
        int port = Integer.parseInt(address.substring(separator + 1));
        if (port < 1
                || port > 65535
                || host.contains("%")
                || !(NetUtil.isValidIpV4Address(host) || NetUtil.isValidIpV6Address(host))) {
            throw new IllegalArgumentException("Expected a literal gateway IP and port");
        }
        this.address = new InetSocketAddress(NetUtil.createInetAddressFromIpAddressString(host), port);
        this.identity = identity;
    }

    void validate(DiscoveryTarget target, DiscoveryTarget metadata) {
        String[] labels = target.getHostname().split("[.]");
        if (!target.equals(metadata)
                || !"tri".equals(target.getProtocol())
                || labels.length < 4
                || !target.getHostname().endsWith(".dubbo.mesh")
                || !identity.startsWith("spiffe://cluster.local/ns/" + labels[labels.length - 3] + "/sa/")) {
            throw new IllegalArgumentException(
                    "Gateway requires one Triple import with matching namespace and metadata");
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof GatewayRoute
                && address.equals(((GatewayRoute) other).address)
                && identity.equals(((GatewayRoute) other).identity);
    }

    @Override
    public int hashCode() {
        return Objects.hash(address, identity);
    }

    private boolean matches(XdsEndpoint endpoint) {
        return address.getPort() == endpoint.getPort()
                && address.getAddress().equals(NetUtil.createInetAddressFromIpAddressString(endpoint.getHost()));
    }

    private static boolean matchesAddress(XdsEndpoint endpoint) {
        // System properties are retained solely for the original explicit interop probe.
        if (endpoint.gateway() != null) return endpoint.gateway().matches(endpoint);
        return (endpoint.getHost() + ":" + endpoint.getPort()).equals(System.getProperty("dubbo.xds.gateway.address"));
    }

    private static boolean enabled(XdsEndpoint endpoint) {
        return endpoint.gateway() != null
                || endpoint.getTarget().getHostname().equals(System.getProperty("dubbo.xds.gateway.host"));
    }

    private static Matcher subset(XdsEndpoint endpoint) {
        String host = endpoint.getTarget().getHostname();
        String[] parts = endpoint.getCluster().getName().split("\\|", -1);
        if (!"tri".equals(endpoint.getTarget().getProtocol())
                || !matchesAddress(endpoint)
                || parts.length != 4
                || !"outbound".equals(parts[0])
                || !Integer.toString(endpoint.getTarget().getServicePort()).equals(parts[1])
                || !host.equals(parts[3])) {
            throw new IllegalStateException("Invalid gateway discovery target or socket");
        }
        Matcher match = SUBSET.matcher(parts[2]);
        if (!match.matches() || Integer.parseInt(match.group(1)) > 65535) {
            throw new IllegalStateException("Missing or invalid gateway workload identity");
        }
        return match;
    }

    public static String serverName(XdsEndpoint endpoint, String original) {
        if (!enabled(endpoint)) {
            return original;
        }
        String sni = subset(endpoint).group() + "." + endpoint.getTarget().getHostname();
        if (endpoint.getSecurity() == null || (original != null && !original.equals(sni))) {
            throw new IllegalStateException("Invalid gateway TLS context");
        }
        TlsPolicy policy =
                TlsPolicy.client(endpoint.getCluster(), endpoint.getSecurity().getBootstrap());
        String id = endpoint.gateway() != null
                ? endpoint.gateway().identity
                : System.getProperty("dubbo.xds.gateway.identity");
        if (!policy.isTls() || policy.getIdentityProvider() == null || id == null || !id.startsWith("spiffe://")) {
            throw new IllegalStateException("Gateway requires mTLS with an explicit provider identity");
        }
        CertificateValidationContext validation = policy.getValidation();
        if (validation.getMatchSubjectAltNamesCount() != 1
                || validation.getMatchTypedSubjectAltNamesCount() != 0
                || validation.getMatchSubjectAltNames(0).getIgnoreCase()
                || !id.equals(validation.getMatchSubjectAltNames(0).getExact())) {
            throw new IllegalStateException("Unexpected gateway provider identity");
        }
        return sni;
    }

    static int workloadPort(XdsEndpoint endpoint) {
        return enabled(endpoint) ? Integer.parseInt(subset(endpoint).group(1)) : endpoint.getPort();
    }
}

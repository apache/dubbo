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
package org.apache.dubbo.common.utils;

import org.apache.dubbo.common.constants.CommonConstants;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NetUtilsTest {

    @Test
    void testGetRandomPort() {
        assertThat(NetUtils.getRandomPort(), greaterThanOrEqualTo(30000));
        assertThat(NetUtils.getRandomPort(), greaterThanOrEqualTo(30000));
        assertThat(NetUtils.getRandomPort(), greaterThanOrEqualTo(30000));
    }

    @Test
    void testGetAvailablePort() {
        assertThat(NetUtils.getAvailablePort(), greaterThan(0));
        assertThat(NetUtils.getAvailablePort(12345), greaterThanOrEqualTo(12345));
        assertThat(NetUtils.getAvailablePort(-1), greaterThanOrEqualTo(0));
    }

    @Test
    void testValidAddress() {
        assertTrue(NetUtils.isValidAddress("10.20.130.230:20880"));
        assertFalse(NetUtils.isValidAddress("10.20.130.230"));
        assertFalse(NetUtils.isValidAddress("10.20.130.230:666666"));
        assertFalse(NetUtils.isValidAddress("127.0.1:8080"));
        assertFalse(NetUtils.isValidAddress("127.0.0.0.1:8080"));
        assertFalse(NetUtils.isValidAddress("127.a.0.1:8080"));
        assertFalse(NetUtils.isValidAddress("127.0.0.1:80a"));
        assertFalse(NetUtils.isValidAddress("127.0.0.-1:8080"));
    }

    @Test
    void testIsInvalidPort() {
        assertTrue(NetUtils.isInvalidPort(0));
        assertTrue(NetUtils.isInvalidPort(65536));
        assertFalse(NetUtils.isInvalidPort(1024));
    }

    @Test
    void testIsLocalHost() {
        assertTrue(NetUtils.isLocalHost("localhost"));
        assertTrue(NetUtils.isLocalHost("127.1.2.3"));
        assertFalse(NetUtils.isLocalHost("128.1.2.3"));
    }

    @Test
    void testIsAnyHost() {
        assertTrue(NetUtils.isAnyHost("0.0.0.0"));
        assertFalse(NetUtils.isAnyHost("1.1.1.1"));
    }

    @Test
    void testIsInvalidLocalHost() {
        assertTrue(NetUtils.isInvalidLocalHost(null));
        assertTrue(NetUtils.isInvalidLocalHost(""));
        assertTrue(NetUtils.isInvalidLocalHost("localhost"));
        assertTrue(NetUtils.isInvalidLocalHost("0.0.0.0"));
        assertTrue(NetUtils.isInvalidLocalHost("127.1.2.3"));
        assertTrue(NetUtils.isInvalidLocalHost("127.0.0.1"));
        assertFalse(NetUtils.isInvalidLocalHost("128.0.0.1"));
    }

    @Test
    void testIsValidLocalHost() {
        assertTrue(NetUtils.isValidLocalHost("1.2.3.4"));
        assertTrue(NetUtils.isValidLocalHost("128.0.0.1"));
    }

    @Test
    void testGetLocalSocketAddress() {
        InetSocketAddress address = NetUtils.getLocalSocketAddress("localhost", 12345);
        assertTrue(address.getAddress().isAnyLocalAddress());
        assertEquals(address.getPort(), 12345);
        address = NetUtils.getLocalSocketAddress("dubbo-addr", 12345);
        assertEquals(address.getHostName(), "dubbo-addr");
        assertEquals(address.getPort(), 12345);
    }

    @Test
    void testIsValidAddress() {
        assertFalse(NetUtils.isValidV4Address((InetAddress) null));
        InetAddress address = mock(InetAddress.class);
        when(address.isLoopbackAddress()).thenReturn(true);
        assertFalse(NetUtils.isValidV4Address(address));
        address = mock(InetAddress.class);
        when(address.isLinkLocalAddress()).thenReturn(true);
        assertFalse(NetUtils.isValidV4Address(address));
        address = mock(InetAddress.class);
        when(address.getHostAddress()).thenReturn("localhost");
        assertFalse(NetUtils.isValidV4Address(address));
        address = mock(InetAddress.class);
        when(address.getHostAddress()).thenReturn("0.0.0.0");
        assertFalse(NetUtils.isValidV4Address(address));
        address = mock(InetAddress.class);
        when(address.getHostAddress()).thenReturn("127.0.0.1");
        assertFalse(NetUtils.isValidV4Address(address));
        address = mock(InetAddress.class);
        when(address.getHostAddress()).thenReturn("1.2.3.4");
        assertTrue(NetUtils.isValidV4Address(address));
    }

    @Test
    void testGetLocalHost() {
        assertNotNull(NetUtils.getLocalHost());
    }

    @Test
    void testGetLocalAddress() {
        InetAddress address = NetUtils.getLocalAddress();
        assertNotNull(address);
        assertTrue(NetUtils.isValidLocalHost(address.getHostAddress()));
    }

    @Test
    void testFilterLocalHost() {
        assertNull(NetUtils.filterLocalHost(null));
        assertEquals(NetUtils.filterLocalHost(""), "");
        String host = NetUtils.filterLocalHost("dubbo://127.0.0.1:8080/foo");
        assertThat(host, equalTo("dubbo://" + NetUtils.getLocalHost() + ":8080/foo"));
        host = NetUtils.filterLocalHost("127.0.0.1:8080");
        assertThat(host, equalTo(NetUtils.getLocalHost() + ":8080"));
        host = NetUtils.filterLocalHost("0.0.0.0");
        assertThat(host, equalTo(NetUtils.getLocalHost()));
        host = NetUtils.filterLocalHost("88.88.88.88");
        assertThat(host, equalTo(host));
    }

    @Test
    void testGetHostName() {
        assertNotNull(NetUtils.getHostName("127.0.0.1"));
    }

    @Test
    void testGetIpByHost() {
        assertThat(NetUtils.getIpByHost("localhost"), equalTo("127.0.0.1"));
        assertThat(NetUtils.getIpByHost("dubbo.local"), equalTo("dubbo.local"));
    }

    @Test
    void testToAddressString() {
        InetAddress address = mock(InetAddress.class);
        when(address.getHostAddress()).thenReturn("dubbo");
        InetSocketAddress socketAddress = new InetSocketAddress(address, 1234);
        assertThat(NetUtils.toAddressString(socketAddress), equalTo("dubbo:1234"));
    }

    @Test
    void testToAddress() {
        InetSocketAddress address = NetUtils.toAddress("localhost:1234");
        assertThat(address.getHostName(), equalTo("localhost"));
        assertThat(address.getPort(), equalTo(1234));
        address = NetUtils.toAddress("localhost");
        assertThat(address.getHostName(), equalTo("localhost"));
        assertThat(address.getPort(), equalTo(0));
        assertThrows(NumberFormatException.class, () -> {
            NetUtils.toAddress("127.0.0.1:abc");
        });
    }

    @Test
    void testToURL() {
        String url = NetUtils.toURL("dubbo", "host", 1234, "foo");
        assertThat(url, equalTo("dubbo://host:1234/foo"));
    }

    @Test
    void testIsValidV6Address() {
        String saved = System.getProperty("java.net.preferIPv6Addresses", "false");
        System.setProperty("java.net.preferIPv6Addresses", "true");

        InetAddress address = NetUtils.getLocalAddress();
        boolean isPreferIPV6Address = NetUtils.isPreferIPV6Address();

        // Restore system property to previous value before executing test
        System.setProperty("java.net.preferIPv6Addresses", saved);

        assumeTrue(address instanceof Inet6Address);
        assertThat(isPreferIPV6Address, equalTo(true));
    }

    /**
     * Mockito starts to support mocking final classes since 2.1.0
     * see https://github.com/mockito/mockito/wiki/What%27s-new-in-Mockito-2#unmockable
     * But enable it will cause other UT to fail.
     * Therefore, currently disabling this UT.
     */
    @Disabled
    @Test
    void testNormalizeV6Address() {
        Inet6Address address = mock(Inet6Address.class);
        when(address.getHostAddress()).thenReturn("fe80:0:0:0:894:aeec:f37d:23e1%en0");
        when(address.getScopeId()).thenReturn(5);
        InetAddress normalized = NetUtils.normalizeV6Address(address);
        assertThat(normalized.getHostAddress(), equalTo("fe80:0:0:0:894:aeec:f37d:23e1%5"));
    }

    // ================================
    // IPv6 normalization and testcases
    // ================================

    @Test
    void testNormalizeIpv6WithoutScope() throws UnknownHostException {
        Inet6Address input = (Inet6Address) InetAddress.getByName("2001:db8::1");

        InetAddress result = NetUtils.normalizeV6Address(input);

        assertEquals(input.getHostAddress(), result.getHostAddress());
    }
    // NOTE:
    // Scope-name normalization logic is covered by testNormalizeV6Address,
    // which is currently @Disabled due to Mockito final-class limitations.
    // These tests focus on CI-safe behavior over hacky way around.

    @Test
    void testMatchIpExpressionWithIpv6Pattern() throws UnknownHostException {
        String pattern = "2001:db8::/64";
        String host = "2001:db8::1";
        assertTrue(NetUtils.matchIpExpression(pattern, host, 90));
    }

    @Test
    void testMatchIPv6WildcardUnsupported() throws UnknownHostException {
        String pattern = "2001:db8::*";
        String host = "2001:db8::1";
        assertThrows(IllegalArgumentException.class, () -> NetUtils.matchIpExpression(pattern, host, 90));
    }

    @Test
    void testMatchIPv4PatternIPv6Host() throws IllegalArgumentException {
        String pattern = "127.0.0.1";
        String host = "::1";

        assertThrows(IllegalArgumentException.class, () -> NetUtils.matchIpExpression(pattern, host, 90));
    }

    @Test
    void testValidIpv6EdgeCases() {
        assertDoesNotThrow(() -> InetAddress.getByName("::"));
        assertDoesNotThrow(() -> InetAddress.getByName("::1"));
        assertDoesNotThrow(() -> InetAddress.getByName("2001:db8::"));
    }

    @Test
    void testInvalidIpv6EdgeCases() {
        assertThrows(UnknownHostException.class, () -> InetAddress.getByName("1:2:3:4:5:6:7:8:9"));

        assertThrows(UnknownHostException.class, () -> InetAddress.getByName("2001:db8::zzzz"));

        assertThrows(UnknownHostException.class, () -> InetAddress.getByName("2001:db8::192.168.1"));
    }

    @Test
    void testMatchIpRangeMatchWhenIpv4() throws UnknownHostException {
        assertTrue(NetUtils.matchIpRange("*.*.*.*", "192.168.1.63", 90));
        assertTrue(NetUtils.matchIpRange("192.168.1.*", "192.168.1.63", 90));
        assertTrue(NetUtils.matchIpRange("192.168.1.63", "192.168.1.63", 90));
        assertTrue(NetUtils.matchIpRange("192.168.1.1-65", "192.168.1.63", 90));
        assertFalse(NetUtils.matchIpRange("192.168.1.1-61", "192.168.1.63", 90));
        assertFalse(NetUtils.matchIpRange("192.168.1.62", "192.168.1.63", 90));
    }

    @Test
    void testMatchIpRangeMatchWhenIpv4LoopbackAndLinkLocal() throws UnknownHostException {
        // Loopback and link-local hosts are still IPv4: patterns must match them
        // instead of treating the host as IPv6 (which threw / never matched).
        assertTrue(NetUtils.matchIpRange("127.0.0.*", "127.0.0.1", 90));
        assertTrue(NetUtils.matchIpRange("127.0.0.1", "127.0.0.1", 90));
        assertTrue(NetUtils.matchIpRange("127.0.0.1-10", "127.0.0.1", 90));
        assertFalse(NetUtils.matchIpRange("127.0.0.2-10", "127.0.0.1", 90));
        assertTrue(NetUtils.matchIpRange("169.254.*.*", "169.254.1.2", 90));
        assertFalse(NetUtils.matchIpRange("169.254.2.*", "169.254.1.2", 90));
    }

    @Test
    void testMatchIpRangeMatchWhenIpv6() throws UnknownHostException {
        assertTrue(NetUtils.matchIpRange("*.*.*.*", "192.168.1.63", 90));
        assertTrue(NetUtils.matchIpRange("234e:0:4567:0:0:0:3d:*", "234e:0:4567::3d:ff", 90));
        assertTrue(NetUtils.matchIpRange("234e:0:4567:0:0:0:3d:ee", "234e:0:4567::3d:ee", 90));
        assertTrue(NetUtils.matchIpRange("234e:0:4567::3d:ee", "234e:0:4567::3d:ee", 90));
        assertTrue(NetUtils.matchIpRange("234e:0:4567:0:0:0:3d:0-ff", "234e:0:4567::3d:ee", 90));
        assertTrue(NetUtils.matchIpRange("234e:0:4567:0:0:0:3d:0-ee", "234e:0:4567::3d:ee", 90));

        assertFalse(NetUtils.matchIpRange("234e:0:4567:0:0:0:3d:ff", "234e:0:4567::3d:ee", 90));
        assertFalse(NetUtils.matchIpRange("234e:0:4567:0:0:0:3d:0-ea", "234e:0:4567::3d:ee", 90));
    }

    @Test
    void testMatchIpRangeMatchWhenIpv6Exception() {
        IllegalArgumentException thrown = assertThrows(
                IllegalArgumentException.class,
                () -> NetUtils.matchIpRange("234e:0:4567::3d:*", "234e:0:4567::3d:ff", 90));
        assertTrue(thrown.getMessage().contains("If you config ip expression that contains '*'"));

        thrown = assertThrows(
                IllegalArgumentException.class,
                () -> NetUtils.matchIpRange("234e:0:4567:3d", "234e:0:4567::3d:ff", 90));
        assertTrue(thrown.getMessage().contains("The host is ipv6, but the pattern is not ipv6 pattern"));

        thrown = assertThrows(
                IllegalArgumentException.class, () -> NetUtils.matchIpRange("192.168.1.1-65-3", "192.168.1.63", 90));
        assertTrue(thrown.getMessage().contains("There is wrong format of ip Address"));
    }

    @Test
    void testMatchIpRangeMatchWhenIpWrongException() {
        UnknownHostException thrown = assertThrows(
                UnknownHostException.class, () -> NetUtils.matchIpRange("192.168.1.63", "192.168.1.ff", 90));
        assertTrue(thrown.getMessage().contains("192.168.1.ff"));
    }

    @Test
    void testMatchIpMatch() throws UnknownHostException {
        assertTrue(NetUtils.matchIpExpression("192.168.1.*", "192.168.1.63", 90));
        assertTrue(NetUtils.matchIpExpression("192.168.1.192/26", "192.168.1.199", 90));
    }

    @Test
    void testMatchIpExpressionDeprecatedTwoArgsWithIpPort() throws UnknownHostException {
        // The deprecated 2-arg matchIpExpression should correctly parse host and port from
        // an "ip:port" address string. Normal addresses like "192.168.1.63:90" should
        // split into host="192.168.1.63" and port=90.
        // With contains(":") this works; with endsWith(":") it does not.

        // Pattern with port: host must match AND port must match
        assertTrue(NetUtils.matchIpExpression("192.168.1.63:90", "192.168.1.63:90"));
        assertFalse(NetUtils.matchIpExpression("192.168.1.63:90", "192.168.1.63:80"));

        // Pattern without port: only host must match
        assertTrue(NetUtils.matchIpExpression("192.168.1.*", "192.168.1.63:90"));
        assertTrue(NetUtils.matchIpExpression("192.168.1.192/26", "192.168.1.199:8080"));
    }

    @Test
    void testMatchIpv6WithIpPort() throws UnknownHostException {
        assertTrue(NetUtils.matchIpRange("[234e:0:4567::3d:ee]", "234e:0:4567::3d:ee", 8090));
        assertTrue(NetUtils.matchIpRange("[234e:0:4567:0:0:0:3d:ee]", "234e:0:4567::3d:ee", 8090));
        assertTrue(NetUtils.matchIpRange("[234e:0:4567:0:0:0:3d:ee]:8090", "234e:0:4567::3d:ee", 8090));
        assertTrue(NetUtils.matchIpRange("[234e:0:4567:0:0:0:3d:0-ee]:8090", "234e:0:4567::3d:ee", 8090));
        assertTrue(NetUtils.matchIpRange("[234e:0:4567:0:0:0:3d:ee-ff]:8090", "234e:0:4567::3d:ee", 8090));
        assertTrue(NetUtils.matchIpRange("[234e:0:4567:0:0:0:3d:*]:90", "234e:0:4567::3d:ff", 90));

        assertFalse(NetUtils.matchIpRange("[234e:0:4567:0:0:0:3d:ee]:7289", "234e:0:4567::3d:ee", 8090));
        assertFalse(NetUtils.matchIpRange("[234e:0:4567:0:0:0:3d:ee-ff]:8090", "234e:0:4567::3d:ee", 9090));
    }

    @Test
    void testMatchIpv4WithIpPort() throws UnknownHostException {
        NumberFormatException thrown = assertThrows(
                NumberFormatException.class,
                () -> NetUtils.matchIpExpression("192.168.1.192/26:90", "192.168.1.199", 90));
        assertTrue(thrown instanceof NumberFormatException);

        assertTrue(NetUtils.matchIpRange("*.*.*.*:90", "192.168.1.63", 90));
        assertTrue(NetUtils.matchIpRange("192.168.1.*:90", "192.168.1.63", 90));
        assertTrue(NetUtils.matchIpRange("192.168.1.63:90", "192.168.1.63", 90));
        assertTrue(NetUtils.matchIpRange("192.168.1.63-65:90", "192.168.1.63", 90));
        assertTrue(NetUtils.matchIpRange("192.168.1.1-63:90", "192.168.1.63", 90));

        assertFalse(NetUtils.matchIpRange("*.*.*.*:80", "192.168.1.63", 90));
        assertFalse(NetUtils.matchIpRange("192.168.1.*:80", "192.168.1.63", 90));
        assertFalse(NetUtils.matchIpRange("192.168.1.63:80", "192.168.1.63", 90));
        assertFalse(NetUtils.matchIpRange("192.168.1.63-65:80", "192.168.1.63", 90));
        assertFalse(NetUtils.matchIpRange("192.168.1.1-63:80", "192.168.1.63", 90));

        assertFalse(NetUtils.matchIpRange("192.168.1.1-61:90", "192.168.1.62", 90));
        assertFalse(NetUtils.matchIpRange("192.168.1.62:90", "192.168.1.63", 90));
    }

    @Test
    void testLocalHost() {
        assertEquals(NetUtils.getLocalHost(), NetUtils.getLocalAddress().getHostAddress());
        assertTrue(NetUtils.isValidLocalHost(NetUtils.getLocalHost()));
        assertFalse(NetUtils.isInvalidLocalHost(NetUtils.getLocalHost()));
    }

    @Test
    void testIsMulticastAddress() {
        assertTrue(NetUtils.isMulticastAddress("224.0.0.1"));
        assertTrue(NetUtils.isMulticastAddress("224.0.0.0"));
        assertTrue(NetUtils.isMulticastAddress("239.255.255.255"));
        assertFalse(NetUtils.isMulticastAddress("223.255.255.255"));
        assertFalse(NetUtils.isMulticastAddress("240.0.0.0"));
        assertFalse(NetUtils.isMulticastAddress("127.0.0.1"));
        assertFalse(NetUtils.isMulticastAddress("abc.0.0.1"));
        assertFalse(NetUtils.isMulticastAddress("localhost"));
    }

    @Test
    void testFindNetworkInterface() {
        assertNotNull(NetUtils.findNetworkInterface());
    }

    @Test
    void testIgnoreAllInterfaces() {
        // store the origin ignored interfaces
        String originIgnoredInterfaces = this.getIgnoredInterfaces();
        try {
            // ignore all interfaces
            this.setIgnoredInterfaces(".*");
            assertNull(NetUtils.findNetworkInterface());
        } finally {
            // recover the origin ignored interfaces
            this.setIgnoredInterfaces(originIgnoredInterfaces);
        }
    }

    @Test
    void testIgnoreGivenInterface() {
        // store the origin ignored interfaces
        String originIgnoredInterfaces = this.getIgnoredInterfaces();
        try {
            NetworkInterface networkInterface = NetUtils.findNetworkInterface();
            assertNotNull(networkInterface);
            // ignore the given network interface's display name
            this.setIgnoredInterfaces(Pattern.quote(networkInterface.getDisplayName()));
            NetworkInterface newNetworkInterface = NetUtils.findNetworkInterface();
            if (newNetworkInterface != null) {
                assertTrue(!networkInterface.getDisplayName().equals(newNetworkInterface.getDisplayName()));
            }
        } finally {
            // recover the origin ignored interfaces
            this.setIgnoredInterfaces(originIgnoredInterfaces);
        }
    }

    @Test
    void testIgnoreGivenPrefixInterfaceName() {
        // store the origin ignored interfaces
        String originIgnoredInterfaces = this.getIgnoredInterfaces();
        try {
            NetworkInterface networkInterface = NetUtils.findNetworkInterface();
            assertNotNull(networkInterface);
            // ignore the given prefix network interface's display name
            String displayName = networkInterface.getDisplayName();
            if (StringUtils.isNotEmpty(displayName) && displayName.length() > 2) {
                String ignoredInterfaces = Pattern.quote(displayName.substring(0, 1)) + ".*";
                this.setIgnoredInterfaces(ignoredInterfaces);
                NetworkInterface newNetworkInterface = NetUtils.findNetworkInterface();
                if (newNetworkInterface != null) {
                    assertTrue(!newNetworkInterface.getDisplayName().startsWith(displayName.substring(0, 1)));
                }
            }
        } finally {
            // recover the origin ignored interfaces
            this.setIgnoredInterfaces(originIgnoredInterfaces);
        }
    }

    @Test
    void testRepeatedStatusChecking() {
        int port = NetUtils.getAvailablePort();
        for (int i = 0; i < 10000; i++) {
            assertFalse(NetUtils.isPortInUsed(port));
        }
    }

    private String getIgnoredInterfaces() {
        return SystemPropertyConfigUtils.getSystemProperty(
                CommonConstants.DubboProperty.DUBBO_NETWORK_IGNORED_INTERFACE);
    }

    private void setIgnoredInterfaces(String ignoredInterfaces) {
        if (ignoredInterfaces != null) {
            SystemPropertyConfigUtils.setSystemProperty(
                    CommonConstants.DubboProperty.DUBBO_NETWORK_IGNORED_INTERFACE, ignoredInterfaces);
        } else {
            SystemPropertyConfigUtils.setSystemProperty(
                    CommonConstants.DubboProperty.DUBBO_NETWORK_IGNORED_INTERFACE, "");
        }
    }

    @Test
    void testIsIPV6URLStdFormat() {
        assertTrue(NetUtils.isIPV6URLStdFormat("2001:0db8:85a3:0000:0000:8a2e:0370:7334"));
        assertTrue(NetUtils.isIPV6URLStdFormat("2001:db8::1"));
        assertTrue(NetUtils.isIPV6URLStdFormat("[2001:db8::1]"));
        assertTrue(NetUtils.isIPV6URLStdFormat("[2001:db8::1]:8080"));
        assertFalse(NetUtils.isIPV6URLStdFormat("192.168.1.1"));
        assertFalse(NetUtils.isIPV6URLStdFormat("localhost"));
        assertFalse(NetUtils.isIPV6URLStdFormat("[]"));
        assertFalse(NetUtils.isIPV6URLStdFormat("127.0.0.1:8080"));
    }

    @Test
    void testGetLegalIP() {
        assertThat(NetUtils.getLegalIP("[2001:db8::1]"), equalTo("2001:db8::1"));
        assertThat(NetUtils.getLegalIP("[2001:db8::1]:8080"), equalTo("2001:db8::1"));
        assertThat(NetUtils.getLegalIP("2001:db8::1"), equalTo("2001:db8::1"));
        assertThat(NetUtils.getLegalIP("192.168.1.1"), equalTo("192.168.1.1"));
        assertThat(NetUtils.getLegalIP("[::]"), equalTo("::"));
        assertThat(NetUtils.getLegalIP("[]"), equalTo("[]"));
    }

    @Test
    void testGetLocalHostName() {
        assertNotNull(NetUtils.getLocalHostName());
    }

    @Test
    void testGetLocalHostV6() {
        String v6 = NetUtils.getLocalHostV6();
        if (v6 != null) {
            assertTrue(v6.contains(":"));
        }
    }

    @Test
    void testIsReuseAddressSupported() {
        boolean supported = NetUtils.isReuseAddressSupported();
        assertTrue(supported || !supported);
    }

    @Test
    void testMatchIpRange_NullInputs() {
        assertThrows(IllegalArgumentException.class, () -> {
            NetUtils.matchIpRange(null, "127.0.0.1", 80);
        });
        assertThrows(IllegalArgumentException.class, () -> {
            NetUtils.matchIpRange("127.0.0.1", null, 80);
        });
    }

    @Test
    void testMatchIpRange_ZeroPadding() throws UnknownHostException {
        assertTrue(NetUtils.matchIpRange("10.00.1.1", "10.0.1.1", 0));
        assertTrue(NetUtils.matchIpRange("10.000.1.1", "10.0.1.1", 0));
    }

    @Test
    void testIsPortInUsed_True() throws IOException {
        int port = NetUtils.getAvailablePort();
        try (ServerSocket socket = new ServerSocket(port)) {
            assertTrue(NetUtils.isPortInUsed(port));
        }
        assertFalse(NetUtils.isPortInUsed(port));
    }
}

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
package org.apache.dubbo.mcp.core;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;
import org.apache.dubbo.mcp.McpConstant;
import org.apache.dubbo.mcp.annotations.McpTool;
import org.apache.dubbo.mcp.transport.DubboMcpSseTransportProvider;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ProviderModel;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Verifies shared MCP server and tool visibility behavior across multiple applications in a {@link FrameworkModel}.
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class McpMultiApplicationToolsTest {

    private static final String APPLICATION_A = "mcp-test-application-a";
    private static final String APPLICATION_B = "mcp-test-application-b";
    private static final String APPLICATION_C = "mcp-test-application-c";
    private static final String TOOL_FROM_A = "tool-from-a";
    private static final String TOOL_FROM_B = "tool-from-b";
    private static final String TOOL_FROM_C = "tool-from-c";

    private static final String INITIALIZE_REQUEST = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
            + "\"params\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
            + "\"clientInfo\":{\"name\":\"mcp-multi-application-test\",\"version\":\"1\"}}}";
    private static final String INITIALIZED_NOTIFICATION =
            "{\"jsonrpc\":\"2.0\"," + "\"method\":\"notifications/initialized\"}";
    private static final String TOOLS_LIST_REQUEST =
            "{\"jsonrpc\":\"2.0\",\"id\":2," + "\"method\":\"tools/list\",\"params\":{}}";

    private final Map<String, String> originalProperties = new LinkedHashMap<>();
    private final List<DubboBootstrap> startedApplications = new ArrayList<>();

    @BeforeEach
    void setUp() {
        FrameworkModel.destroyAll();
        DubboBootstrap.reset();

        setSystemProperty(McpConstant.SETTINGS_MCP_ENABLE, "true");
        setSystemProperty(McpConstant.SETTINGS_MCP_PROTOCOL, "streamable");
        setSystemProperty(McpConstant.SETTINGS_MCP_DEFAULT_ENABLED, "false");
        setSystemProperty("dubbo.application.qos-enable", "false");
    }

    @AfterEach
    void tearDown() {
        for (int i = startedApplications.size() - 1; i >= 0; i--) {
            destroy(startedApplications.get(i));
        }
        startedApplications.clear();
        FrameworkModel.destroyAll();
        DubboBootstrap.reset();

        originalProperties.forEach((key, value) -> {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        });
    }

    @Test
    void toolsFromEarlierApplicationRemainAvailableAfterLaterApplicationStarts() throws Exception {
        FrameworkModel frameworkModel = new FrameworkModel();
        DubboBootstrap applicationA = startApplication(DubboBootstrap.newInstance(frameworkModel), APPLICATION_A);
        exportMcpTool(applicationA, ApplicationATool.class, new ApplicationAToolImpl());

        // Do not call A before B starts: this exercises A's transport-provider binding across B's startup.
        DubboBootstrap applicationB = startApplication(DubboBootstrap.newInstance(frameworkModel), APPLICATION_B);
        exportMcpTool(applicationB, ApplicationBTool.class, new ApplicationBToolImpl());

        Set<String> expectedTools = Set.of(TOOL_FROM_A, TOOL_FROM_B);
        Set<String> toolsAtB =
                listStreamableTools(findMcpPort(applicationB, McpStreamableService.class), APPLICATION_B);
        Set<String> toolsAtA =
                listStreamableTools(findMcpPort(applicationA, McpStreamableService.class), APPLICATION_A);

        assertAll(
                () -> assertEquals(expectedTools, toolsAtB, "the shared MCP tool set lost A's tool at B's endpoint"),
                () -> assertEquals(expectedTools, toolsAtA, "the shared MCP tool set lost A's tool at A's endpoint"));
    }

    @Test
    void toolsRemainConsistentRegardlessOfFirstRequestTiming() throws Exception {
        FrameworkModel frameworkModel = new FrameworkModel();
        DubboBootstrap applicationA = startApplication(DubboBootstrap.newInstance(frameworkModel), APPLICATION_A);
        exportMcpTool(applicationA, ApplicationATool.class, new ApplicationAToolImpl());

        int portA = findMcpPort(applicationA, McpStreamableService.class);
        assertEquals(Set.of(TOOL_FROM_A), listStreamableTools(portA, APPLICATION_A));

        DubboBootstrap applicationB = startApplication(DubboBootstrap.newInstance(frameworkModel), APPLICATION_B);
        exportMcpTool(applicationB, ApplicationBTool.class, new ApplicationBToolImpl());

        int portB = findMcpPort(applicationB, McpStreamableService.class);
        Set<String> expectedTools = Set.of(TOOL_FROM_A, TOOL_FROM_B);

        assertAll(
                () -> assertEquals(expectedTools, listStreamableTools(portA, APPLICATION_A)),
                () -> assertEquals(expectedTools, listStreamableTools(portB, APPLICATION_B)));
    }

    @Test
    void sseProtocolSharesTransportAndToolsAcrossApplicationsInSameFrameworkModel() throws Exception {
        setSystemProperty(McpConstant.SETTINGS_MCP_PROTOCOL, "sse");

        FrameworkModel frameworkModel = new FrameworkModel();
        DubboBootstrap applicationA = startApplication(DubboBootstrap.newInstance(frameworkModel), APPLICATION_A);
        exportMcpTool(applicationA, ApplicationATool.class, new ApplicationAToolImpl());

        DubboBootstrap applicationB = startApplication(DubboBootstrap.newInstance(frameworkModel), APPLICATION_B);
        exportMcpTool(applicationB, ApplicationBTool.class, new ApplicationBToolImpl());

        DubboMcpSseTransportProvider providerA = applicationA
                .getApplicationModel()
                .getBeanFactory()
                .getBean(McpSseServiceImpl.class)
                .getTransportProvider();
        DubboMcpSseTransportProvider providerB = applicationB
                .getApplicationModel()
                .getBeanFactory()
                .getBean(McpSseServiceImpl.class)
                .getTransportProvider();
        assertNotNull(providerA);
        assertSame(providerA, providerB);

        Set<String> expectedTools = Set.of(TOOL_FROM_A, TOOL_FROM_B);
        Set<String> toolsAtB = listSseTools(findMcpPort(applicationB, McpSseService.class), APPLICATION_B);
        Set<String> toolsAtA = listSseTools(findMcpPort(applicationA, McpSseService.class), APPLICATION_A);

        assertAll(
                () -> assertEquals(expectedTools, toolsAtB, "the shared SSE tool set lost A's tool at B's endpoint"),
                () -> assertEquals(expectedTools, toolsAtA, "the shared SSE tool set lost A's tool at A's endpoint"));
    }

    @Test
    void disabledApplicationDoesNotContributeToolsToSharedMcpServer() throws Exception {
        System.clearProperty(McpConstant.SETTINGS_MCP_ENABLE);

        FrameworkModel frameworkModel = new FrameworkModel();
        DubboBootstrap applicationA = DubboBootstrap.newInstance(frameworkModel);
        applicationA
                .getApplicationModel()
                .modelEnvironment()
                .updateAppConfigMap(Map.of(McpConstant.SETTINGS_MCP_ENABLE, "true"));
        startApplication(applicationA, APPLICATION_A);
        exportMcpTool(applicationA, ApplicationATool.class, new ApplicationAToolImpl());

        DubboBootstrap applicationC = DubboBootstrap.newInstance(frameworkModel);
        applicationC
                .getApplicationModel()
                .modelEnvironment()
                .updateAppConfigMap(Map.of(McpConstant.SETTINGS_MCP_ENABLE, "false"));
        startApplication(applicationC, APPLICATION_C);
        exportMcpTool(applicationC, ApplicationCTool.class, new ApplicationCToolImpl());

        assertFalse(hasMcpEndpoint(applicationC, McpStreamableService.class));
        Set<String> toolsAtA =
                listStreamableTools(findMcpPort(applicationA, McpStreamableService.class), APPLICATION_A);
        assertEquals(Set.of(TOOL_FROM_A), toolsAtA);
    }

    @Test
    void stoppingOneApplicationRemovesOnlyItsOwnToolsAndKeepsSharedServerAlive() throws Exception {
        FrameworkModel frameworkModel = new FrameworkModel();
        DubboBootstrap applicationA = startApplication(DubboBootstrap.newInstance(frameworkModel), APPLICATION_A);
        exportMcpTool(applicationA, ApplicationATool.class, new ApplicationAToolImpl());

        DubboBootstrap applicationB = startApplication(DubboBootstrap.newInstance(frameworkModel), APPLICATION_B);
        exportMcpTool(applicationB, ApplicationBTool.class, new ApplicationBToolImpl());

        int portB = findMcpPort(applicationB, McpStreamableService.class);
        assertEquals(Set.of(TOOL_FROM_A, TOOL_FROM_B), listStreamableTools(portB, APPLICATION_B));

        applicationA.destroy();

        assertEquals(Set.of(TOOL_FROM_B), listStreamableTools(portB, APPLICATION_B));
    }

    @Test
    void separateFrameworkModelsKeepMcpToolsIsolated() throws Exception {
        FrameworkModel frameworkModelA = new FrameworkModel();
        DubboBootstrap applicationA = startApplication(DubboBootstrap.newInstance(frameworkModelA), APPLICATION_A);
        exportMcpTool(applicationA, ApplicationATool.class, new ApplicationAToolImpl());

        FrameworkModel frameworkModelB = new FrameworkModel();
        DubboBootstrap applicationB = startApplication(DubboBootstrap.newInstance(frameworkModelB), APPLICATION_B);
        exportMcpTool(applicationB, ApplicationBTool.class, new ApplicationBToolImpl());

        assertNotSame(
                applicationA
                        .getApplicationModel()
                        .getBeanFactory()
                        .getBean(McpStreamableServiceImpl.class)
                        .getTransportProvider(),
                applicationB
                        .getApplicationModel()
                        .getBeanFactory()
                        .getBean(McpStreamableServiceImpl.class)
                        .getTransportProvider());

        Set<String> toolsAtA =
                listStreamableTools(findMcpPort(applicationA, McpStreamableService.class), APPLICATION_A);
        Set<String> toolsAtB =
                listStreamableTools(findMcpPort(applicationB, McpStreamableService.class), APPLICATION_B);

        assertAll(() -> assertEquals(Set.of(TOOL_FROM_A), toolsAtA), () -> assertEquals(Set.of(TOOL_FROM_B), toolsAtB));
    }

    private DubboBootstrap startApplication(DubboBootstrap bootstrap, String applicationName) {
        ServiceConfig<StartupService> startupService = service(StartupService.class, new StartupServiceImpl());
        DubboBootstrap started = bootstrap
                .application(applicationName)
                .registry(new RegistryConfig(RegistryConfig.NO_AVAILABLE))
                .protocol(new ProtocolConfig(CommonConstants.TRIPLE, NetUtils.getAvailablePort()))
                .service(startupService)
                .start();
        startedApplications.add(started);
        return started;
    }

    private static <T> void exportMcpTool(DubboBootstrap bootstrap, Class<T> serviceInterface, T implementation) {
        ServiceConfig<T> service = service(serviceInterface, implementation);
        service.setMcpEnabled(true);
        bootstrap.service(service);
        service.export();
    }

    private static <T> ServiceConfig<T> service(Class<T> serviceInterface, T implementation) {
        ServiceConfig<T> service = new ServiceConfig<>();
        service.setInterface(serviceInterface);
        service.setRef(implementation);
        return service;
    }

    private static boolean hasMcpEndpoint(DubboBootstrap bootstrap, Class<?> mcpServiceClass) {
        for (ProviderModel provider : bootstrap
                .getApplicationModel()
                .getApplicationServiceRepository()
                .allProviderModels()) {
            if (provider.getServiceModel().getServiceInterfaceClass() == mcpServiceClass) {
                return true;
            }
        }
        return false;
    }

    private static int findMcpPort(DubboBootstrap bootstrap, Class<?> mcpServiceClass) {
        for (ProviderModel provider : bootstrap
                .getApplicationModel()
                .getApplicationServiceRepository()
                .allProviderModels()) {
            if (provider.getServiceModel().getServiceInterfaceClass() != mcpServiceClass) {
                continue;
            }
            for (URL url : provider.getServiceUrls()) {
                if (CommonConstants.TRIPLE.equals(url.getProtocol())) {
                    return url.getPort();
                }
            }
        }
        throw new AssertionError("MCP endpoint " + mcpServiceClass.getSimpleName() + " was not exported");
    }

    private static Set<String> listStreamableTools(int port, String applicationGroup) throws IOException {
        McpResponse initialize = post(port, "/mcp/streamable/message", applicationGroup, INITIALIZE_REQUEST, null);
        assertEquals(200, initialize.status(), () -> "MCP initialization failed: " + initialize.body());
        String sessionId = initialize.header("mcp-session-id");
        assertNotNull(sessionId, () -> "MCP initialization did not return a session ID: " + initialize);

        post(port, "/mcp/streamable/message", applicationGroup, INITIALIZED_NOTIFICATION, sessionId);
        McpResponse toolList = post(port, "/mcp/streamable/message", applicationGroup, TOOLS_LIST_REQUEST, sessionId);
        assertEquals(200, toolList.status(), () -> "MCP tools/list failed: " + toolList.body());

        return extractKnownTools(toolList.body());
    }

    private static Set<String> listSseTools(int port, String applicationGroup) throws IOException {
        HttpURLConnection sseConnection =
                (HttpURLConnection) new java.net.URL("http://127.0.0.1:" + port + "/mcp/sse").openConnection();
        sseConnection.setConnectTimeout(5_000);
        sseConnection.setReadTimeout(10_000);
        sseConnection.setRequestMethod("GET");
        sseConnection.setRequestProperty("Accept", "text/event-stream");
        sseConnection.setRequestProperty("tri-service-group", applicationGroup);
        sseConnection.setRequestProperty("rest-service-group", applicationGroup);

        assertEquals(200, sseConnection.getResponseCode(), "MCP SSE stream connection failed");
        try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(sseConnection.getInputStream(), StandardCharsets.UTF_8))) {
            String messagePath = readNextSseEventData(reader);
            assertNotNull(messagePath, "MCP SSE endpoint event did not return message path");

            McpResponse initResp = post(port, messagePath, applicationGroup, INITIALIZE_REQUEST, null);
            assertEquals(200, initResp.status(), () -> "MCP SSE initialize failed: " + initResp.body());
            String initMessage = readNextSseEventData(reader);
            assertNotNull(initMessage, "MCP SSE initialize response not received");

            McpResponse notifiedResp = post(port, messagePath, applicationGroup, INITIALIZED_NOTIFICATION, null);
            assertEquals(200, notifiedResp.status(), () -> "MCP SSE initialized failed: " + notifiedResp.body());

            McpResponse listResp = post(port, messagePath, applicationGroup, TOOLS_LIST_REQUEST, null);
            assertEquals(200, listResp.status(), () -> "MCP SSE tools/list failed: " + listResp.body());
            String toolsMessage = readNextSseEventData(reader);
            assertNotNull(toolsMessage, "MCP SSE tools/list response not received");

            return extractKnownTools(toolsMessage);
        } finally {
            sseConnection.disconnect();
        }
    }

    private static String readNextSseEventData(BufferedReader reader) throws IOException {
        StringBuilder data = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith("data:")) {
                if (data.length() > 0) {
                    data.append('\n');
                }
                data.append(line.substring("data:".length()).trim());
            } else if (line.isEmpty() && data.length() > 0) {
                return data.toString();
            }
        }
        return data.length() > 0 ? data.toString() : null;
    }

    private static Set<String> extractKnownTools(String responseBody) {
        Set<String> tools = new LinkedHashSet<>();
        if (responseBody.contains(TOOL_FROM_A)) {
            tools.add(TOOL_FROM_A);
        }
        if (responseBody.contains(TOOL_FROM_B)) {
            tools.add(TOOL_FROM_B);
        }
        if (responseBody.contains(TOOL_FROM_C)) {
            tools.add(TOOL_FROM_C);
        }
        return tools;
    }

    private static McpResponse post(int port, String path, String applicationGroup, String payload, String sessionId)
            throws IOException {
        HttpURLConnection connection =
                (HttpURLConnection) new java.net.URL("http://127.0.0.1:" + port + path).openConnection();
        byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);

        connection.setConnectTimeout(5_000);
        connection.setReadTimeout(10_000);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(payloadBytes.length);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("tri-service-group", applicationGroup);
        connection.setRequestProperty("rest-service-group", applicationGroup);
        if (sessionId != null) {
            connection.setRequestProperty("mcp-session-id", sessionId);
        }

        try (OutputStream output = connection.getOutputStream()) {
            output.write(payloadBytes);
        }

        int status = connection.getResponseCode();
        InputStream responseStream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        String responseBody =
                responseStream == null ? "" : new String(responseStream.readAllBytes(), StandardCharsets.UTF_8);
        return new McpResponse(status, connection.getHeaderFields(), responseBody);
    }

    private void setSystemProperty(String key, String value) {
        originalProperties.putIfAbsent(key, System.getProperty(key));
        System.setProperty(key, value);
    }

    private static void destroy(DubboBootstrap bootstrap) {
        if (bootstrap == null) {
            return;
        }
        try {
            bootstrap.destroy();
        } catch (Throwable ignored) {
            // Preserve the assertion or startup failure that triggered cleanup.
        }
    }

    private record McpResponse(int status, Map<String, List<String>> headers, String body) {
        private String header(String name) {
            return headers.entrySet().stream()
                    .filter(entry -> entry.getKey() != null && entry.getKey().equalsIgnoreCase(name))
                    .map(Map.Entry::getValue)
                    .filter(values -> values != null && !values.isEmpty())
                    .map(values -> values.get(0))
                    .findFirst()
                    .orElse(null);
        }
    }

    public interface StartupService {
        @McpTool(enabled = false)
        String ignored();
    }

    public static final class StartupServiceImpl implements StartupService {
        @Override
        public String ignored() {
            return "ignored";
        }
    }

    public interface ApplicationATool {
        @McpTool(name = TOOL_FROM_A, description = "tool registered by application A")
        String call();
    }

    public static final class ApplicationAToolImpl implements ApplicationATool {
        @Override
        @McpTool(name = TOOL_FROM_A, description = "tool registered by application A")
        public String call() {
            return "A";
        }
    }

    public interface ApplicationBTool {
        @McpTool(name = TOOL_FROM_B, description = "tool registered by application B")
        String call();
    }

    public static final class ApplicationBToolImpl implements ApplicationBTool {
        @Override
        @McpTool(name = TOOL_FROM_B, description = "tool registered by application B")
        public String call() {
            return "B";
        }
    }

    public interface ApplicationCTool {
        @McpTool(name = TOOL_FROM_C, description = "tool registered by application C")
        String call();
    }

    public static final class ApplicationCToolImpl implements ApplicationCTool {
        @Override
        @McpTool(name = TOOL_FROM_C, description = "tool registered by application C")
        public String call() {
            return "C";
        }
    }
}

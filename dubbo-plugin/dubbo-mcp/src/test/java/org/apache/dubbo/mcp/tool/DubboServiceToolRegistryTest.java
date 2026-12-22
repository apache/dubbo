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
package org.apache.dubbo.mcp.tool;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.mcp.annotations.McpTool;
import org.apache.dubbo.mcp.annotations.McpToolParam;
import org.apache.dubbo.mcp.core.McpServiceFilter;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ProviderModel;
import org.apache.dubbo.rpc.model.ServiceDescriptor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpServerFeatures.AsyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class DubboServiceToolRegistryTest {

    @Mock
    private McpAsyncServer mcpServer;

    @Mock
    private DubboOpenApiToolConverter toolConverter;

    @Mock
    private DubboMcpGenericCaller genericCaller;

    @Mock
    private McpServiceFilter mcpServiceFilter;

    @Mock
    private ProviderModel providerModel;

    @Mock
    private ServiceDescriptor serviceDescriptor;

    private DubboServiceToolRegistry registry;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        registry = new DubboServiceToolRegistry(mcpServer, toolConverter, genericCaller, mcpServiceFilter);
    }

    @Test
    void testRegistryConstruction() {
        assertNotNull(registry);
    }

    @Test
    void testRegisterService_WithNullUrls() {
        when(providerModel.getServiceModel()).thenReturn(serviceDescriptor);
        when(providerModel.getServiceUrls()).thenReturn(null);

        int result = registry.registerService(providerModel);

        assertEquals(0, result);
    }

    @Test
    void testRegisterService_WithEmptyUrls() {
        when(providerModel.getServiceModel()).thenReturn(serviceDescriptor);
        when(providerModel.getServiceUrls()).thenReturn(new ArrayList<>());

        int result = registry.registerService(providerModel);

        assertEquals(0, result);
    }

    @Test
    void testRegisterService_WithNullServiceInterface() {
        List<URL> urls = createMockUrls();
        when(providerModel.getServiceModel()).thenReturn(serviceDescriptor);
        when(providerModel.getServiceUrls()).thenReturn(urls);
        when(serviceDescriptor.getServiceInterfaceClass()).thenReturn(null);

        int result = registry.registerService(providerModel);

        assertEquals(0, result);
    }

    @Test
    void testRegisterService_WithValidService() {
        setupValidProviderModel();
        when(mcpServiceFilter.shouldExposeMethodAsMcpTool(any(), any())).thenReturn(true);
        when(mcpServiceFilter.getMcpToolConfig(any(), any())).thenReturn(createMockToolConfig());
        when(mcpServer.addTool(any())).thenReturn(Mono.empty());

        int result = registry.registerService(providerModel);

        assertTrue(result > 0);
        verify(mcpServer, atLeastOnce()).addTool(any());
    }

    @Test
    void registersInheritedToolWithItsSchemaAndCallsTheExportedInterface() {
        Map<String, AsyncToolSpecification> tools = registerTools(Orders.class);

        assertEquals(Set.of("count_orders", "get_order"), tools.keySet());
        AsyncToolSpecification lookup = tools.get("get_order");
        assertEquals(List.of("order_id"), lookup.tool().inputSchema().required());
        assertTrue(lookup.tool().inputSchema().properties().containsKey("order_id"));

        Map<String, Object> args = Map.of("order_id", "42");
        lookup.call().apply(null, args).block();
        verify(genericCaller)
                .execute(
                        Orders.class.getName(),
                        "lookup",
                        List.of("order_id"),
                        new Class<?>[] {String.class},
                        args,
                        null,
                        null);

        when(mcpServer.removeTool(anyString())).thenReturn(Mono.empty());
        registry.unregisterService(providerModel);
        verify(mcpServer).removeTool("get_order");
        verify(mcpServer).removeTool("count_orders");
    }

    @Test
    void discoversInheritedToolAnnotatedOnlyOnTheImplementation() {
        when(providerModel.getServiceInstance()).thenReturn(new OrderServiceImpl());
        Map<String, AsyncToolSpecification> tools = registerTools(OrderService.class);

        assertEquals(Set.of("count_orders", "get_order"), tools.keySet());
        verify(mcpServer, times(2)).addTool(any());
        AsyncToolSpecification lookup = tools.get("get_order");
        assertEquals(List.of("order_id"), lookup.tool().inputSchema().required());

        Map<String, Object> args = Map.of("order_id", "42");
        lookup.call().apply(null, args).block();
        verify(genericCaller)
                .execute(
                        OrderService.class.getName(),
                        "lookup",
                        List.of("order_id"),
                        new Class<?>[] {String.class},
                        args,
                        null,
                        null);
    }

    @Test
    void keepsOpenApiFallbackWhenOnlyInheritedToolsArePresent() {
        Map<String, AsyncToolSpecification> tools = registerTools(InheritedOnly.class);

        verify(toolConverter).convertToTools(eq(serviceDescriptor), any(), any());
        assertTrue(tools.containsKey("get_order"));
    }

    @Test
    void serviceLevelEnablementStillIncludesDeclaredMethods() {
        Map<String, AsyncToolSpecification> tools = registerTools(OtherOrders.class);

        assertEquals(Set.of("helper", "get_order"), tools.keySet());
    }

    @Test
    void registersOnlyEnabledAnnotatedMethodsOnceAcrossADiamond() {
        Map<String, AsyncToolSpecification> tools = registerTools(CombinedOrders.class);

        assertEquals(Set.of("count_orders", "get_order"), tools.keySet());
        verify(mcpServer, times(2)).addTool(any());
    }

    @Test
    void preservesTheStringParameterOfAnInheritedGenericTool() {
        Map<String, AsyncToolSpecification> tools = registerTools(OrderSearch.class);

        assertEquals(Set.of("get_order", "count_orders"), tools.keySet());
        verify(mcpServer, times(2)).addTool(any());
        AsyncToolSpecification lookup = tools.get("get_order");
        assertEquals(List.of("order_id"), lookup.tool().inputSchema().required());
        Map<?, ?> orderId = (Map<?, ?>) lookup.tool().inputSchema().properties().get("order_id");
        assertEquals("string", orderId.get("type"));

        Map<String, Object> args = Map.of("order_id", "42");
        lookup.call().apply(null, args).block();
        verify(genericCaller)
                .execute(
                        OrderSearch.class.getName(),
                        "lookup",
                        List.of("order_id"),
                        new Class<?>[] {String.class},
                        args,
                        null,
                        null);
    }

    @Test
    void respectsDisabledOverride() {
        Map<String, AsyncToolSpecification> tools = registerTools(DisabledOrders.class);

        assertEquals(Set.of("count_orders"), tools.keySet());
    }

    @Test
    void keepsChildToolWhenAnInheritedToolHasTheSameName() {
        Map<String, AsyncToolSpecification> tools = registerTools(ConflictingOrders.class);

        assertEquals(Set.of("get_order"), tools.keySet());
        assertTrue(tools.get("get_order").tool().inputSchema().properties().isEmpty());
    }

    private Map<String, AsyncToolSpecification> registerTools(Class<?> service) {
        when(providerModel.getServiceModel()).thenReturn(serviceDescriptor);
        when(providerModel.getServiceKey()).thenReturn(service.getName());
        doReturn(service).when(serviceDescriptor).getServiceInterfaceClass();
        when(serviceDescriptor.getInterfaceName()).thenReturn(service.getName());
        when(providerModel.getServiceUrls())
                .thenReturn(List.of(URL.valueOf("tri://localhost:50051/orders?mcp.enabled=true")));
        registry = new DubboServiceToolRegistry(
                mcpServer, toolConverter, genericCaller, new McpServiceFilter(ApplicationModel.defaultModel()));
        Map<String, AsyncToolSpecification> tools = new HashMap<>();
        when(mcpServer.addTool(any())).thenAnswer(invocation -> {
            AsyncToolSpecification spec = invocation.getArgument(0);
            tools.put(spec.tool().name(), spec);
            return Mono.empty();
        });
        int count = registry.registerService(providerModel);
        assertEquals(tools.size(), count);
        return tools;
    }

    interface OrderOperations {
        String lookup(@McpToolParam(name = "order_id", required = true) String id);

        String helper();

        @McpTool
        String disabled();
    }

    interface OrderService extends OrderOperations {
        @McpTool(name = "count_orders")
        int count();
    }

    static class OrderServiceImpl implements OrderService {
        @Override
        @McpTool(name = "get_order")
        public String lookup(String id) {
            return id;
        }

        @Override
        public String helper() {
            return "helper";
        }

        @Override
        @McpTool(enabled = false)
        public String disabled() {
            return "disabled";
        }

        @Override
        public int count() {
            return 0;
        }
    }

    interface GenericLookup<T> {
        String lookup(T id);
    }

    interface StringLookup extends GenericLookup<String> {
        @Override
        @McpTool(name = "get_order")
        String lookup(@McpToolParam(name = "order_id", required = true) String id);
    }

    interface OrderSearch extends StringLookup {
        @McpTool(name = "count_orders")
        int count();
    }

    interface OrderLookup {
        @McpTool(name = "get_order")
        String lookup(@McpToolParam(name = "order_id", required = true) String id);
    }

    interface InheritedOnly extends OrderLookup {}

    interface Orders extends OrderLookup {
        @McpTool(name = "count_orders")
        int count();
    }

    interface OtherOrders extends OrderLookup {
        String helper();

        @McpTool(enabled = false)
        String disabled();
    }

    interface CombinedOrders extends InheritedOnly, OtherOrders {
        @McpTool(name = "count_orders")
        int count();
    }

    interface DisabledOrders extends OrderLookup {
        @Override
        @McpTool(enabled = false)
        String lookup(String id);

        @McpTool(name = "count_orders")
        int count();
    }

    interface ConflictingOrders extends OrderLookup {
        @McpTool(name = "get_order")
        String current();
    }

    @Test
    void testRegisterService_WithServiceLevelTools() {
        setupValidProviderModel();
        when(mcpServiceFilter.shouldExposeMethodAsMcpTool(any(), any())).thenReturn(false);
        when(mcpServiceFilter.shouldExposeAsMcpTool(any())).thenReturn(true);
        when(toolConverter.convertToTools(any(), any(), any())).thenReturn(createMockTools());
        when(mcpServer.addTool(any())).thenReturn(Mono.empty());

        int result = registry.registerService(providerModel);

        assertTrue(result >= 0);
    }

    @Test
    void testRegisterService_WithException() {
        when(providerModel.getServiceModel()).thenThrow(new RuntimeException("Test exception"));

        assertThrows(RuntimeException.class, () -> {
            registry.registerService(providerModel);
        });
    }

    @Test
    void testUnregisterService_WithExistingService() {
        setupValidProviderModel();
        when(mcpServiceFilter.shouldExposeMethodAsMcpTool(any(), any())).thenReturn(true);
        when(mcpServiceFilter.getMcpToolConfig(any(), any())).thenReturn(createMockToolConfig());
        when(mcpServer.addTool(any())).thenReturn(Mono.empty());
        when(mcpServer.removeTool(anyString())).thenReturn(Mono.empty());

        registry.registerService(providerModel);

        assertDoesNotThrow(() -> registry.unregisterService(providerModel));
    }

    @Test
    void testUnregisterService_WithNonExistentService() {
        when(providerModel.getServiceKey()).thenReturn("nonExistentService");

        assertDoesNotThrow(() -> registry.unregisterService(providerModel));
    }

    @Test
    void testUnregisterService_WithException() {
        setupValidProviderModel();
        when(mcpServiceFilter.shouldExposeMethodAsMcpTool(any(), any())).thenReturn(true);
        when(mcpServiceFilter.getMcpToolConfig(any(), any())).thenReturn(createMockToolConfig());
        when(mcpServer.addTool(any())).thenReturn(Mono.empty());
        when(mcpServer.removeTool(anyString())).thenThrow(new RuntimeException("Test exception"));

        registry.registerService(providerModel);

        assertDoesNotThrow(() -> registry.unregisterService(providerModel));
    }

    @Test
    void testClearRegistry() {
        assertDoesNotThrow(() -> registry.clearRegistry());
    }

    @Test
    void testToolCall_MapResult_ResultIsJsonObject() {
        Map<String, Object> payload = Map.of("name", "dubbo", "port", 20880);
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(payload);

        McpSchema.CallToolResult result = invokeTool(spec);

        String text = firstContentText(result);
        assertTrue(text.contains("\"name\":\"dubbo\""));
        assertTrue(text.contains("\"port\":20880"));
    }

    @Test
    void testToolCall_StringResult_ReturnsRawString() {
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult("hello world");

        McpSchema.CallToolResult result = invokeTool(spec);

        assertEquals("hello world", firstContentText(result));
    }

    @Test
    void testToolCall_NullResult_ReturnsNullLiteral() {
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(null);

        McpSchema.CallToolResult result = invokeTool(spec);

        assertEquals("null", firstContentText(result));
    }

    @Test
    void testToolCall_ListResult_ResultIsJsonArray() {
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(List.of("a", "b"));

        McpSchema.CallToolResult result = invokeTool(spec);

        assertEquals("[\"a\",\"b\"]", firstContentText(result));
    }

    @Test
    void testToolCall_PojoResult_ResultIsJsonObject() {
        ResultBean bean = new ResultBean();
        bean.name = "echo";
        bean.age = 18;
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(bean);

        McpSchema.CallToolResult result = invokeTool(spec);

        String text = firstContentText(result);
        assertTrue(text.contains("\"name\":\"echo\""));
        assertTrue(text.contains("\"age\":18"));
    }

    @Test
    void testToolCall_CyclicResult_ReturnsSerializationFailureText() {
        SelfRef cyclic = new SelfRef();
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(cyclic);

        McpSchema.CallToolResult result = invokeTool(spec);

        assertEquals("Tool execution completed, but the result could not be serialized.", firstContentText(result));
        verify(genericCaller, times(1)).execute(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void testToolCall_ArrayWithCyclicElement_ReturnsSerializationFailureText() {
        SelfRef cyclic = new SelfRef();
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(new Object[] {cyclic});

        McpSchema.CallToolResult result = invokeTool(spec);

        assertEquals("Tool execution completed, but the result could not be serialized.", firstContentText(result));
        verify(genericCaller, times(1)).execute(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void testToolCall_Exception_FailureContentContainsMessage() {
        setupValidProviderModel();
        when(mcpServiceFilter.shouldExposeMethodAsMcpTool(any(), any())).thenReturn(true);
        when(mcpServiceFilter.getMcpToolConfig(any(), any())).thenReturn(createMockToolConfig());
        when(mcpServer.addTool(any())).thenReturn(Mono.empty());
        when(genericCaller.execute(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("boom"));

        registry.registerService(providerModel);
        McpServerFeatures.AsyncToolSpecification spec = captureRegisteredToolSpec("testTool");

        McpSchema.CallToolResult result = invokeTool(spec);

        String text = firstContentText(result);
        assertTrue(text.contains("Tool execution failed"));
        assertTrue(text.contains("boom"));
    }

    @Test
    void testToolCall_IntegerScalar_ReturnsJsonNumber() {
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(42);

        McpSchema.CallToolResult result = invokeTool(spec);

        assertEquals("42", firstContentText(result));
    }

    @Test
    void testToolCall_BooleanScalar_ReturnsJsonBoolean() {
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(Boolean.TRUE);

        McpSchema.CallToolResult result = invokeTool(spec);

        assertEquals("true", firstContentText(result));
    }

    @Test
    void testToolCall_DoubleScalar_ReturnsJsonNumber() {
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(3.14);

        McpSchema.CallToolResult result = invokeTool(spec);

        assertEquals("3.14", firstContentText(result));
    }

    @Test
    void testToolCall_StringArray_BecomesJsonArray() {
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(new String[] {"a", "b"});

        McpSchema.CallToolResult result = invokeTool(spec);

        assertEquals("[\"a\",\"b\"]", firstContentText(result));
    }

    @Test
    void testToolCall_IntArray_BecomesJsonArray() {
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(new int[] {1, 2});

        McpSchema.CallToolResult result = invokeTool(spec);

        assertEquals("[1,2]", firstContentText(result));
    }

    @Test
    void testToolCall_SetResult_BecomesJsonArray() {
        Set<String> set = new HashSet<>(List.of("x", "y"));
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(set);

        McpSchema.CallToolResult result = invokeTool(spec);

        String text = firstContentText(result);
        assertTrue(text.contains("\"x\""));
        assertTrue(text.contains("\"y\""));
    }

    @Test
    void testToolCall_EmptyList_ReturnsEmptyArray() {
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(Collections.emptyList());

        McpSchema.CallToolResult result = invokeTool(spec);

        assertEquals("[]", firstContentText(result));
    }

    @Test
    void testToolCall_EmptyMap_ReturnsEmptyObject() {
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(Collections.emptyMap());

        McpSchema.CallToolResult result = invokeTool(spec);

        assertEquals("{}", firstContentText(result));
    }

    @Test
    void testToolCall_NestedPojo_SerializedAsNestedJson() {
        InnerBean inner = new InnerBean();
        inner.code = "c1";
        OuterBean outer = new OuterBean();
        outer.name = "root";
        outer.child = inner;
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(outer);

        McpSchema.CallToolResult result = invokeTool(spec);

        String text = firstContentText(result);
        assertTrue(text.contains("\"name\":\"root\""));
        assertTrue(text.contains("\"code\":\"c1\""));
    }

    @Test
    void testToolCall_PojoWithArrayField_SerializesNestedArray() {
        ArrayBean bean = new ArrayBean();
        bean.name = "order";
        bean.tags = new String[] {"a", "b"};
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(bean);

        McpSchema.CallToolResult result = invokeTool(spec);

        String text = firstContentText(result);
        assertTrue(text.contains("\"name\":\"order\""));
        assertTrue(text.contains("\"tags\":[\"a\",\"b\"]"));
    }

    @Test
    void testToolCall_NestedMapList_SerializedDeeply() {
        Map<String, Object> payload = Map.of("tags", List.of(Map.of("k", "v")));
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(payload);

        McpSchema.CallToolResult result = invokeTool(spec);

        String text = firstContentText(result);
        assertTrue(text.contains("\"tags\""));
        assertTrue(text.contains("\"k\":\"v\""));
    }

    @Test
    void testToolCall_ListWithNullElement_PreservesNull() {
        McpServerFeatures.AsyncToolSpecification spec = registerToolWithResult(Arrays.asList("a", null));

        McpSchema.CallToolResult result = invokeTool(spec);

        assertEquals("[\"a\",null]", firstContentText(result));
    }

    private McpServerFeatures.AsyncToolSpecification registerToolWithResult(Object result) {
        setupValidProviderModel();
        when(mcpServiceFilter.shouldExposeMethodAsMcpTool(any(), any())).thenReturn(true);
        when(mcpServiceFilter.getMcpToolConfig(any(), any())).thenReturn(createMockToolConfig());
        when(mcpServer.addTool(any())).thenReturn(Mono.empty());
        when(genericCaller.execute(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(result);

        registry.registerService(providerModel);
        return captureRegisteredToolSpec("testTool");
    }

    private McpServerFeatures.AsyncToolSpecification captureRegisteredToolSpec(String toolName) {
        ArgumentCaptor<McpServerFeatures.AsyncToolSpecification> captor =
                ArgumentCaptor.forClass(McpServerFeatures.AsyncToolSpecification.class);
        verify(mcpServer, atLeastOnce()).addTool(captor.capture());
        return captor.getAllValues().stream()
                .filter(spec -> toolName.equals(spec.tool().name()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Tool not registered: " + toolName));
    }

    private McpSchema.CallToolResult invokeTool(McpServerFeatures.AsyncToolSpecification spec) {
        return spec.callHandler()
                .apply(null, new McpSchema.CallToolRequest("testTool", Map.of("param", "v"), null))
                .block();
    }

    private String firstContentText(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    public static class ResultBean {
        public String name;
        public int age;
    }

    public static class InnerBean {
        public String code;
    }

    public static class OuterBean {
        public String name;
        public InnerBean child;
    }

    public static class ArrayBean {
        public String name;
        public String[] tags;
    }

    public static class SelfRef {
        public String name = "self";
        public SelfRef self = this;
    }

    private void setupValidProviderModel() {
        List<URL> urls = createMockUrls();
        Class<?> mockInterface = TestInterface.class;

        when(providerModel.getServiceModel()).thenReturn(serviceDescriptor);
        when(providerModel.getServiceUrls()).thenReturn(urls);
        when(providerModel.getServiceKey()).thenReturn("testService");
        when(serviceDescriptor.getServiceInterfaceClass()).thenReturn((Class) mockInterface);
        when(serviceDescriptor.getInterfaceName()).thenReturn("TestInterface");
    }

    private List<URL> createMockUrls() {
        List<URL> urls = new ArrayList<>();
        URL url = URL.valueOf("dubbo://localhost:20880/TestInterface");
        urls.add(url);
        return urls;
    }

    private McpServiceFilter.McpToolConfig createMockToolConfig() {
        McpServiceFilter.McpToolConfig config = new McpServiceFilter.McpToolConfig();
        config.setToolName("testTool");
        config.setDescription("Test tool description");
        return config;
    }

    private java.util.Map<String, io.modelcontextprotocol.spec.McpSchema.Tool> createMockTools() {
        java.util.Map<String, io.modelcontextprotocol.spec.McpSchema.Tool> tools = new java.util.HashMap<>();
        io.modelcontextprotocol.spec.McpSchema.Tool tool =
                new io.modelcontextprotocol.spec.McpSchema.Tool("testTool", "Test description", "{}");
        tools.put("testTool", tool);
        return tools;
    }

    public interface TestInterface {
        String testMethod(String param);

        void anotherMethod(int value);
    }
}

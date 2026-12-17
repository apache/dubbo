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
import org.apache.dubbo.mcp.core.McpServiceFilter;
import org.apache.dubbo.rpc.model.ProviderModel;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.apache.dubbo.rpc.protocol.tri.rest.mapping.meta.MethodMeta;
import org.apache.dubbo.rpc.protocol.tri.rest.mapping.meta.ServiceMeta;
import org.apache.dubbo.rpc.protocol.tri.rest.openapi.model.Operation;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpServerFeatures.AsyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DubboMcpToolResultTest {

    private final DubboMcpGenericCaller caller = mock(DubboMcpGenericCaller.class);
    private final McpServiceFilter filter = mock(McpServiceFilter.class);
    private final DubboOpenApiToolConverter converter = mock(DubboOpenApiToolConverter.class);

    interface OrderService {
        Object lookup();
    }

    static Stream<Arguments> toolResults() {
        return Stream.of(
                Arguments.of(new String[] {"PO-731", "PO-942"}, "[\"PO-731\",\"PO-942\"]"),
                Arguments.of(new String[] {"a, b", null, "null"}, "[\"a, b\",null,\"null\"]"),
                Arguments.of(new String[] {"a\"b", "c\nd", "e\\f"}, "[\"a\\\"b\",\"c\\nd\",\"e\\\\f\"]"),
                Arguments.of(new String[0], "[]"),
                Arguments.of(new int[] {17, 23}, "[17,23]"),
                Arguments.of(new int[][] {{1}, {}, null, {2, 3}}, "[[1],[],null,[2,3]]"),
                Arguments.of(new long[] {Long.MIN_VALUE, Long.MAX_VALUE}, "[-9223372036854775808,9223372036854775807]"),
                Arguments.of(new boolean[] {false, true}, "[false,true]"),
                Arguments.of(new Object[] {Map.of("id", 42), null}, "[{\"id\":42},null]"),
                Arguments.of(new byte[] {65, 66, 67}, "\"QUJD\""),
                Arguments.of(new char[] {'O', 'K'}, "\"OK\""),
                Arguments.of(null, "null"),
                Arguments.of("shipped", "shipped"),
                Arguments.of("[1,2]", "[1,2]"),
                Arguments.of(2, "2"),
                Arguments.of(List.of("A", "B"), "[A, B]"),
                Arguments.of(Map.of("status", "shipped"), "{status=shipped}"));
    }

    @ParameterizedTest
    @MethodSource("toolResults")
    void preservesToolResultText(Object result, String expected) {
        when(caller.execute(any(), any(), any(), any(), any(), any(), any())).thenReturn(result);
        assertEquals(expected, call(methodTool()));
    }

    @Test
    void preservesArrayFromServiceLevelTool() throws NoSuchMethodException {
        when(filter.shouldExposeAsMcpTool(any())).thenReturn(true);
        Tool tool = new Tool("lookup", "List orders", "{\"type\":\"object\",\"properties\":{}}");
        when(converter.convertToTools(any(), any(), any())).thenReturn(Map.of("lookup", tool));
        ServiceMeta service = new ServiceMeta(List.of(OrderService.class), null, null, serviceUrl(), null);
        MethodMeta method = new MethodMeta(List.of(OrderService.class.getMethod("lookup")), null, service);
        when(converter.getOperationByToolName("lookup")).thenReturn(new Operation().setMeta(method));
        when(caller.execute(any(), any(), any(), any(), any(), any(), any())).thenReturn(new int[] {42, 73});

        assertEquals("[42,73]", call(registerTool()));
    }

    @Test
    void doesNotRetryTheProviderIfAnArrayElementCannotBeSerialized() {
        AsyncToolSpecification tool = methodTool();
        when(caller.execute(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new Object[] {new Object()})
                .thenReturn(new String[] {"PO-942"});

        CallToolResult failure = tool.call().apply(null, Map.of()).block();
        assertTrue(failure.isError());
        assertEquals("Tool execution completed, but the array result could not be serialized.", text(failure));
        verify(caller).execute(any(), any(), any(), any(), any(), any(), any());
        assertEquals("[\"PO-942\"]", call(tool));
        verify(caller, times(2)).execute(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void keepsProviderFailuresDistinctFromResultSerializationFailures() {
        when(caller.execute(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("order missing"));

        assertEquals("Tool execution failed: order missing", call(methodTool()));
        verify(caller).execute(any(), any(), any(), any(), any(), any(), any());
    }

    private AsyncToolSpecification methodTool() {
        when(filter.shouldExposeMethodAsMcpTool(any(), any())).thenReturn(true);
        when(filter.getMcpToolConfig(any(), any())).thenReturn(new McpServiceFilter.McpToolConfig());
        return registerTool();
    }

    private URL serviceUrl() {
        return URL.valueOf("dubbo://localhost:20880/" + OrderService.class.getName());
    }

    private AsyncToolSpecification registerTool() {
        ProviderModel provider = mock(ProviderModel.class);
        ServiceDescriptor descriptor = mock(ServiceDescriptor.class);
        when(provider.getServiceModel()).thenReturn(descriptor);
        when(provider.getServiceUrls()).thenReturn(List.of(serviceUrl()));
        when(provider.getServiceKey()).thenReturn("OrderService");
        when(descriptor.getInterfaceName()).thenReturn(OrderService.class.getName());
        doReturn(OrderService.class).when(descriptor).getServiceInterfaceClass();

        McpAsyncServer server = mock(McpAsyncServer.class);
        when(server.addTool(any())).thenReturn(Mono.empty());
        DubboServiceToolRegistry registry = new DubboServiceToolRegistry(server, converter, caller, filter);
        assertEquals(1, registry.registerService(provider));

        ArgumentCaptor<AsyncToolSpecification> tool = ArgumentCaptor.forClass(AsyncToolSpecification.class);
        verify(server).addTool(tool.capture());
        return tool.getValue();
    }

    private String call(AsyncToolSpecification tool) {
        return text(tool.call().apply(null, Map.of()).block());
    }

    private String text(CallToolResult response) {
        assertEquals(1, response.content().size());
        TextContent content =
                assertInstanceOf(TextContent.class, response.content().get(0));
        return content.text();
    }
}

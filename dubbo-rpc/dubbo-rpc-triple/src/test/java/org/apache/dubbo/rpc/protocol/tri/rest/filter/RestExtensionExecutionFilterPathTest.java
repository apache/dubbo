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
package org.apache.dubbo.rpc.protocol.tri.rest.filter;

import org.apache.dubbo.remoting.http12.HttpRequest;
import org.apache.dubbo.remoting.http12.HttpResponse;
import org.apache.dubbo.remoting.http12.rest.Mapping;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.protocol.tri.rest.RestConstants;
import org.apache.dubbo.rpc.protocol.tri.test.TestRequest;
import org.apache.dubbo.rpc.protocol.tri.test.TestResponse;
import org.apache.dubbo.rpc.protocol.tri.test.TestRunner;
import org.apache.dubbo.rpc.protocol.tri.test.TestRunnerBuilder;

import java.util.Collections;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RestExtensionExecutionFilterPathTest {

    private final PathServiceImpl service = new PathServiceImpl();
    private TestRunner runner;

    @AfterEach
    void tearDown() {
        if (runner != null) {
            runner.destroy();
        }
        FrameworkModel.destroyAll();
    }

    @ParameterizedTest
    @MethodSource("protectedPaths")
    void appliesFilterToEveryPathReachingProtectedHandler(Class<? extends RestFilter> filter, String path) {
        start(filter);

        TestResponse denied = runner.run(new TestRequest(path));
        assertEquals(403, denied.getStatus(), path);
        assertEquals(0, service.calls, "Denied requests must not invoke the service");

        TestResponse allowed = runner.run(new TestRequest(path).setHeader("x-authorized", "true"));
        assertEquals(200, allowed.getStatus(), path);
        assertEquals("secret", allowed.getBody(String.class));
        assertEquals(path, allowed.getHeader("x-filter-uri"), "Keep the original request URI available to filters");
        assertEquals(1, service.calls);
    }

    static Stream<Arguments> protectedPaths() {
        return Stream.of(
                        "/admin/secret",
                        "//admin/secret",
                        "/./admin/secret",
                        "/public/../admin/secret",
                        "/admin//secret",
                        "/admin/./secret",
                        "/admin/secret?name=value")
                .flatMap(path ->
                        Stream.of(Arguments.of(ExactFilter.class, path), Arguments.of(PrefixFilter.class, path)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/admin/open", "//admin/open", "/admin/./open"})
    void appliesExclusionsToTheNormalizedPath(String path) {
        start(ExcludingFilter.class);
        assertEquals("open", runner.get(path));
        assertEquals(1, service.calls);
    }

    @Test
    void cannotUseAnExcludedPathToReachProtectedHandler() {
        start(ExcludingFilter.class);
        assertEquals(403, runner.run(new TestRequest("/admin/open/../secret")).getStatus());
        assertEquals(0, service.calls);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/items/42", "/items/%34%32", "/items//%34%32"})
    void matchesTheDecodedPath(String path) {
        start(ExactFilter.class);
        assertEquals(403, runner.run(new TestRequest(path)).getStatus());
        assertEquals(0, service.calls);
    }

    @Test
    void preservesUnprotectedRoutes() {
        start(ExactFilter.class);
        assertEquals("open", runner.get("/admin/open"));
        assertEquals("open", runner.get("/public/../admin/open"));
        assertEquals("item", runner.get("/items/43"));
        assertEquals(3, service.calls);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/admin/secret", "//admin/secret", "/admin/open"})
    void preservesGlobalFilters(String path) {
        start(BlockingFilter.class);
        assertEquals(403, runner.run(new TestRequest(path)).getStatus());
        assertEquals(0, service.calls);
    }

    private void start(Class<? extends RestFilter> filter) {
        runner = TestRunnerBuilder.builder()
                .provider(
                        PathService.class,
                        service,
                        Collections.singletonMap(RestConstants.EXTENSION_KEY, filter.getName()))
                .build();
    }

    @Mapping("/")
    public interface PathService {
        @Mapping("/admin/secret")
        String secret();

        @Mapping("/admin/open")
        String open();

        @Mapping("/items/{id}")
        String item();
    }

    public static class PathServiceImpl implements PathService {
        int calls;

        public String secret() {
            calls++;
            return "secret";
        }

        public String open() {
            calls++;
            return "open";
        }

        public String item() {
            calls++;
            return "item";
        }
    }

    public static class BlockingFilter implements RestFilter {
        @Override
        public void doFilter(HttpRequest request, HttpResponse response, FilterChain chain) throws Exception {
            response.setHeader("x-filter-uri", request.uri());
            if ("true".equals(request.header("x-authorized"))) {
                chain.doFilter(request, response);
            } else {
                response.setStatus(403);
                response.setBody("blocked");
            }
        }
    }

    public static class ExactFilter extends BlockingFilter {
        @Override
        public String[] getPatterns() {
            return new String[] {"/admin/secret", "/items/42"};
        }
    }

    public static class PrefixFilter extends BlockingFilter {
        @Override
        public String[] getPatterns() {
            return new String[] {"/admin/**"};
        }
    }

    public static class ExcludingFilter extends BlockingFilter {
        @Override
        public String[] getPatterns() {
            return new String[] {"/admin/**", "!/admin/open"};
        }
    }
}

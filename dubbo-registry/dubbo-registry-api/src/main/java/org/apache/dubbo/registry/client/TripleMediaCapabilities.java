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
package org.apache.dubbo.registry.client;

import java.util.Locale;
import java.util.Map;

/** Read the provider's service snapshot, independent of merged consumer URL parameters. */
final class TripleMediaCapabilities {
    private static final String TYPES = "tri.content-types";
    private static final String PROTO = "application/grpc+proto";
    private static final String WRAPPER = "application/triple+wrapper";

    private static final Scope SERVICE = new Scope("");
    private final String expected;
    private final boolean http1;
    private final Scope local;
    private final Scope wire;

    // Compile the request once per directory lookup. Provider metadata is
    // deliberately read afresh for each instance, including on a retry.
    TripleMediaCapabilities(String method, String request, boolean http1) {
        int end = request == null ? -1 : request.indexOf(';');
        this.expected = request == null ? PROTO : canonical(end < 0 ? request : request.substring(0, end));
        this.http1 = http1;
        String name = method == null ? "" : method;
        this.local = new Scope(name + ".");
        this.wire = name.isEmpty() || Character.isUpperCase(name.charAt(0))
                ? local
                : new Scope(Character.toUpperCase(name.charAt(0)) + name.substring(1) + ".");
    }

    private static String canonical(String raw) {
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return "application/grpc".equals(value) ? PROTO : value;
    }

    private static boolean includes(String list, String expected) {
        if (list == null) return false;
        if (list.equals(expected)) return true;
        for (int start = 0; start < list.length(); ) {
            int comma = list.indexOf(',', start);
            int end = comma < 0 ? list.length() : comma;
            while (start < end && list.charAt(start) <= ' ') start++;
            while (end > start && list.charAt(end - 1) <= ' ') end--;
            if (matches(list, start, end, expected)
                    || PROTO.equals(expected) && matches(list, start, end, "application/grpc")
                    || "hessian2".equals(expected) && matches(list, start, end, "hessian4")) return true;
            if (comma < 0) break;
            start = comma + 1;
        }
        return false;
    }

    private static boolean matches(String list, int start, int end, String type) {
        return end - start == type.length() && list.regionMatches(true, start, type, 0, type.length());
    }

    boolean supports(Map<String, String> params) {
        boolean legacy = !http1 && PROTO.equals(expected);
        if (params == null || params.isEmpty()) return legacy;
        Scope method =
                local == wire || local.declared(params) || params.containsKey(local.serializations) ? local : wire;
        boolean serviceDeclared = SERVICE.declared(params);
        boolean methodDeclared = method.declared(params);
        if (!serviceDeclared && !methodDeclared) return legacy;
        if (serviceDeclared && !accepts(params, SERVICE) || methodDeclared && !accepts(params, method)) return false;
        if (http1) {
            if (!"application/json".equals(expected)
                    && !"application/proto".equals(expected)
                    && !expected.startsWith("application/vnd.triple.")) return false;
            String port = params.get("tri.http1.port");
            if (port != null && (!port.matches("[1-9][0-9]{0,4}") || Integer.parseInt(port) > 65535)) return false;
        }
        if (!WRAPPER.equals(expected) && !"application/triple+hessian2".equals(expected)) return true;
        return includes(params.get(SERVICE.serializations), "hessian2")
                && (!params.containsKey(method.serializations)
                        || includes(params.get(method.serializations), "hessian2"));
    }

    private boolean accepts(Map<String, String> params, Scope scope) {
        String all = params.get(scope.all);
        if (all != null && !includes(all, expected)) return false;
        String supported = params.get(http1 ? scope.h1 : scope.h2);
        if (supported == null) return !http1 && !params.containsKey(scope.h1);
        return supported.equals(all) || includes(supported, expected);
    }

    private static final class Scope {
        final String all;
        final String h1;
        final String h2;
        final String serializations;

        Scope(String prefix) {
            all = prefix + TYPES;
            h1 = all + ".h1";
            h2 = all + ".h2";
            serializations = prefix + "tri.serializations";
        }

        boolean declared(Map<String, String> params) {
            return params.containsKey(all) || params.containsKey(h1) || params.containsKey(h2);
        }
    }
}

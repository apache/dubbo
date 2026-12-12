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
package org.apache.dubbo.rpc.protocol.tri;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.extension.ExtensionLoader;
import org.apache.dubbo.remoting.http12.exception.UnsupportedMediaTypeException;
import org.apache.dubbo.remoting.http12.message.MediaType;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.apache.dubbo.rpc.protocol.tri.h12.grpc.JavaJsonPackableMethod;

import java.lang.reflect.Type;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import com.google.protobuf.Message;

/** One selection determines the request body, framing and successful response policy. */
public final class TripleContentType {
    public static final TripleContentType LEGACY = new TripleContentType(MediaType.APPLICATION_GRPC_PROTO);
    public static final TripleContentType PROTO = new TripleContentType(MediaType.APPLICATION_GRPC_PROTO);
    public static final TripleContentType JSON = new TripleContentType(new MediaType("application", "grpc+json"));
    public static final TripleContentType WRAPPER =
            new TripleContentType(new MediaType("application", "triple+wrapper"));
    public static final TripleContentType HESSIAN2 =
            new TripleContentType(new MediaType("application", "triple+hessian2"));
    public static final TripleContentType HTTP_PROTO = new TripleContentType(MediaType.APPLICATION_PROTO);
    public static final TripleContentType HTTP_JSON = new TripleContentType(MediaType.APPLICATION_JSON);

    private static final String CUSTOM = "application/vnd.triple.";
    private static final Pattern CODEC_NAME = Pattern.compile("[a-z][a-z0-9-]{0,47}");
    private static final Pattern EXPLICIT_WRAPPER = Pattern.compile(
            "application/triple\\+wrapper(?:[ \\t]*;[ \\t]*serialization[ \\t]*=[ \\t]*(?:hessian[24]|\"hessian[24]\"))?");
    public static final String REQUEST_TYPE = "tri.content-type";
    public static final String ACCEPTED_TYPES = "tri.content-types";
    public static final String HTTP_VERSION = "tri.http-version";
    private static final String PROVIDER = "tri.provider.content-types";
    private static final String PROTOCOL = "tri.protocol.content-types";
    private static final Pattern UTF8 = Pattern.compile("charset[ \t]*=[ \t]*(?:utf-?8|\"utf-?8\")");
    private final MediaType mediaType;
    private final String codecKey;

    private TripleContentType(MediaType mediaType) {
        this(mediaType, null);
    }

    private TripleContentType(MediaType mediaType, String codecKey) {
        this.mediaType = mediaType;
        this.codecKey = codecKey;
    }

    public MediaType mediaType() {
        return mediaType;
    }

    public boolean isHttp() {
        return this == HTTP_PROTO || this == HTTP_JSON || isCustom();
    }

    public boolean isCustom() {
        return codecKey != null;
    }

    public static boolean isWrapper(TripleContentType type) {
        return type == WRAPPER || type == HESSIAN2;
    }

    /** Resolve only locally configured extensions, never arbitrary request tokens. */
    public TripleCodec codec(URL url) {
        if (!isCustom()) throw new IllegalStateException("Expected a custom Triple codec");
        String key = codecKey;
        ExtensionLoader<TripleCodec> loader = url.getOrDefaultFrameworkModel().getExtensionLoader(TripleCodec.class);
        if (!loader.hasExtension(key)) throw new IllegalArgumentException("Unregistered Triple codec: " + key);
        TripleCodec codec = loader.getExtension(key);
        if (codec == null
                || codec.mediaType() == null
                || !mediaType.getName().equals(codec.mediaType().getName())) {
            throw new IllegalArgumentException("Mismatched Triple codec: " + key);
        }
        return codec;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || (isCustom()
                        && other instanceof TripleContentType
                        && codecKey.equals(((TripleContentType) other).codecKey));
    }

    @Override
    public int hashCode() {
        return mediaType.getName().hashCode();
    }

    @Override
    public String toString() {
        return this == LEGACY ? "legacy" : mediaType.getName();
    }

    public boolean isJson() {
        return this == JSON || this == HTTP_JSON;
    }

    public static TripleContentType parse(String value) {
        if (value == null || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) return null;
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("application/triple+")
                && EXPLICIT_WRAPPER.matcher(normalized).matches()) return WRAPPER;
        int index = normalized.indexOf(';');
        if (index < 0) {
            switch (normalized) {
                case "application/grpc":
                case "application/grpc+proto":
                    return PROTO;
                case "application/triple+hessian2":
                    return HESSIAN2;
                case "application/proto":
                    return HTTP_PROTO;
                default:
                    if (normalized.startsWith(CUSTOM)) {
                        String key = normalized.substring(CUSTOM.length());
                        if (!CODEC_NAME.matcher(key).matches()) return null;
                        return new TripleContentType(new MediaType("application", "vnd.triple." + key), key);
                    }
                    break;
            }
        } else {
            if (!UTF8.matcher(normalized.substring(index + 1).trim()).matches()) return null;
            normalized = normalized.substring(0, index).trim();
        }
        if ("application/json".equals(normalized)) return HTTP_JSON;
        return "application/grpc+json".equals(normalized) ? JSON : null;
    }

    public static TripleContentType parseGrpc(String value) {
        TripleContentType type = parse(value);
        return type != null && !type.isHttp() ? type : null;
    }

    private static String methodOption(URL url, String method, String key) {
        if (method == null || method.isEmpty()) return null;
        String value = url.getMethodParameterStrict(method, key);
        return value != null ? value : url.getParameter(method + "." + key);
    }

    public static TripleContentType outbound(URL url, String method) {
        return outbound(url, method, null);
    }

    public static TripleContentType outbound(URL url, String method, Object override) {
        if (override != null && !(override instanceof String)) {
            throw new IllegalArgumentException("Expected a Triple content type string");
        }
        String value = override == null ? methodOption(url, method, REQUEST_TYPE) : (String) override;
        if (value == null) value = url.getParameter(REQUEST_TYPE);
        if (value == null) return LEGACY;
        TripleContentType type = parse(value);
        if (type == null) throw new IllegalArgumentException("Unsupported Triple content type");
        return type;
    }

    public static String source(URL url, String method, Object override) {
        if (override != null) return "call";
        if (methodOption(url, method, REQUEST_TYPE) != null) return "method";
        String source = url.getParameter("tri.content-type-source");
        if ("consumer".equals(source) || "protocol".equals(source)) return source;
        return url.hasParameter(REQUEST_TYPE) ? "reference" : "default";
    }

    public void validateAttachments(Map<String, Object> attachments) {
        if (this == LEGACY || attachments == null) return;
        for (Map.Entry<String, Object> entry : attachments.entrySet()) {
            if ("content-type".equalsIgnoreCase(entry.getKey())
                    && (!(entry.getValue() instanceof String) || !equals(parse((String) entry.getValue())))) {
                throw new IllegalArgumentException("Content-Type attachment conflicts with tri.content-type");
            }
        }
    }

    private static Set<TripleContentType> restrict(Set<TripleContentType> result, String input) {
        if (input == null) return result;
        Set<TripleContentType> types = new LinkedHashSet<>();
        for (String part : input.split(",", -1)) {
            TripleContentType type = parse(part);
            if (type == null) throw new IllegalArgumentException("Unsupported Triple provider content type");
            types.add(type);
        }
        if (result != null) types.retainAll(result);
        if (types.isEmpty()) throw new IllegalArgumentException("No common Triple content type");
        return types;
    }

    public static Set<TripleContentType> allowed(URL url, String method) {
        Set<TripleContentType> types = restrict(null, url.getParameter(PROTOCOL));
        types = restrict(types, url.getParameter(PROVIDER));
        types = restrict(types, url.getParameter(ACCEPTED_TYPES));
        return restrict(types, methodOption(url, method, ACCEPTED_TYPES));
    }

    public static boolean unaryMessage(MethodDescriptor method) {
        if (method == null || method.getRpcType() != MethodDescriptor.RpcType.UNARY) return false;
        Class<?>[] inputs = method.getParameterClasses();
        Type[] results = method.getReturnTypes();
        return inputs != null
                && inputs.length == 1
                && results != null
                && results.length > 0
                && results[0] instanceof Class
                && Message.class.isAssignableFrom(inputs[0])
                && Message.class.isAssignableFrom((Class<?>) results[0]);
    }

    public static Map<String, String> capabilities(URL url, ServiceDescriptor service, boolean restEnabled) {
        Map<String, Set<TripleContentType>> methods = new TreeMap<>();
        boolean enabled = false;
        Set<TripleContentType> defaults = allowed(url, null);
        if (service == null) return Collections.emptyMap();
        for (MethodDescriptor method : service.getAllMethods()) {
            String name = method.getJavaMethodName();
            Set<TripleContentType> types = restrict(defaults, methodOption(url, name, ACCEPTED_TYPES));
            enabled |= types != null;
            types = new LinkedHashSet<>(types == null ? Collections.singleton(PROTO) : types);
            boolean unary = method.getRpcType() == MethodDescriptor.RpcType.UNARY;
            if (!restEnabled || !unary) types.removeIf(TripleContentType::isHttp);
            if (!unary || unaryMessage(method)) types.removeIf(TripleContentType::isWrapper);
            if (!unaryMessage(method)) types.removeIf(type -> type == HTTP_PROTO || type.isCustom());
            if (types.contains(WRAPPER) || types.contains(HESSIAN2))
                ReflectionPackableMethod.explicitWrapper(method, url);
            if (types.contains(JSON)
                    && unary
                    && !unaryMessage(method)
                    && service.getMethods(name).size() > 1) {
                types.remove(JSON);
            }
            if (types.contains(JSON) || (types.contains(HTTP_JSON) && unaryMessage(method))) {
                JavaJsonPackableMethod.create(method, url.getOrDefaultFrameworkModel());
            }
            // An overloaded wire name may advertise only formats common to all signatures.
            Set<TripleContentType> previous = methods.put(method.getMethodName(), types);
            if (previous != null) types.retainAll(previous);
            if (types.isEmpty()) throw new IllegalArgumentException("No compatible Triple content type for " + name);
        }
        if (!enabled || methods.isEmpty()) return Collections.emptyMap();
        Map<String, String> params = new HashMap<>();
        Set<TripleContentType> union = new LinkedHashSet<>();
        methods.values().forEach(union::addAll);
        for (TripleContentType type : union) {
            if (type.isCustom()) type.codec(url);
        }
        advertise(params, "", union);
        String httpPort = url.getParameter("tri.http1.port");
        if (httpPort != null && params.containsKey(ACCEPTED_TYPES + ".h1")) {
            if (!httpPort.matches("[1-9][0-9]{0,4}") || Integer.parseInt(httpPort) > 65535) {
                throw new IllegalArgumentException("Invalid advertised Triple HTTP/1.1 port");
            }
            params.put("tri.http1.port", httpPort);
        }
        methods.forEach((method, types) -> {
            if (!types.equals(union)) advertise(params, method + ".", types);
        });
        return Collections.unmodifiableMap(params);
    }

    private static void advertise(Map<String, String> params, String prefix, Set<TripleContentType> types) {
        Set<String> h2 = new TreeSet<>();
        Set<String> h1 = new TreeSet<>();
        for (TripleContentType type : types) {
            h2.add(type.mediaType.getName());
            if (type.isHttp()) h1.add(type.mediaType.getName());
        }
        params.put(prefix + ACCEPTED_TYPES, String.join(",", h2));
        params.put(prefix + ACCEPTED_TYPES + ".h2", String.join(",", h2));
        if (!h1.isEmpty()) params.put(prefix + ACCEPTED_TYPES + ".h1", String.join(",", h1));
        if (types.contains(WRAPPER) || types.contains(HESSIAN2)) params.put(prefix + "tri.serializations", "hessian2");
    }

    public static TripleContentType inbound(URL url, String method, String value) {
        Set<TripleContentType> types = allowed(url, method);
        // Older peers can mark binary gRPC messages as JSON.
        TripleContentType type = parseGrpc(value);
        if (types == null && !isWrapper(type)) return PROTO;
        if (type == null || types == null || !types.contains(type)) throw new UnsupportedMediaTypeException(value);
        return type;
    }
}

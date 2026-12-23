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
package org.apache.dubbo.xds.security;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.protobuf.ByteString;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Duration;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.DataSource;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.core.v3.HttpUri;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.route.v3.RouteMatch;

/**
 * Private wire subset verified against controlplane api-1.0.45's real descriptors.
 * grpc-xds 1.81 does not ship JwtAuthentication. This is not a replacement public proto.
 * No unknown-field skipping or protobuf singular-message/oneof merging is allowed.
 */
final class JwtWireSchema {
    private static final int STRING = 1;
    private static final int BOOL = 2;
    private static final int UINT32 = 3;
    private static final int INT64 = 4;
    private static final int INT32 = 5;
    private static final int BYTES = 6;
    private static final int MESSAGE = 7;
    private static final int MAX_WIRE_DEPTH = 40; // 16 requirement levels, each with a list envelope
    private static final int MAX_FIELDS = 16384;

    private static final Schema EMPTY = new Schema();
    private static final Schema DURATION = subset(Duration.getDescriptor(), "seconds", "nanos");
    private static final Schema URI = subset(HttpUri.getDescriptor(), "uri", "cluster", "timeout");
    private static final Schema DATA = subset(DataSource.getDescriptor(), "inline_bytes", "inline_string");
    private static final Schema MATCH = subset(RouteMatch.getDescriptor(), "prefix", "case_sensitive");
    private static final Schema HEADER = new Schema(s(1), s(2));
    private static final Schema NORMALIZE = new Schema(repeated(s(1), 32));
    private static final Schema REMOTE = new Schema(m(1, URI), m(2, DURATION));
    private static final Schema PROVIDER = new Schema(
            s(1),
            repeated(s(2), 64),
            oneof(m(3, REMOTE)),
            oneof(m(4, DATA)),
            new Field(5, BOOL),
            repeated(m(6, HEADER), 16),
            s(9),
            new Field(10, UINT32),
            m(18, NORMALIZE));
    private static final Schema PROVIDER_AUDIENCES = new Schema(s(1), repeated(s(2), 64));
    private static final Schema REQUIREMENT = new Schema();
    private static final Schema REQUIREMENTS = new Schema(repeated(m(1, REQUIREMENT), 128));

    static {
        REQUIREMENT.add(oneof(s(1)));
        REQUIREMENT.add(oneof(m(2, PROVIDER_AUDIENCES)));
        REQUIREMENT.add(oneof(m(3, REQUIREMENTS)));
        REQUIREMENT.add(oneof(m(4, REQUIREMENTS)));
        REQUIREMENT.add(oneof(m(6, EMPTY)));
    }

    private static final Schema RULE = new Schema(m(1, MATCH), oneof(m(2, REQUIREMENT)), oneof(s(3)));
    private static final Schema ROOT = new Schema(
            repeated(m(1, new Schema(s(1), m(2, PROVIDER))), 64),
            repeated(m(2, RULE), 128),
            repeated(m(5, new Schema(s(1), m(2, REQUIREMENT))), 128));

    private JwtWireSchema() {}

    static Node decode(byte[] bytes) {
        if (bytes == null || bytes.length > JwtPolicy.MAX_CONFIG_BYTES) {
            throw invalid();
        }
        try {
            CodedInputStream input = CodedInputStream.newInstance(bytes);
            return read(input, ROOT, 0, 0, new int[1]);
        } catch (IOException | RuntimeException error) {
            // Never retain a protobuf exception, URI, JWKS, payload or raw config in the NACK.
            throw invalid();
        }
    }

    static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid or unsupported JWT policy");
    }

    private static Node read(CodedInputStream input, Schema schema, int depth, int requirementDepth, int[] fields)
            throws IOException {
        if (schema == REQUIREMENT) {
            requirementDepth++;
        }
        if (depth > MAX_WIRE_DEPTH || requirementDepth > JwtPolicy.MAX_REQUIREMENT_DEPTH) {
            throw invalid();
        }
        Node node = new Node();
        Set<Integer> oneofs = new HashSet<>();
        while (!input.isAtEnd()) {
            long rawTag = varint(input);
            if (rawTag <= 0 || rawTag > 0xffffffffL) {
                throw invalid();
            }
            int tag = (int) rawTag;
            Field field = schema.fields.get(tag >>> 3);
            if (field == null || ++fields[0] > MAX_FIELDS) {
                throw invalid();
            }
            int wire = field.type == BOOL || field.type == UINT32 || field.type == INT64 || field.type == INT32 ? 0 : 2;
            if ((tag & 7) != wire || (!field.repeated && node.has(field.number))) {
                throw invalid();
            }
            if (field.oneof != 0 && !oneofs.add(field.oneof)) {
                throw invalid();
            }
            List<Object> values = node.fields.computeIfAbsent(field.number, key -> new ArrayList<>());
            if (values.size() >= field.limit) {
                throw invalid();
            }
            Object value;
            if (wire == 0) {
                long number = varint(input);
                if ((field.type == BOOL && number != 0 && number != 1)
                        || (field.type == UINT32 && (number < 0 || number > 0xffffffffL))
                        || (field.type == INT32 && (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE))) {
                    throw invalid();
                }
                value = number;
            } else {
                long rawLength = varint(input);
                int limit = field.type == MESSAGE ? JwtPolicy.MAX_CONFIG_BYTES : field.limitBytes;
                if (rawLength < 0 || rawLength > limit) {
                    throw invalid();
                }
                int length = (int) rawLength;
                int previous = input.pushLimit(length);
                if (field.type == MESSAGE) {
                    value = read(input, field.message, depth + 1, requirementDepth, fields);
                } else if (field.type == STRING) {
                    ByteString text = ByteString.copyFrom(input.readRawBytes(length));
                    if (!text.isValidUtf8()) {
                        throw invalid();
                    }
                    value = text.toStringUtf8();
                } else {
                    value = input.readRawBytes(length);
                }
                if (input.getBytesUntilLimit() != 0) {
                    throw invalid();
                }
                input.popLimit(previous);
            }
            values.add(value);
        }
        return node;
    }

    private static long varint(CodedInputStream input) throws IOException {
        long value = 0;
        for (int i = 0; i < 10; i++) {
            int next = input.readRawByte() & 0xff;
            if (i == 9 && next != 1) {
                throw invalid();
            }
            value |= (long) (next & 0x7f) << (7 * i);
            if ((next & 0x80) == 0) {
                if (i != 0 && next == 0) {
                    throw invalid();
                }
                return value;
            }
        }
        throw invalid();
    }

    private static Schema subset(Descriptor descriptor, String... names) {
        Schema schema = new Schema();
        for (String name : names) {
            FieldDescriptor source = descriptor.findFieldByName(name);
            int type;
            switch (source.getType()) {
                case STRING:
                    type = STRING;
                    break;
                case BYTES:
                    type = BYTES;
                    break;
                case BOOL:
                    type = BOOL;
                    break;
                case INT64:
                    type = INT64;
                    break;
                case INT32:
                    type = INT32;
                    break;
                case MESSAGE:
                    type = MESSAGE;
                    break;
                default:
                    throw new IllegalStateException("Unsupported JWT adapter descriptor");
            }
            Field field = new Field(source.getNumber(), type);
            if (type == MESSAGE) {
                if (source.getMessageType().getFullName().equals("google.protobuf.Duration")) {
                    field.message = DURATION;
                } else {
                    field.message = subset(source.getMessageType(), "value");
                }
            }
            if (descriptor == DataSource.getDescriptor()) {
                field.limitBytes = JwtPolicy.MAX_JWKS_BYTES;
            }
            if (source.getContainingOneof() != null) {
                field.oneof = source.getContainingOneof().getIndex() + 1;
            }
            schema.add(field);
        }
        return schema;
    }

    private static Field s(int number) {
        return new Field(number, STRING);
    }

    private static Field m(int number, Schema schema) {
        Field field = new Field(number, MESSAGE);
        field.message = schema;
        return field;
    }

    private static Field oneof(Field field) {
        field.oneof = 1;
        return field;
    }

    private static Field repeated(Field field, int limit) {
        field.repeated = true;
        field.limit = limit;
        return field;
    }

    private static final class Field {
        final int number;
        final int type;
        Schema message;
        boolean repeated;
        int oneof;
        int limit = 1;
        int limitBytes = 8192;

        Field(int number, int type) {
            this.number = number;
            this.type = type;
        }
    }

    private static final class Schema {
        final Map<Integer, Field> fields = new HashMap<>();

        Schema(Field... fields) {
            for (Field field : fields) {
                add(field);
            }
        }

        void add(Field field) {
            fields.put(field.number, field);
        }
    }

    static final class Node {
        final Map<Integer, List<Object>> fields = new HashMap<>();

        boolean has(int field) {
            return fields.containsKey(field);
        }

        Object first(int field, Object fallback) {
            return has(field) ? fields.get(field).get(0) : fallback;
        }

        String string(int field) {
            return (String) first(field, "");
        }

        long number(int field) {
            return (Long) first(field, 0L);
        }

        Node node(int field) {
            return (Node) first(field, new Node());
        }

        List<Object> values(int field) {
            return fields.getOrDefault(field, java.util.Collections.emptyList());
        }
    }
}

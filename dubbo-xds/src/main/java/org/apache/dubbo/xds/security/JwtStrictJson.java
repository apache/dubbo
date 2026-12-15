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

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** JWT-only JSON reader: no duplicate members, replacement UTF-8, or unbounded recursion/numbers. */
final class JwtStrictJson {
    static final int MAX_DEPTH = 16;
    static final int MAX_NODES = 4096;
    static final int MAX_STRING_CHARS = 8192;
    private static final int MAX_NUMBER_CHARS = 64;
    private final String text;
    private int position;
    private int nodes;

    private JwtStrictJson(String text) {
        this.text = text;
    }

    static Map<String, Object> object(byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            JwtStrictJson parser = new JwtStrictJson(text);
            Object value = parser.value(0);
            parser.whitespace();
            if (parser.position != text.length() || !(value instanceof Map)) {
                throw JwtVerifier.invalid();
            }
            return object(value);
        } catch (CharacterCodingException error) {
            throw JwtVerifier.invalid();
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) {
        if (!(value instanceof Map)) {
            throw JwtVerifier.invalid();
        }
        return (Map<String, Object>) value;
    }

    private Object value(int depth) {
        node();
        whitespace();
        if (position == text.length()) {
            throw JwtVerifier.invalid();
        }
        char next = text.charAt(position);
        if (next == '{' || next == '[') {
            if (depth >= MAX_DEPTH) {
                throw JwtVerifier.invalid();
            }
            position++;
            return next == '{' ? members(depth + 1) : elements(depth + 1);
        }
        if (next == '"') {
            return string();
        }
        if (next == 't') {
            literal("true");
            return Boolean.TRUE;
        }
        if (next == 'f') {
            literal("false");
            return Boolean.FALSE;
        }
        if (next == 'n') {
            literal("null");
            return null;
        }
        return number();
    }

    private Map<String, Object> members(int depth) {
        Map<String, Object> result = new LinkedHashMap<>();
        whitespace();
        if (take('}')) {
            return result;
        }
        do {
            whitespace();
            node(); // Member names also consume the shared node budget.
            String name = string();
            if (result.containsKey(name)) {
                throw JwtVerifier.invalid();
            }
            whitespace();
            expect(':');
            result.put(name, value(depth));
            whitespace();
            if (take('}')) {
                return result;
            }
            expect(',');
        } while (true);
    }

    private List<Object> elements(int depth) {
        List<Object> result = new ArrayList<>();
        whitespace();
        if (take(']')) {
            return result;
        }
        do {
            result.add(value(depth));
            whitespace();
            if (take(']')) {
                return result;
            }
            expect(',');
        } while (true);
    }

    private String string() {
        expect('"');
        StringBuilder result = new StringBuilder();
        while (position < text.length()) {
            char character = text.charAt(position++);
            if (character == '"') {
                String value = result.toString();
                // Both literal and escaped UTF-16 must represent Unicode scalar values.
                for (int i = 0; i < value.length(); i++) {
                    char current = value.charAt(i);
                    if (Character.isHighSurrogate(current)) {
                        if (++i == value.length() || !Character.isLowSurrogate(value.charAt(i))) {
                            throw JwtVerifier.invalid();
                        }
                    } else if (Character.isLowSurrogate(current)) {
                        throw JwtVerifier.invalid();
                    }
                }
                return value;
            }
            if (character < 0x20) {
                throw JwtVerifier.invalid();
            }
            if (character == '\\') {
                if (position == text.length()) {
                    throw JwtVerifier.invalid();
                }
                char escaped = text.charAt(position++);
                switch (escaped) {
                    case '"':
                    case '\\':
                    case '/':
                        character = escaped;
                        break;
                    case 'b':
                        character = '\b';
                        break;
                    case 'f':
                        character = '\f';
                        break;
                    case 'n':
                        character = '\n';
                        break;
                    case 'r':
                        character = '\r';
                        break;
                    case 't':
                        character = '\t';
                        break;
                    case 'u':
                        character = unicode();
                        break;
                    default:
                        throw JwtVerifier.invalid();
                }
            }
            if (result.length() >= MAX_STRING_CHARS) {
                throw JwtVerifier.invalid();
            }
            result.append(character);
        }
        throw JwtVerifier.invalid();
    }

    private char unicode() {
        int value = 0;
        for (int i = 0; i < 4; i++) {
            if (position == text.length()) {
                throw JwtVerifier.invalid();
            }
            char character = text.charAt(position++);
            int digit;
            if (character >= '0' && character <= '9') {
                digit = character - '0';
            } else if (character >= 'a' && character <= 'f') {
                digit = character - 'a' + 10;
            } else if (character >= 'A' && character <= 'F') {
                digit = character - 'A' + 10;
            } else {
                throw JwtVerifier.invalid();
            }
            value = (value << 4) | digit;
        }
        return (char) value;
    }

    private BigDecimal number() {
        int start = position;
        take('-');
        if (!take('0')) {
            if (position == text.length() || text.charAt(position) < '1' || text.charAt(position) > '9') {
                throw JwtVerifier.invalid();
            }
            digits();
        }
        if (take('.')) {
            requiredDigits();
        }
        if (take('e') || take('E')) {
            if (!take('+')) {
                take('-');
            }
            requiredDigits();
        }
        if (position - start > MAX_NUMBER_CHARS) {
            throw JwtVerifier.invalid();
        }
        try {
            BigDecimal number = new BigDecimal(text.substring(start, position));
            if (number.scale() < -128 || number.scale() > 128) {
                throw JwtVerifier.invalid();
            }
            return number;
        } catch (NumberFormatException error) {
            throw JwtVerifier.invalid();
        }
    }

    private void requiredDigits() {
        int start = position;
        digits();
        if (start == position) {
            throw JwtVerifier.invalid();
        }
    }

    private void digits() {
        while (position < text.length() && text.charAt(position) >= '0' && text.charAt(position) <= '9') {
            position++;
        }
    }

    private void literal(String literal) {
        if (!text.startsWith(literal, position)) {
            throw JwtVerifier.invalid();
        }
        position += literal.length();
    }

    private void whitespace() {
        while (position < text.length()) {
            char next = text.charAt(position);
            if (next != ' ' && next != '\t' && next != '\n' && next != '\r') {
                return;
            }
            position++;
        }
    }

    private boolean take(char character) {
        if (position < text.length() && text.charAt(position) == character) {
            position++;
            return true;
        }
        return false;
    }

    private void expect(char character) {
        if (!take(character)) {
            throw JwtVerifier.invalid();
        }
    }

    private void node() {
        if (++nodes > MAX_NODES) {
            throw JwtVerifier.invalid();
        }
    }
}

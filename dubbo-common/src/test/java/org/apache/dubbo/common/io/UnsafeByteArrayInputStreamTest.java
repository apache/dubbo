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
package org.apache.dubbo.common.io;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class UnsafeByteArrayInputStreamTest {
    @Test
    void testMark() {
        UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream("abc".getBytes(), 1);
        assertThat(stream.markSupported(), is(true));

        stream.mark(2);
        stream.read();
        assertThat(stream.position(), is(2));
        stream.reset();
        assertThat(stream.position(), is(1));
    }

    @Test
    void testRead() throws IOException {
        UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream("abc".getBytes());
        assertThat(stream.read(), is((int) 'a'));
        assertThat(stream.available(), is(2));

        stream.skip(1);
        assertThat(stream.available(), is(1));

        byte[] bytes = new byte[1];
        int read = stream.read(bytes);
        assertThat(read, is(1));
        assertThat(bytes, is("c".getBytes()));

        stream.reset();
        assertThat(stream.position(), is(0));
        assertThat(stream.size(), is(3));

        stream.position(1);
        assertThat(stream.read(), is((int) 'b'));
    }

    @Test
    void testWrongLength() {
        Assertions.assertThrows(IndexOutOfBoundsException.class, () -> {
            UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream("abc".getBytes());
            stream.read(new byte[1], 0, 100);
        });
    }

    @Test
    void testWrongOffset() {
        Assertions.assertThrows(IndexOutOfBoundsException.class, () -> {
            UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream("abc".getBytes());
            stream.read(new byte[1], -1, 1);
        });
    }

    @Test
    void testReadEmptyByteArray() {
        Assertions.assertThrows(NullPointerException.class, () -> {
            UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream("abc".getBytes());
            stream.read(null, 0, 1);
        });
    }

    @ParameterizedTest
    @CsvSource({"0, 0, 0", "3, 0, 0", "3, 0, 3", "3, 1, 1", "3, 3, 0"})
    void testZeroLengthReadAtEndOfStream(int size, int offset, int length) throws IOException {
        UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream(new byte[size], offset, length);
        stream.skip(length);
        byte[] bytes = {1, 2, 3};
        int position = stream.position();

        assertThat(stream.read(bytes, 0, 1), is(-1));
        assertThat(stream.read(bytes, 1, 0), is(0));
        assertThat(stream.read(bytes, bytes.length, 0), is(0));
        assertThat(stream.read(new byte[0]), is(0));
        assertThat(stream.position(), is(position));
        assertThat(stream.available(), is(0));
        assertThat(bytes, is(new byte[] {1, 2, 3}));
        assertThat(stream.read(), is(-1));
    }

    @Test
    void testZeroLengthReadDoesNotConsumeInput() {
        UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream(new byte[] {1, 2, 3});
        byte[] bytes = {4, 5, 6};

        assertThat(stream.read(bytes, bytes.length, 0), is(0));
        assertThat(stream.position(), is(0));
        assertThat(stream.available(), is(3));
        assertThat(bytes, is(new byte[] {4, 5, 6}));
        assertThat(stream.read(), is(1));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 4, Integer.MAX_VALUE})
    void testZeroLengthReadValidatesOffsetAtEndOfStream(int offset) {
        UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream(new byte[0]);

        Assertions.assertThrows(IndexOutOfBoundsException.class, () -> stream.read(new byte[3], offset, 0));
    }

    @Test
    void testZeroLengthReadValidatesBufferAtEndOfStream() {
        UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream(new byte[0]);

        Assertions.assertThrows(NullPointerException.class, () -> stream.read(null, 0, 0));
    }

    @Test
    void testSkipZero() {
        UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream("abc".getBytes());
        long skip = stream.skip(-1);

        assertThat(skip, is(0L));
        assertThat(stream.position(), is(0));
    }

    @ParameterizedTest
    @ValueSource(longs = {Long.MAX_VALUE, Long.MAX_VALUE - 1, Integer.MAX_VALUE})
    void testSkipLargeCountFromNonzeroPosition(long requested) {
        UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream(new byte[] {10, 20, 30, 40}, 1, 2);
        assertThat(stream.read(), is(20));
        stream.mark(0);
        assertThat(stream.skip(requested), is(1L));
        assertThat(stream.position(), is(3));
        assertThat(stream.available(), is(0));
        assertThat(stream.read(), is(-1));
        stream.reset();
        assertThat(stream.read(), is(30));
        assertThat(stream.read(), is(-1));
    }

    @Test
    void testLargeSkipAtEndDoesNotRewind() {
        UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream(new byte[] {10, 20, 30});
        assertThat(stream.skip(3), is(3L));
        assertThat(stream.skip(Long.MAX_VALUE), is(0L));
        assertThat(stream.position(), is(3));
        assertThat(stream.available(), is(0));
        assertThat(stream.read(), is(-1));
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, Long.MIN_VALUE})
    void testNonPositiveSkipKeepsPosition(long requested) {
        UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream(new byte[] {10, 20});
        stream.read();
        assertThat(stream.skip(requested), is(0L));
        assertThat(stream.position(), is(1));
        assertThat(stream.read(), is(20));
    }

    @Test
    void testWriteToCopiesRemainingBytesAndConsumesStream() throws IOException {
        UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream("abcde".getBytes(), 1, 3);
        stream.read();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.writeTo(out);
        assertThat(out.toString(), is("cd"));
        assertThat(stream.available(), is(0));
    }

    @Test
    void testStreamUtilsCopyUsesRemainingBytes() throws IOException {
        UnsafeByteArrayInputStream stream = new UnsafeByteArrayInputStream("abcde".getBytes(), 2);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StreamUtils.copy(stream, out);
        assertThat(out.toString(), is("cde"));
    }
}

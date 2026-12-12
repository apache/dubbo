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
package org.apache.dubbo.remoting.http12.h2;

import org.apache.dubbo.remoting.http12.HttpMetadata;
import org.apache.dubbo.remoting.http12.HttpOutputMessage;

import javax.net.ssl.SSLSession;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.SocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class Http2InputMessageFrameTest {
    @Test
    void legacyConstructorsAndImplementationsDoNotGuessAvailableLength() throws Exception {
        InputStream body = new ByteArrayInputStream(new byte[9]) {
            @Override
            public int available() {
                throw new AssertionError("available is not DATA length evidence");
            }
        };
        Http2InputMessage[] messages = {
            new Http2InputMessageFrame(body, false),
            new Http2InputMessageFrame(3, body, true),
            new Http2InputMessage() {
                @Override
                public InputStream getBody() {
                    return body;
                }

                @Override
                public String name() {
                    return "DATA";
                }

                @Override
                public long id() {
                    return 3;
                }

                @Override
                public boolean isEndStream() {
                    return false;
                }
            }
        };
        for (Http2InputMessage message : messages) {
            assertEquals(-1, message.getDataLength());
            assertEquals(-1, message.getFlowControlledBytes());
            assertSame(body, message.getBody());
        }
        body.close();
    }

    @Test
    void explicitEvidenceRemainsImmutableAfterReadingAndClosing() throws Exception {
        InputStream body = new ByteArrayInputStream(new byte[3]);
        Http2InputMessageFrame message = new Http2InputMessageFrame(7, body, true, 3, 11);
        assertEquals(7, message.id());
        assertTrue(message.isEndStream());
        assertEquals(3, body.read(new byte[3]));
        body.close();
        assertEquals(3, message.getDataLength());
        assertEquals(11, message.getFlowControlledBytes());
        Http2InputMessageFrame empty = new Http2InputMessageFrame(body, false, 0, 8);
        assertEquals(0, empty.getDataLength());
        assertEquals(8, empty.getFlowControlledBytes());
    }

    @Test
    void invalidEvidenceIsRejected() {
        InputStream body = new ByteArrayInputStream(new byte[0]);
        assertThrows(IllegalArgumentException.class, () -> new Http2InputMessageFrame(body, false, -2, 0));
        assertThrows(IllegalArgumentException.class, () -> new Http2InputMessageFrame(body, false, 0, -2));
        assertThrows(IllegalArgumentException.class, () -> new Http2InputMessageFrame(body, false, 3, 2));
    }

    @Test
    void legacyStreamExecutionFailsClosedAndDelegatePreservesFailure() {
        H2StreamChannel legacy = new LegacyStreamChannel();
        AtomicBoolean ran = new AtomicBoolean();
        assertInstanceOf(
                UnsupportedOperationException.class,
                assertThrows(ExecutionException.class, () -> legacy.execute(() -> ran.set(true))
                                .get())
                        .getCause());
        assertInstanceOf(
                UnsupportedOperationException.class,
                assertThrows(ExecutionException.class, () -> new Http2ChannelDelegate(legacy)
                                .execute(() -> ran.set(true))
                                .get())
                        .getCause());
        assertFalse(ran.get());
        assertThrows(NullPointerException.class, () -> legacy.execute(null));
    }

    /** A legacy implementation need not supply an executor. */
    private static final class LegacyStreamChannel implements H2StreamChannel {
        @Override
        public CompletableFuture<Void> writeResetFrame(long errorCode) {
            return null;
        }

        @Override
        public Http2OutputMessage newOutputMessage(boolean endStream) {
            return null;
        }

        @Override
        public void consumeBytes(int numBytes) {}

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public CompletableFuture<Void> writeHeader(HttpMetadata metadata) {
            return null;
        }

        @Override
        public CompletableFuture<Void> writeMessage(HttpOutputMessage message) {
            return null;
        }

        @Override
        public SocketAddress remoteAddress() {
            return null;
        }

        @Override
        public SocketAddress localAddress() {
            return null;
        }

        @Override
        public SSLSession sslSession() {
            return null;
        }

        @Override
        public void flush() {}
    }
}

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
package org.apache.dubbo.rpc.protocol.tri.h12.http1;

import org.apache.dubbo.remoting.http12.HttpChannel;
import org.apache.dubbo.remoting.http12.HttpMetadata;
import org.apache.dubbo.remoting.http12.HttpOutputMessage;
import org.apache.dubbo.remoting.http12.message.codec.JsonCodec;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The HTTP/1.1 server has no stream-close hook like HTTP/2, so the request resources are
 * released through the termination callback of the response observers.
 */
class Http1ServerChannelObserverTerminationTest {

    @Test
    void unaryResponseIsFullyWrittenBeforeTheRequestIsReleased() {
        RecordingChannel channel = new RecordingChannel();
        Http1UnaryServerChannelObserver observer = newUnaryObserver(channel);

        observer.onNext("ok");
        assertEquals(0, channel.releases, "the request must stay alive while the response is being written");

        observer.onCompleted();
        assertReleasedAfterResponse(channel);
    }

    @Test
    void unaryFailureAlsoReleasesTheRequest() {
        RecordingChannel channel = new RecordingChannel();
        Http1UnaryServerChannelObserver observer = newUnaryObserver(channel);

        observer.onError(new IllegalStateException("boom"));
        assertReleasedAfterResponse(channel);
    }

    @Test
    void repeatedCompletionReleasesTheRequestOnlyOnce() {
        RecordingChannel channel = new RecordingChannel();
        Http1UnaryServerChannelObserver observer = newUnaryObserver(channel);

        observer.onCompleted();
        observer.onCompleted();
        observer.onError(new IllegalStateException("late"));
        assertEquals(1, channel.releases);
    }

    @Test
    void failureWhileWritingTheResponseStillReleasesTheRequest() {
        RecordingChannel channel = new RecordingChannel();
        channel.bodyFailure = new IllegalStateException("body write failed");
        Http1UnaryServerChannelObserver observer = newUnaryObserver(channel);

        // onNext turns the encoding failure into an error response and completes the exchange.
        observer.onNext("ok");
        assertEquals(1, channel.releases);

        observer.onCompleted();
        assertEquals(1, channel.releases);
    }

    @Test
    void observerWithoutCallbackKeepsThePreviousBehaviour() {
        RecordingChannel channel = new RecordingChannel();
        Http1UnaryServerChannelObserver observer = new Http1UnaryServerChannelObserver(channel);
        observer.setResponseEncoder(JsonCodec.INSTANCE);

        observer.onNext("ok");
        observer.onCompleted();
        assertEquals(0, channel.releases);
        assertEquals(Arrays.asList("header", "write", "write"), channel.events);
    }

    @Test
    void sseCompletionReleasesTheRequestAfterTheHeader() {
        RecordingChannel channel = new RecordingChannel();
        Http1SseServerChannelObserver observer = new Http1SseServerChannelObserver(channel, channel::release);
        observer.setResponseEncoder(JsonCodec.INSTANCE);

        observer.onCompleted();
        assertReleasedAfterResponse(channel);
    }

    @Test
    void sseFailureReleasesTheRequest() {
        RecordingChannel channel = new RecordingChannel();
        Http1SseServerChannelObserver observer = new Http1SseServerChannelObserver(channel, channel::release);
        observer.setResponseEncoder(JsonCodec.INSTANCE);

        observer.onError(new IllegalStateException("boom"));
        assertReleasedAfterResponse(channel);
    }

    private static Http1UnaryServerChannelObserver newUnaryObserver(RecordingChannel channel) {
        Http1UnaryServerChannelObserver observer =
                new Http1UnaryServerChannelObserver(channel, channel::release);
        observer.setResponseEncoder(JsonCodec.INSTANCE);
        return observer;
    }

    private static void assertReleasedAfterResponse(RecordingChannel channel) {
        assertEquals(1, channel.releases);
        List<String> events = channel.events;
        int release = events.indexOf("release");
        assertTrue(release >= 0, "events: " + events);
        assertEquals(release, events.size() - 1, "nothing should be written after the request is released: " + events);
        assertTrue(events.indexOf("header") < release && events.indexOf("header") >= 0, "events: " + events);
        int lastWrite = events.lastIndexOf("write");
        assertTrue(lastWrite >= 0 && lastWrite < release, "events: " + events);
    }

    private static final class RecordingChannel implements HttpChannel {
        private final List<String> events = new ArrayList<>();
        private int releases;
        private RuntimeException bodyFailure;

        private void release() {
            releases++;
            events.add("release");
        }

        @Override
        public CompletableFuture<Void> writeHeader(HttpMetadata httpMetadata) {
            events.add("header");
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> writeMessage(HttpOutputMessage httpOutputMessage) {
            events.add("write");
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public HttpOutputMessage newOutputMessage() {
            // The unary observer only accepts ByteArrayOutputStream bodies when it computes the content length.
            ByteArrayOutputStream body = new ByteArrayOutputStream() {
                @Override
                public void write(int b) {
                    failIfRequested();
                    super.write(b);
                }

                @Override
                public void write(byte[] bytes, int off, int len) {
                    failIfRequested();
                    super.write(bytes, off, len);
                }
            };
            return new HttpOutputMessage() {
                @Override
                public OutputStream getBody() {
                    return body;
                }

                @Override
                public int messageSize() {
                    return body.size();
                }
            };
        }

        private void failIfRequested() {
            if (bodyFailure != null) {
                throw bodyFailure;
            }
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
        public void flush() {}
    }
}

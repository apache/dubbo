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
package org.apache.dubbo.rpc.protocol.tri.stream;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.io.StreamUtils;
import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;
import org.apache.dubbo.rpc.protocol.tri.compressor.Gzip;
import org.apache.dubbo.rpc.protocol.tri.compressor.Identity;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import com.sun.net.httpserver.HttpServer;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The HTTP/1.1 client builds its body with the same framer as the HTTP/2 client. The server sees the bytes and
 * the Content-Length that a real peer would, so a wrong length or an unwanted compression header fails here.
 */
class Http1TripleClientTest {

    private static final byte[] PAYLOAD =
            "hello http1 body hello http1 body hello http1 body".getBytes(StandardCharsets.UTF_8);

    private HttpServer server;
    private Http1TripleClient client;
    private final CountDownLatch received = new CountDownLatch(1);
    private final AtomicReference<byte[]> body = new AtomicReference<>();
    private final AtomicReference<String> contentLength = new AtomicReference<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            body.set(StreamUtils.readBytes(exchange.getRequestBody()));
            contentLength.set(exchange.getRequestHeaders().getFirst("Content-Length"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            received.countDown();
        });
        server.start();
        client = new Http1TripleClient(
                URL.valueOf("tri://127.0.0.1:" + server.getAddress().getPort() + "/svc"), false);
    }

    @AfterEach
    void stop() {
        client.close();
        server.stop(0);
    }

    private void send(byte[] message, Compressor compressor) throws Exception {
        ClientStream stream = client.open(new MockClientStreamListener(), Runnable::run);
        stream.sendHeader(new DefaultHttp2Headers()
                .method("POST")
                .path("/svc/method")
                .authority("127.0.0.1:" + server.getAddress().getPort()));
        stream.sendMessage(MessageFramer.frameHttpBody(stream.allocator(), MessagePayloads.bytes(message), compressor)
                .buf());
        stream.halfClose();
        assertTrue(received.await(10, TimeUnit.SECONDS), "the server received no request");
    }

    @Test
    void identityBodyIsSentAsIs() throws Exception {
        send(PAYLOAD, Identity.IDENTITY);
        assertArrayEquals(PAYLOAD, body.get());
        assertEquals(String.valueOf(PAYLOAD.length), contentLength.get());
    }

    @Test
    void compressedBodyCarriesItsCompressedLength() throws Exception {
        send(PAYLOAD, new Gzip());
        byte[] wire = body.get();
        assertEquals(String.valueOf(wire.length), contentLength.get());
        assertArrayEquals(PAYLOAD, StreamUtils.readBytes(new GZIPInputStream(new ByteArrayInputStream(wire))));
    }

    @Test
    void emptyBodyStaysEmptyWhenCompressed() throws Exception {
        send(new byte[0], new Gzip());
        assertEquals(0, body.get().length);
        assertEquals("0", contentLength.get());
    }
}

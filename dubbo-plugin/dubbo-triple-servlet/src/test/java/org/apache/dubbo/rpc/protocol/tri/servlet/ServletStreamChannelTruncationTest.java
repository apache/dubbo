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
package org.apache.dubbo.rpc.protocol.tri.servlet;

import org.apache.dubbo.remoting.http12.HttpHeaderNames;
import org.apache.dubbo.remoting.http12.HttpHeaders;
import org.apache.dubbo.remoting.http12.HttpMetadata;
import org.apache.dubbo.remoting.http12.h2.Http2OutputMessageFrame;
import org.apache.dubbo.remoting.http12.message.DefaultHttpHeaders;

import javax.servlet.AsyncContext;
import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for apache/dubbo#16651: Triple servlet responses must not be
 * truncated when the container output is temporarily not ready.
 *
 * <p>Drives the real {@link ServletStreamChannel} against a container boundary that
 * implements the non-blocking contract Tomcat 10.1 follows (confirmed by the
 * IllegalStateException stack frames reported in the issue): {@code write} buffers
 * everything while {@code isReady()} is true and the container drains 8192-byte
 * chunks; leftover bytes keep the stream not-ready; {@code flush()} calls
 * {@code checkNonBlockingWrite()} which throws {@link IllegalStateException} when
 * {@code isReady()} returns false.
 *
 * <p>The servlet container boundary is simulated; the write path under test is the
 * real class from this module.
 */
class ServletStreamChannelTruncationTest {

    private static final int BODY_SIZE = 23820; // matches the issue's ZIP size
    private static final int CHUNK = 8192; // Tomcat OutputBuffer default

    @Test
    void tailIsResumedAndCompletedAfterContainerBecomesWritableAgain() throws Exception {
        FakeOut out = new FakeOut(false);
        Container container = new Container(out);
        ServletStreamChannel channel =
                new ServletStreamChannel(container.request, container.response, container.context);

        channel.onWritePossible();
        channel.writeHeader(headerWithContentLength(BODY_SIZE));
        channel.writeMessage(bodyMessage(BODY_SIZE, true));

        // Full buffer drained to the socket, the tail is still pending: nothing may be
        // completed or flushed while the container is not ready (the old code flushed
        // here, hit IllegalStateException and completed a truncated response).
        Assertions.assertEquals(BODY_SIZE - (BODY_SIZE % CHUNK), out.delivered);
        Assertions.assertFalse(container.completed, "complete() must be deferred while not ready");
        Assertions.assertFalse(channel.isReady(), "channel must report not-ready while stalled");

        // Container drains the socket and fires onWritePossible; the pending tail must
        // be flushed and the response completed only then.
        out.drainSocket();
        channel.onWritePossible();

        Assertions.assertEquals(BODY_SIZE, out.delivered, "the lost tail must be resumed");
        Assertions.assertTrue(container.completed, "complete() must run after the tail is flushed");
    }

    @Test
    void completeIsNeverCalledWhileTheContainerStaysNotReady() throws Exception {
        FakeOut out = new FakeOut(false);
        Container container = new Container(out);
        ServletStreamChannel channel =
                new ServletStreamChannel(container.request, container.response, container.context);

        channel.onWritePossible();
        channel.writeHeader(headerWithContentLength(BODY_SIZE));
        channel.writeMessage(bodyMessage(BODY_SIZE, true));

        // No drain, no further callback: committing the response here is exactly the
        // truncation reported in the issue.
        Assertions.assertFalse(container.completed);
        Assertions.assertTrue(out.delivered < BODY_SIZE);
    }

    @Test
    void writesBeforeTheFirstOnWritePossibleAreNotLostOrReordered() throws Exception {
        FakeOut out = new FakeOut(false);
        Container container = new Container(out);
        ServletStreamChannel channel =
                new ServletStreamChannel(container.request, container.response, container.context);

        // No initial onWritePossible callback yet; the header goes out, the body stalls
        // at the container buffer and must be resumed, not lost or reordered.
        channel.writeHeader(headerWithContentLength(BODY_SIZE));
        channel.writeMessage(bodyMessage(BODY_SIZE, true));

        Assertions.assertEquals(BODY_SIZE, container.declaredContentLength, "header must be applied");
        Assertions.assertFalse(container.completed, "complete() must be deferred while not ready");

        out.drainSocket();
        channel.onWritePossible();

        Assertions.assertEquals(BODY_SIZE, out.delivered);
        Assertions.assertTrue(container.completed);
    }

    @Test
    void fullBodyIsDeliveredWhenStreamNeverGoesNotReady() throws Exception {
        // Control experiment: same code path, container that never saturates.
        FakeOut out = new FakeOut(true);
        Container container = new Container(out);
        ServletStreamChannel channel =
                new ServletStreamChannel(container.request, container.response, container.context);

        channel.onWritePossible();
        channel.writeHeader(headerWithContentLength(BODY_SIZE));
        channel.writeMessage(bodyMessage(BODY_SIZE, true));

        Assertions.assertEquals(BODY_SIZE, out.delivered, "no truncation without backpressure");
        Assertions.assertTrue(container.completed);
    }

    private static HttpMetadata headerWithContentLength(int length) {
        HttpHeaders headers = new DefaultHttpHeaders();
        headers.set(HttpHeaderNames.CONTENT_LENGTH.getName(), String.valueOf(length));
        return new HttpMetadata() {
            @Override
            public HttpHeaders headers() {
                return headers;
            }
        };
    }

    private static Http2OutputMessageFrame bodyMessage(int size, boolean endStream) {
        byte[] body = new byte[size];
        for (int i = 0; i < size; i++) {
            body[i] = (byte) (i * 31 + 7);
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(size);
        bos.write(body, 0, size);
        return new Http2OutputMessageFrame(bos, endStream);
    }

    /** Tomcat contract: buffered writes, chunk drain, flush() throws ISE when not ready. */
    private static final class FakeOut extends ServletOutputStream {
        long delivered;
        long pending;
        final boolean infiniteSocket;

        FakeOut(boolean infiniteSocket) {
            this.infiniteSocket = infiniteSocket;
        }

        /** Simulates the gateway consuming bytes so the container becomes writable again. */
        void drainSocket() {
            delivered += pending;
            pending = 0;
        }

        boolean ready() {
            // Tomcat: the stream is ready only when the container buffer is fully drained
            return infiniteSocket || pending == 0;
        }

        private void checkNonBlockingWrite() {
            if (!ready()) {
                throw new IllegalStateException("CoyoteOutputStream.checkNonBlockingWrite: not ready");
            }
        }

        @Override
        public boolean isReady() {
            return ready();
        }

        @Override
        public void setWriteListener(WriteListener listener) {}

        @Override
        public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            checkNonBlockingWrite();
            pending += len;
            drain();
        }

        private void drain() {
            if (infiniteSocket) {
                delivered += pending;
                pending = 0;
                return;
            }
            while (pending >= CHUNK) {
                delivered += CHUNK;
                pending -= CHUNK;
            }
            // slow consumer: socket backpressure keeps the tail pending
        }

        @Override
        public void flush() {
            checkNonBlockingWrite();
            drain();
            delivered += pending;
            pending = 0;
        }
    }

    /** HttpServletRequest/Response/AsyncContext proxies backing only the methods under test. */
    private static final class Container implements InvocationHandler {
        final FakeOut out;
        final HttpServletRequest request;
        final HttpServletResponse response;
        final AsyncContext context;
        int declaredContentLength = -1;
        boolean committed;
        boolean completed;

        Container(FakeOut out) {
            this.out = out;
            request = (HttpServletRequest) proxy(HttpServletRequest.class, this);
            response = (HttpServletResponse) proxy(HttpServletResponse.class, this);
            context = (AsyncContext) proxy(AsyncContext.class, this);
        }

        private static Object proxy(Class<?> type, InvocationHandler handler) {
            return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if (name.equals("getOutputStream")) {
                return out;
            }
            if (name.equals("setContentLength") || name.equals("setContentLengthLong")) {
                declaredContentLength = ((Number) args[0]).intValue();
                return null;
            }
            if (name.equals("addHeader") || name.equals("setHeader")) {
                if ("content-length".equalsIgnoreCase((String) args[0])) {
                    declaredContentLength = Integer.parseInt((String) args[1]);
                }
                return null;
            }
            if (name.equals("setIntHeader") || name.equals("addIntHeader")) {
                if ("content-length".equalsIgnoreCase((String) args[0])) {
                    declaredContentLength = (Integer) args[1];
                }
                return null;
            }
            if (name.equals("isCommitted")) {
                return committed;
            }
            if (name.equals("sendError") || name.equals("flushBuffer")) {
                committed = true;
                return null;
            }
            if (name.equals("complete")) {
                committed = true;
                completed = true;
                return null;
            }
            if (name.equals("getRemoteAddr") || name.equals("getRemoteHost") || name.equals("getLocalAddr")) {
                return "127.0.0.1";
            }
            if (method.getReturnType() == int.class) {
                return 0;
            }
            if (method.getReturnType() == long.class) {
                return 0L;
            }
            if (method.getReturnType() == boolean.class) {
                return Boolean.FALSE;
            }
            return null;
        }
    }
}

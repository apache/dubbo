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

import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.remoting.http12.HttpConstants;
import org.apache.dubbo.remoting.http12.HttpHeaderNames;
import org.apache.dubbo.remoting.http12.HttpHeaders;
import org.apache.dubbo.remoting.http12.HttpMetadata;
import org.apache.dubbo.remoting.http12.HttpOutputMessage;
import org.apache.dubbo.remoting.http12.exception.HttpStatusException;
import org.apache.dubbo.remoting.http12.h2.H2StreamChannel;
import org.apache.dubbo.remoting.http12.h2.Http2Header;
import org.apache.dubbo.remoting.http12.h2.Http2OutputMessage;
import org.apache.dubbo.remoting.http12.h2.Http2OutputMessageFrame;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.TriRpcStatus.Code;
import org.apache.dubbo.rpc.protocol.tri.TripleHeaderEnum;

import javax.servlet.AsyncContext;
import javax.servlet.ServletOutputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.apache.dubbo.common.constants.LoggerCodeConstants.INTERNAL_ERROR;
import static org.apache.dubbo.common.logger.LoggerFactory.getErrorTypeAwareLogger;

final class ServletStreamChannel implements H2StreamChannel {

    private static final ErrorTypeAwareLogger LOGGER = getErrorTypeAwareLogger(ServletStreamChannel.class);

    private final Queue<Object> writeQueue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean writeable = new AtomicBoolean();
    private final HttpServletRequest request;
    private final HttpServletResponse response;
    private final AsyncContext context;

    // Guarded by the writeQueue monitor: set when the final message is buffered but the
    // container is not ready to drain it yet; complete() must wait for onWritePossible.
    private boolean completePending;

    private boolean isGrpc;

    ServletStreamChannel(HttpServletRequest request, HttpServletResponse response, AsyncContext context) {
        this.request = request;
        this.response = response;
        this.context = context;
    }

    public void setGrpc(boolean isGrpc) {
        this.isGrpc = isGrpc;
    }

    public void writeError(int code, Throwable throwable) {
        if (response.isCommitted() && code == Code.DEADLINE_EXCEEDED.code) {
            return;
        }
        try {
            if (isGrpc) {
                response.setTrailerFields(() -> {
                    Map<String, String> map = new HashMap<>();
                    map.put(TripleHeaderEnum.STATUS_KEY.getName(), String.valueOf(code));
                    return map;
                });
                return;
            }
            try {
                if (throwable instanceof HttpStatusException) {
                    response.setStatus(((HttpStatusException) throwable).getStatusCode());
                    response.getOutputStream().close();
                } else {
                    response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
                }
            } catch (Throwable t) {
                LOGGER.info("Failed to send response", t);
            }
        } finally {
            context.complete();
        }
    }

    public void onWritePossible() {
        if (writeable.compareAndSet(false, true)) {
            flushQueue();
        }
    }

    /**
     * Drains the queue while the container reports the stream ready. When the container
     * goes not-ready (Tomcat's non-blocking output buffer is not drained yet), the
     * remaining items stay queued and writing resumes on the next {@code onWritePossible()}
     * callback; {@code writeable} is reset so the next callback is not dropped.
     */
    private void flushQueue() {
        synchronized (writeQueue) {
            Object obj;
            while ((obj = writeQueue.peek()) != null) {
                ServletOutputStream out = outputStream();
                if (out == null || !out.isReady()) {
                    writeable.set(false);
                    return;
                }
                writeQueue.poll();
                try {
                    writeInternal(obj);
                } catch (Throwable t) {
                    abortResponse(t);
                    return;
                }
            }
            if (completePending && !finishComplete()) {
                writeable.set(false);
            }
        }
    }

    @Override
    public CompletableFuture<Void> writeResetFrame(long errorCode) {
        if (isGrpc) {
            writeError(TriRpcStatus.httpStatusToGrpcCode((int) errorCode).code, null);
            return completed();
        }

        try {
            if (errorCode == 0L) {
                response.getOutputStream().close();
                return completed();
            }
            if (response.isCommitted()) {
                return completed();
            }
            if (errorCode >= 300 && errorCode < 600) {
                response.sendError((int) errorCode);
            } else {
                response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            }
        } catch (Throwable t) {
            LOGGER.info("Failed to close response", t);
        } finally {
            context.complete();
        }

        return completed();
    }

    @Override
    public Http2OutputMessage newOutputMessage(boolean endStream) {
        return new Http2OutputMessageFrame(new ByteArrayOutputStream(256), endStream);
    }

    @Override
    public void consumeBytes(int numBytes) throws Exception {
        // No flow control for servlet
    }

    @Override
    public CompletableFuture<Void> writeHeader(HttpMetadata httpMetadata) {
        writeQueue.add(httpMetadata);
        flushQueue();
        return completed();
    }

    private void writeHeaderInternal(HttpMetadata httpMetadata) {
        boolean endStream = false;
        boolean isHttp1 = true;
        if (httpMetadata instanceof Http2Header) {
            endStream = ((Http2Header) httpMetadata).isEndStream();
            isHttp1 = false;
        }
        try {
            HttpHeaders headers = httpMetadata.headers();
            if (endStream) {
                response.setTrailerFields(() -> {
                    Map<String, String> map = new HashMap<>();
                    for (Entry<CharSequence, String> entry : headers) {
                        map.put(entry.getKey().toString(), entry.getValue());
                    }
                    return map;
                });
                return;
            }

            if (response.isCommitted()) {
                return;
            }

            for (Entry<CharSequence, String> entry : headers) {
                String key = entry.getKey().toString();
                String value = entry.getValue();
                if (HttpHeaderNames.STATUS.getName().equals(key)) {
                    response.setStatus(Integer.parseInt(value));
                    continue;
                }
                if (isHttp1
                        && HttpHeaderNames.TRANSFER_ENCODING.getName().equals(key)
                        && HttpConstants.CHUNKED.equals(value)) {
                    continue;
                }
                response.addHeader(key, value);
            }
        } catch (Throwable t) {
            LOGGER.info("Failed to write header", t);
        } finally {
            if (endStream) {
                context.complete();
            }
        }
    }

    @Override
    public CompletableFuture<Void> writeMessage(HttpOutputMessage httpOutputMessage) {
        writeQueue.add(httpOutputMessage);
        flushQueue();
        return completed();
    }

    /** Called with the writeQueue monitor held, only when the container stream is ready. */
    private void writeInternal(Object obj) {
        if (obj instanceof HttpMetadata) {
            writeHeaderInternal((HttpMetadata) obj);
            return;
        }
        HttpOutputMessage httpOutputMessage = (HttpOutputMessage) obj;
        boolean endStream = false;
        if (httpOutputMessage instanceof Http2OutputMessage) {
            endStream = ((Http2OutputMessage) httpOutputMessage).isEndStream();
        } else if (httpOutputMessage == HttpOutputMessage.EMPTY_MESSAGE) {
            endStream = true;
        }
        try {
            ByteArrayOutputStream bos = (ByteArrayOutputStream) httpOutputMessage.getBody();
            ServletOutputStream out = response.getOutputStream();
            bos.writeTo(out);
            if (!out.isReady()) {
                // The body is buffered but the container cannot drain it yet; flush and
                // complete must wait for the next onWritePossible callback.
                completePending = completePending || endStream;
                return;
            }
            out.flush();
            if (endStream) {
                if (out.isReady()) {
                    context.complete();
                } else {
                    completePending = true;
                }
            }
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to write message", t);
        }
    }

    /** Flushes the buffered tail and completes the async context once the stream is ready. */
    private boolean finishComplete() {
        ServletOutputStream out = outputStream();
        if (out == null || !out.isReady()) {
            return false;
        }
        try {
            out.flush();
            if (out.isReady()) {
                completePending = false;
                context.complete();
                return true;
            }
            return false;
        } catch (Throwable t) {
            abortResponse(t);
            return true;
        }
    }

    /** A write that cannot be completed means the response is broken: abort, never swallow. */
    private void abortResponse(Throwable t) {
        LOGGER.warn(INTERNAL_ERROR, "", "", "Failed to write message", t);
        writeQueue.clear();
        writeError(Code.INTERNAL.code, t);
    }

    private ServletOutputStream outputStream() {
        try {
            return response.getOutputStream();
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public SocketAddress remoteAddress() {
        return InetSocketAddress.createUnresolved(request.getRemoteAddr(), request.getRemotePort());
    }

    @Override
    public SocketAddress localAddress() {
        return InetSocketAddress.createUnresolved(request.getLocalAddr(), request.getLocalPort());
    }

    @Override
    public void flush() {}

    @Override
    public boolean isReady() {
        ServletOutputStream out = outputStream();
        return writeable.get() && out != null && out.isReady();
    }

    private static CompletableFuture<Void> completed() {
        return CompletableFuture.completedFuture(null);
    }
}

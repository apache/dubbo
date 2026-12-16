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
package org.apache.dubbo.rpc.protocol.tri.call;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.diagnostics.DiagnosticSpan;
import org.apache.dubbo.common.io.UnsafeByteArrayInputStream;
import org.apache.dubbo.common.io.UnsafeByteArrayOutputStream;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.remoting.api.connection.ConnectionStateProvider;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.protocol.tri.RequestMetadata;
import org.apache.dubbo.rpc.protocol.tri.TripleContentType;
import org.apache.dubbo.rpc.protocol.tri.UnaryRetryState;
import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;
import org.apache.dubbo.rpc.protocol.tri.stream.ClientStream;
import org.apache.dubbo.rpc.protocol.tri.stream.ClientStreamFactory;
import org.apache.dubbo.rpc.protocol.tri.stream.StreamUtils;
import org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue;

import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

import io.netty.handler.codec.http2.Http2Exception.StreamException;
import io.netty.util.concurrent.Future;

import static io.netty.handler.codec.http2.Http2Error.FLOW_CONTROL_ERROR;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.PROTOCOL_FAILED_RESPONSE;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.PROTOCOL_FAILED_SERIALIZE_TRIPLE;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.PROTOCOL_STREAM_LISTENER;

public class TripleClientCall implements ClientCall, ClientStream.Listener {

    private static final ErrorTypeAwareLogger LOGGER = LoggerFactory.getErrorTypeAwareLogger(TripleClientCall.class);
    private final AbstractConnectionClient connectionClient;
    private final Executor executor;
    private final FrameworkModel frameworkModel;
    private final TripleWriteQueue writeQueue;
    private volatile RequestMetadata requestMetadata;
    private Compressor pendingCompressor;
    private volatile ClientStream stream;
    private final AtomicBoolean transportCancelled = new AtomicBoolean();
    private final AtomicBoolean connectionReleased = new AtomicBoolean();
    private volatile boolean connectionRetained;
    private ClientCall.Listener listener;
    private volatile boolean canceled;
    private Throwable cancellationCause;
    private boolean readyScheduled;
    private boolean readyPending;
    private boolean headerSent;
    private boolean autoRequest = true;
    private int initialRequest = 1;
    private volatile boolean done;
    private boolean streamingResponse;
    private StreamException streamException;

    public TripleClientCall(
            AbstractConnectionClient connectionClient,
            Executor executor,
            FrameworkModel frameworkModel,
            TripleWriteQueue writeQueue) {
        this.connectionClient = connectionClient;
        this.executor = executor;
        this.frameworkModel = frameworkModel;
        this.writeQueue = writeQueue;
    }

    @Override
    public boolean isReady() {
        if (canceled) {
            return false;
        }
        if (done) {
            return false;
        }
        if (stream == null) {
            return false;
        }
        return stream.isReady();
    }

    // stream listener start
    @Override
    public void onMessage(InputStream message, int messageLength, boolean isReturnTriException) {
        if (done) {
            diagnostic(
                    "transport.lateResponse",
                    "failure",
                    "LATE_RESPONSE",
                    RpcDiagnostics.fields("messageLength", messageLength));
            LOGGER.warn(
                    PROTOCOL_STREAM_LISTENER,
                    "",
                    "",
                    "Received message from closed stream,connection=" + connectionClient + " service="
                            + requestMetadata.service + " method=" + requestMetadata.method.getMethodName());
            return;
        }
        boolean decoded = false;
        try {
            // Use the new InputStream-based parseResponse method
            Object unpacked = requestMetadata.packableMethod.parseResponse(message, isReturnTriException);
            decoded = true;
            diagnostic(
                    "codec.client.decode",
                    "success",
                    "",
                    RpcDiagnostics.fields("messageLength", messageLength, "protocol", "tri"));
            listener.onMessage(unpacked, messageLength);
        } catch (Throwable t) {
            diagnostic(
                    decoded ? "callback.failure" : "codec.client.decode",
                    "failure",
                    decoded ? "RPC_ERROR" : "SERIALIZATION",
                    RpcDiagnostics.fields(
                            "protocol", "tri", "exceptionType", t.getClass().getName()));
            TriRpcStatus status = TriRpcStatus.INTERNAL
                    .withDescription("Deserialize response failed")
                    .withCause(t);
            cancelByLocal(status.asException());
            onComplete(status, null, null, false);
            LOGGER.error(
                    PROTOCOL_FAILED_RESPONSE,
                    "",
                    "",
                    String.format(
                            "Failed to deserialize triple response, service=%s, method=%s,connection=%s",
                            requestMetadata.service, requestMetadata.service, requestMetadata.method.getMethodName()),
                    t);
        }
    }

    @Override
    public void onCancelByRemote(TriRpcStatus status) {
        if (canceled) {
            return;
        }
        canceled = true;
        if (requestMetadata.cancellationContext != null) {
            requestMetadata.cancellationContext.cancel(status.asException());
        }
        onComplete(status, null, null, false);
    }

    @Override
    public void onComplete(
            TriRpcStatus status,
            Map<String, Object> attachments,
            Map<CharSequence, String> excludeHeaders,
            boolean isReturnTriException) {
        synchronized (this) {
            if (done) {
                return;
            }
            done = true;
        }
        finishStreamResources(status.isOk() ? null : status.asException());
        diagnostic(
                "stream.complete",
                status.isOk() ? "success" : "failure",
                status.isOk()
                        ? ""
                        : status.code == TriRpcStatus.Code.CANCELLED
                                ? "CANCELLED"
                                : RpcDiagnostics.reason(status.asException()),
                RpcDiagnostics.fields("status", status.code));
        if (requestMetadata != null
                && requestMetadata.method != null
                && requestMetadata.method.getRpcType() != MethodDescriptor.RpcType.UNARY) {
            RpcDiagnostics.streamCompleted(requestMetadata.diagnosticSpan, status.isOk() ? null : status.asException());
        }
        try {
            listener.onClose(status, StreamUtils.toAttachments(attachments), isReturnTriException);
        } catch (Throwable t) {
            cancelByLocal(TriRpcStatus.INTERNAL
                    .withDescription("Close stream error")
                    .withCause(t)
                    .asException());
        }
        if (requestMetadata.cancellationContext != null) {
            requestMetadata.cancellationContext.cancel(null);
        }
    }

    /**
     * Writability and write completion can both signal readiness on the same stream.
     * Run only one application writer at a time and retain a wakeup if readiness changes
     * during a send. Never run the handler under the call lock.
     */
    @Override
    public void onReady() {
        synchronized (this) {
            if (listener == null || canceled || done) {
                return;
            }
            readyPending = true;
            if (readyScheduled) {
                return;
            }
            readyScheduled = true;
        }
        try {
            executor.execute(this::notifyReady);
        } catch (RuntimeException | Error failure) {
            synchronized (this) {
                readyScheduled = false;
            }
            throw failure;
        }
    }

    private void notifyReady() {
        for (; ; ) {
            synchronized (this) {
                if (!readyPending || canceled || done) {
                    readyScheduled = false;
                    return;
                }
                readyPending = false;
            }
            try {
                listener.onReady();
            } catch (Throwable t) {
                LOGGER.warn(PROTOCOL_STREAM_LISTENER, "", "", "Error executing listener.onReady()", t);
            }
        }
    }

    @Override
    public void onClose() {
        if (done) {
            return;
        }
        // Only reached when the stream channel dies with its connection (channelInactive).
        // Report the transport failure as UNAVAILABLE with the disconnection reason so that
        // callers and retry policies can treat it as retryable, matching gRPC semantics
        // (grpc-java NettyClientHandler#channelInactive reports
        // UNAVAILABLE "Network closed for unknown reason"). Stream-level RST_STREAM cancel
        // from the remote keeps its own cancelByRemote path with CANCELLED.
        onCancelByRemote(TriRpcStatus.UNAVAILABLE.withDescription("Connection closed"));
    }

    @Override
    public int maxResponseBodySize() {
        return requestMetadata.maxResponseBodySize;
    }

    @Override
    public TripleContentType expectedContentType() {
        return requestMetadata == null ? TripleContentType.LEGACY : requestMetadata.contentType;
    }

    @Override
    public void onStart() {
        if (streamingResponse) {
            request(initialRequest);
        } else {
            request(2);
        }
        listener.onStart(this);
    }

    @Override
    public void cancelByLocal(Throwable t) {
        synchronized (this) {
            if (canceled) {
                return;
            }
            cancellationCause = t;
            canceled = true;
        }
        Throwable diagnosticFailure = t == null ? new CancellationException("Cancelled by client") : t;
        diagnostic("transport.cancel", "failure", RpcDiagnostics.reason(diagnosticFailure), RpcDiagnostics.fields());
        if (requestMetadata != null) {
            RpcDiagnostics.streamCompleted(requestMetadata.diagnosticSpan, diagnosticFailure);
        }
        // A stream can exist before its first request header, especially for client streaming.
        // Cancellation must also close that stream and prevent a later send from reviving the call.
        cancelAllocatedStream(t);
    }

    private void cancelAllocatedStream(Throwable t) {
        ClientStream allocated = stream;
        if (allocated == null) {
            finishStreamResources(t);
            return;
        }
        if (!transportCancelled.compareAndSet(false, true)) {
            return;
        }
        try {
            if (t instanceof StreamException && ((StreamException) t).error().equals(FLOW_CONTROL_ERROR)) {
                TriRpcStatus status = TriRpcStatus.CANCELLED
                        .withCause(t)
                        .withDescription("Due flowcontrol over pendingbytes, Cancelled by client");
                allocated.cancelByLocal(status);
                streamException = (StreamException) t;
            } else {
                TriRpcStatus status = TriRpcStatus.CANCELLED.withCause(t).withDescription("Cancelled by client");
                allocated.cancelByLocal(status);
            }
            if (requestMetadata.cancellationContext != null) {
                requestMetadata.cancellationContext.cancel(t);
            }
        } finally {
            finishStreamResources(t);
        }
    }

    private void finishStreamResources(Throwable cause) {
        try {
            if (requestMetadata != null && requestMetadata.streamCancellation != null) {
                requestMetadata.streamCancellation.cancel(cause);
            }
        } finally {
            if (connectionRetained && connectionReleased.compareAndSet(false, true)) {
                connectionClient.release();
            }
        }
    }

    @Override
    public void request(int messageNumber) {
        stream.request(messageNumber);
    }

    @Override
    public void sendMessage(Object message) {
        if (canceled && null != streamException) {
            throw new IllegalStateException("Due flowcontrol over pendingbytes, Call already canceled");
        } else if (canceled) {
            throw new IllegalStateException("Call already canceled");
        }
        final Payload payload;
        try {
            payload = encode(message);
        } catch (Throwable t) {
            onEncodeFailure(t);
            return;
        }
        try {
            send(payload);
        } catch (Throwable t) {
            // onWritten was never registered, so nothing else will free the copy
            payload.close();
            onEncodeFailure(t);
        }
    }

    /** The request bytes of one send, and what to free once they are written. */
    private static final class Payload {
        final InputStream stream;
        final int size;
        /** Bytes a retry must keep, or null when there is nothing new to keep. */
        final byte[] toRemember;
        /** Reserved copy of a pre-encoded request, or null. */
        final SerializedRequest.ByteCopy copy;

        private Payload(InputStream stream, int size, byte[] toRemember, SerializedRequest.ByteCopy copy) {
            this.stream = stream;
            this.size = size;
            this.toRemember = toRemember;
            this.copy = copy;
        }

        static Payload of(byte[] bytes, byte[] toRemember, SerializedRequest.ByteCopy copy) {
            return new Payload(new UnsafeByteArrayInputStream(bytes), bytes.length, toRemember, copy);
        }

        void close() {
            if (copy != null) copy.close();
        }
    }

    private Payload encode(Object message) throws Exception {
        UnaryRetryState.Attempt retry = requestMetadata.retryAttempt;
        byte[] retained = retry == null ? null : retry.getState().getRequest();
        if (retained != null) {
            return Payload.of(retained, null, null); // a replay: already remembered
        }
        if (message instanceof SerializedRequest) {
            SerializedRequest.ByteCopy copy = ((SerializedRequest) message).copyForSend();
            return Payload.of(copy.bytes, retry == null ? null : copy.bytes, copy);
        }
        UnsafeByteArrayOutputStream packed = new UnsafeByteArrayOutputStream();
        requestMetadata.packableMethod.packRequest(message, packed);
        if (retry == null) {
            return new Payload(packed.toInputStream(), packed.size(), null, null);
        }
        byte[] bytes = packed.toByteArray(); // a retry replays the request, so it needs bytes that outlive this send
        return Payload.of(bytes, bytes, null);
    }

    private void send(Payload payload) throws Exception {
        if (requestMetadata.contentType.isHttp() && payload.size > requestMetadata.maxBodySize) {
            throw TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                    .withDescription("Triple HTTP request too large")
                    .asException();
        }
        if (!headerSent) {
            headerSent = true;
            stream.sendHeader(requestMetadata.toHeaders());
        }
        if (payload.toRemember != null) {
            requestMetadata.retryAttempt.getState().remember(payload.toRemember);
        }
        diagnostic(
                "codec.client.encode",
                "success",
                "",
                RpcDiagnostics.fields("protocol", "tri", "messageLength", payload.size));
        // The stream frames and compresses on this thread and throws if it cannot, like any other send failure here.
        stream.sendMessage(payload.stream, payload.size, requestMetadata.compressor)
                .addListener(f -> onWritten(f, payload));
    }

    private void onWritten(Future<?> written, Payload payload) {
        payload.close();
        diagnostic(
                "transport.write",
                written.isSuccess() ? "success" : "failure",
                written.isSuccess() ? "" : "NETWORK",
                RpcDiagnostics.fields());
        if (!written.isSuccess()) {
            cancelByLocal(written.cause());
        }
    }

    private void onEncodeFailure(Throwable t) {
        diagnostic(
                "codec.client.encode",
                "failure",
                "SERIALIZATION",
                RpcDiagnostics.fields(
                        "protocol", "tri", "exceptionType", t.getClass().getName()));
        LOGGER.error(
                PROTOCOL_FAILED_SERIALIZE_TRIPLE,
                "",
                "",
                String.format(
                        "Serialize triple request failed, service=%s method=%s",
                        requestMetadata.service, requestMetadata.method.getMethodName()),
                t);
        cancelByLocal(t);
        TriRpcStatus failure = TriRpcStatus.getStatus(t);
        onComplete(
                failure.code == TriRpcStatus.Code.RESOURCE_EXHAUSTED
                        ? failure
                        : TriRpcStatus.INTERNAL
                                .withDescription("Serialize request failed")
                                .withCause(t),
                null,
                null,
                false);
    }
    // stream listener end

    @Override
    public void halfClose() {
        if (!headerSent) {
            return;
        }
        if (canceled) {
            return;
        }
        stream.halfClose().addListener(f -> {
            if (!f.isSuccess()) {
                cancelByLocal(new IllegalStateException("Half close failed", f.cause()));
            }
        });
    }

    @Override
    public void setCompression(String compression) {
        Compressor selected = Compressor.getCompressor(frameworkModel, compression);
        synchronized (this) {
            pendingCompressor = selected;
            if (requestMetadata != null) requestMetadata.compressor = selected;
        }
    }

    private ClientStream createStream(RequestMetadata metadata) {
        if (metadata.http1 != null) return metadata.http1.open(this, executor);
        for (ClientStreamFactory factory : frameworkModel.getActivateExtensions(ClientStreamFactory.class)) {
            ClientStream candidate =
                    factory.createClientStream(connectionClient, frameworkModel, executor, this, writeQueue);
            if (candidate != null) return candidate;
        }
        throw new IllegalStateException("No available ClientStreamFactory");
    }

    @Override
    public void start(RequestMetadata metadata, ClientCall.Listener responseListener) {
        // Set listener BEFORE creating stream, so onReady() can access it
        synchronized (this) {
            if (pendingCompressor != null) metadata.compressor = pendingCompressor;
            this.requestMetadata = metadata;
            this.listener = responseListener;
            this.streamingResponse = responseListener.streamingResponse();
        }

        try {
            // Native xDS address withdrawal retires an Invoker, not its already dispatched calls.
            // Each call keeps the physical connection alive until its own terminal/cancel event.
            URL connectionUrl = connectionClient == null ? null : connectionClient.getUrl();
            synchronized (this) {
                if (!canceled
                        && !done
                        && connectionUrl != null
                        && Boolean.TRUE.equals(connectionUrl.getAttribute(ConnectionStateProvider.BACKOFF_ATTRIBUTE))) {
                    if (!connectionClient.retain()) {
                        throw TriRpcStatus.UNAVAILABLE
                                .withDescription("Native connection has been retired")
                                .asException();
                    }
                    connectionRetained = true;
                }
            }
            ClientStream stream = createStream(metadata);
            // Set this.stream BEFORE initStream() to avoid race condition:
            // initStream() triggers onReady callback asynchronously, which may execute
            // in another thread before this.stream is set if we set it after initStream().
            // This would cause isReady() to return false because it checks stream == null.
            this.stream = stream;
            stream.initStream();
            diagnostic("stream.open", "success", "", RpcDiagnostics.fields("protocol", "tri"));
            if (metadata.streamCancellation != null) {
                metadata.streamCancellation.addListener(ignored -> {
                    Throwable cause = metadata.streamCancellation.getCancellationCause();
                    if (cause != null && !done) {
                        cancelByLocal(cause);
                        TriRpcStatus status = TriRpcStatus.getStatus(cause);
                        TriRpcStatus terminal = status.code == TriRpcStatus.Code.UNKNOWN
                                ? TriRpcStatus.CANCELLED.withCause(cause)
                                : status;
                        executor.execute(() -> onComplete(terminal, null, null, false));
                    }
                });
            }
            if (canceled && !done) {
                cancelAllocatedStream(cancellationCause);
            }

        } catch (RuntimeException | Error error) {
            try {
                cancelByLocal(error);
            } finally {
                if (responseListener instanceof DeadlineClientCallListener)
                    ((DeadlineClientCallListener) responseListener).startFailed();
            }
            throw error;
        }
    }

    private void diagnostic(String phase, String outcome, String reason, Map<String, ?> details) {
        DiagnosticSpan.observe(
                requestMetadata == null ? null : requestMetadata.diagnosticSpan, phase, outcome, reason, details);
    }

    @Override
    public boolean isAutoRequest() {
        return autoRequest;
    }

    @Override
    public void setAutoRequestWithInitial(int initialRequest) {
        setAutoRequest(false);
        this.initialRequest = initialRequest;
    }

    @Override
    public void setAutoRequest(boolean autoRequest) {
        this.autoRequest = autoRequest;
    }
}

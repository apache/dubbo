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
import org.apache.dubbo.common.config.Configuration;
import org.apache.dubbo.common.config.ConfigurationUtils;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.stream.ClientResponseObserver;
import org.apache.dubbo.common.stream.StreamObserver;
import org.apache.dubbo.common.threadpool.ThreadlessExecutor;
import org.apache.dubbo.common.utils.ConcurrentHashMapUtils;
import org.apache.dubbo.common.utils.SystemPropertyConfigUtils;
import org.apache.dubbo.config.context.ConfigManager;
import org.apache.dubbo.config.nested.TripleConfig;
import org.apache.dubbo.remoting.Constants;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.remoting.api.connection.ConnectionStateProvider;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.CancellationContext;
import org.apache.dubbo.rpc.FutureContext;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.InvokeMode;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.TimeoutCountDown;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ConsumerModel;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.PackableMethodFactory;
import org.apache.dubbo.rpc.model.ScopeModelUtil;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.apache.dubbo.rpc.model.StubMethodDescriptor;
import org.apache.dubbo.rpc.protocol.AbstractInvoker;
import org.apache.dubbo.rpc.protocol.tri.call.ClientCall;
import org.apache.dubbo.rpc.protocol.tri.call.DeadlineClientCallListener;
import org.apache.dubbo.rpc.protocol.tri.call.ObserverToClientCallListenerAdapter;
import org.apache.dubbo.rpc.protocol.tri.call.TripleClientCall;
import org.apache.dubbo.rpc.protocol.tri.call.UnaryClientCallListener;
import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;
import org.apache.dubbo.rpc.protocol.tri.compressor.DeCompressor;
import org.apache.dubbo.rpc.protocol.tri.compressor.Identity;
import org.apache.dubbo.rpc.protocol.tri.h12.grpc.GrpcUtils;
import org.apache.dubbo.rpc.protocol.tri.h12.grpc.JavaJsonPackableMethod;
import org.apache.dubbo.rpc.protocol.tri.observer.ClientCallToObserverAdapter;
import org.apache.dubbo.rpc.protocol.tri.stream.Http1TripleClient;
import org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue;
import org.apache.dubbo.rpc.service.ServiceDescriptorInternalCache;
import org.apache.dubbo.rpc.support.RpcUtils;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.util.AsciiString;

import static org.apache.dubbo.common.constants.CommonConstants.DEFAULT_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.DUBBO_PACKABLE_METHOD_FACTORY;
import static org.apache.dubbo.common.constants.CommonConstants.GROUP_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.INTERFACE_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.TIMEOUT_KEY;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.PROTOCOL_FAILED_DESTROY_INVOKER;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.PROTOCOL_FAILED_REQUEST;
import static org.apache.dubbo.remoting.http12.message.MediaType.APPLICATION_GRPC_PROTO;
import static org.apache.dubbo.rpc.Constants.COMPRESSOR_KEY;
import static org.apache.dubbo.rpc.Constants.TOKEN_KEY;
import static org.apache.dubbo.rpc.model.MethodDescriptor.RpcType.UNARY;

/**
 * TripleInvoker
 */
public class TripleInvoker<T> extends AbstractInvoker<T> {
    /** Local-only lifecycle context for owners of streaming call resources. */
    public static final String STREAM_CANCELLATION_ATTRIBUTE = "dubbo.triple.stream-cancellation";

    private static final ErrorTypeAwareLogger LOGGER = LoggerFactory.getErrorTypeAwareLogger(TripleInvoker.class);

    private final AbstractConnectionClient connectionClient;
    private final Http1TripleClient http1;
    private final ReentrantLock destroyLock = new ReentrantLock();
    private final Set<Invoker<?>> invokers;
    private final ExecutorService streamExecutor;
    private final String acceptEncodings;
    private final TripleWriteQueue writeQueue = new TripleWriteQueue(256);

    private static final boolean setFutureWhenSync = Boolean.parseBoolean(SystemPropertyConfigUtils.getSystemProperty(
            CommonConstants.ThirdPartyProperty.SET_FUTURE_IN_SYNC_MODE, "true"));
    private final PackableMethodFactory packableMethodFactory;
    private final ConcurrentHashMap<MethodDescriptor, PackableMethod> packableMethodCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<MethodDescriptor, PackableMethod> jsonMethodCache = new ConcurrentHashMap<>();
    private static Compressor compressor;

    public TripleInvoker(
            Class<T> serviceType,
            URL url,
            String acceptEncodings,
            AbstractConnectionClient connectionClient,
            Set<Invoker<?>> invokers,
            ExecutorService streamExecutor) {
        super(
                serviceType,
                connectionClient == null ? url : url.putAttribute(ConnectionStateProvider.ATTRIBUTE, connectionClient),
                new String[] {INTERFACE_KEY, GROUP_KEY, TOKEN_KEY});
        this.invokers = invokers;
        this.connectionClient = connectionClient;
        this.http1 = connectionClient == null
                ? new Http1TripleClient(url, TripleConstants.HTTPS_SCHEME.equals(getSchemeFromUrl(url)))
                : null;
        this.acceptEncodings = acceptEncodings;
        this.streamExecutor = streamExecutor;
        this.packableMethodFactory = url.getOrDefaultFrameworkModel()
                .getExtensionLoader(PackableMethodFactory.class)
                .getExtension(ConfigurationUtils.getGlobalConfiguration(url.getApplicationModel())
                        .getString(DUBBO_PACKABLE_METHOD_FACTORY, DEFAULT_KEY));
    }

    private static AsciiString getSchemeFromUrl(URL url) {
        Boolean connectionSsl = (Boolean) url.getAttribute(CommonConstants.SSL_ENABLED_KEY);
        boolean ssl = connectionSsl != null ? connectionSsl : url.getParameter(CommonConstants.SSL_ENABLED_KEY, false);
        return ssl ? TripleConstants.HTTPS_SCHEME : TripleConstants.HTTP_SCHEME;
    }

    private static Compressor getConfiguredCompressor() {
        Compressor compressor = TripleInvoker.compressor;
        if (compressor == null) {
            ApplicationModel model = ApplicationModel.defaultModel();
            Configuration configuration = ConfigurationUtils.getGlobalConfiguration(model);
            String compressorKey = configuration.getString(COMPRESSOR_KEY, Identity.MESSAGE_ENCODING);
            compressor = Compressor.getCompressor(ScopeModelUtil.getFrameworkModel(model), compressorKey);
            TripleInvoker.compressor = compressor;
        }
        return compressor;
    }

    @Override
    protected Result doInvoke(final Invocation invocation) {
        boolean connected = http1 != null || connectionClient.isConnected();
        RpcDiagnostics.stage(
                invocation,
                "transport.connection",
                connected ? "success" : "failure",
                connected ? "" : "NETWORK",
                RpcDiagnostics.fields("connected", connected, "protocol", "tri"));
        if (!connected) {
            CompletableFuture<AppResponse> future = new CompletableFuture<>();
            RpcException exception = TriRpcStatus.UNAVAILABLE
                    .withDescription(String.format("upstream %s is unavailable", getUrl().getAddress()))
                    .asException();
            future.completeExceptionally(exception);
            return new AsyncRpcResult(future, invocation);
        }

        MethodDescriptor methodDescriptor = resolveMethodDescriptor(getUrl(), invocation);
        ExecutorService callbackExecutor =
                isSync(methodDescriptor, invocation) ? new ThreadlessExecutor() : streamExecutor;
        ClientCall call = new TripleClientCall(
                connectionClient, callbackExecutor, getUrl().getOrDefaultFrameworkModel(), writeQueue);
        if (http1 == null) RpcContext.getServiceContext().setLocalAddress(connectionClient.getLocalAddress());
        AsyncRpcResult result;
        try {
            TimeoutCountDown deadline = (TimeoutCountDown) invocation.get(TimeoutCountDown.CALL_ATTRIBUTE);
            if (deadline != null && deadline.isExpired() && !UNARY.equals(methodDescriptor.getRpcType())) {
                TriRpcStatus status =
                        TriRpcStatus.DEADLINE_EXCEEDED.withDescription("Call deadline exceeded before dispatch");
                call.cancelByLocal(status.asException());
                CancellationContext lifecycle = (CancellationContext) invocation.get(STREAM_CANCELLATION_ATTRIBUTE);
                if (lifecycle != null) {
                    lifecycle.cancel(status.asException());
                }
                Object[] arguments = invocation.getArguments();
                StreamObserver<Object> observer = (StreamObserver<Object>) arguments[arguments.length - 1];
                observer.onError(status.asException());
                Object value = methodDescriptor.getRpcType() == MethodDescriptor.RpcType.SERVER_STREAM
                        ? null
                        : new ClientCallToObserverAdapter<>(call, true);
                return new AsyncRpcResult(CompletableFuture.completedFuture(new AppResponse(value)), invocation);
            }
            switch (methodDescriptor.getRpcType()) {
                case UNARY:
                    result = invokeUnary(methodDescriptor, invocation, call, callbackExecutor);
                    break;
                case SERVER_STREAM:
                    result = invokeServerStream(methodDescriptor, invocation, call);
                    break;
                case CLIENT_STREAM:
                case BI_STREAM:
                    result = invokeBiOrClientStream(methodDescriptor, invocation, call);
                    break;
                default:
                    throw new IllegalStateException("Can not reach here");
            }
            return result;
        } catch (Throwable t) {
            final TriRpcStatus status =
                    TriRpcStatus.INTERNAL.withCause(t).withDescription("Call aborted cause client exception");
            RpcException e = status.asException();
            try {
                call.cancelByLocal(e);
            } catch (Throwable t1) {
                LOGGER.error(PROTOCOL_FAILED_REQUEST, "", "", "Cancel triple request failed", t1);
            }
            CompletableFuture<AppResponse> future = new CompletableFuture<>();
            future.completeExceptionally(e);
            return new AsyncRpcResult(future, invocation);
        }
    }

    private static boolean isSync(MethodDescriptor methodDescriptor, Invocation invocation) {
        if (!(invocation instanceof RpcInvocation)) {
            return false;
        }
        RpcInvocation rpcInvocation = (RpcInvocation) invocation;
        MethodDescriptor.RpcType rpcType = methodDescriptor.getRpcType();
        return UNARY.equals(rpcType) && InvokeMode.SYNC.equals(rpcInvocation.getInvokeMode());
    }

    AsyncRpcResult invokeServerStream(MethodDescriptor methodDescriptor, Invocation invocation, ClientCall call) {
        RequestMetadata request = createRequest(methodDescriptor, invocation, null);
        Object[] arguments = invocation.getArguments();
        final StreamObserver<Object> requestObserver;
        if (arguments.length == 2) {
            StreamObserver<Object> responseObserver = (StreamObserver<Object>) arguments[1];
            requestObserver = streamCall(call, request, responseObserver);
            requestObserver.onNext(invocation.getArguments()[0]);
        } else if (arguments.length == 1) {
            StreamObserver<Object> responseObserver = (StreamObserver<Object>) arguments[0];
            requestObserver = streamCall(call, request, responseObserver);
            requestObserver.onNext(null);
        } else {
            throw new IllegalStateException(
                    "The first parameter must be a StreamObserver when there are no parameters, or the second parameter must be a StreamObserver when there are parameters");
        }
        requestObserver.onCompleted();
        return new AsyncRpcResult(CompletableFuture.completedFuture(new AppResponse()), invocation);
    }

    AsyncRpcResult invokeBiOrClientStream(MethodDescriptor methodDescriptor, Invocation invocation, ClientCall call) {
        final AsyncRpcResult result;
        RequestMetadata request = createRequest(methodDescriptor, invocation, null);
        StreamObserver<Object> responseObserver =
                (StreamObserver<Object>) invocation.getArguments()[0];
        final StreamObserver<Object> requestObserver = streamCall(call, request, responseObserver);
        result = new AsyncRpcResult(CompletableFuture.completedFuture(new AppResponse(requestObserver)), invocation);
        return result;
    }

    /**
     * Start a streaming call
     * <p>
     * The call sequence is:
     * <pre>
     * 1. Create adapter and listener
     * 2. Call beforeStart() if observer is ClientResponseObserver or CancelableStreamObserver
     *   (allows configuring onReadyHandler before stream starts)
     * 3. Start the call (creates stream, may trigger initial onReady)
     * </pre>
     *
     * <p>The two interfaces serve different purposes:
     * <ul>
     *   <li>{@link ClientResponseObserver} - gRPC-compatible interface with just beforeStart()
     *   <li>{@link CancelableStreamObserver} - Dubbo's extended interface with cancellation and startRequest()
     * </ul>
     * An observer can implement both interfaces (e.g., ClientTripleReactorPublisher).
     */
    @SuppressWarnings("unchecked")
    StreamObserver<Object> streamCall(
            ClientCall call, RequestMetadata metadata, StreamObserver<Object> responseObserver) {
        ClientCallToObserverAdapter<Object> adapter = new ClientCallToObserverAdapter<>(call, true);

        // Create listener and associate with adapter
        ObserverToClientCallListenerAdapter listener = new ObserverToClientCallListenerAdapter(responseObserver);
        listener.setRequestAdapter(adapter);

        // Handle CancelableStreamObserver first (for cancellation context and startRequest)
        // This must be done regardless of whether it also implements ClientResponseObserver
        if (responseObserver instanceof CancelableStreamObserver) {
            CancelableStreamObserver<Object> cancelableObserver = (CancelableStreamObserver<Object>) responseObserver;
            // Set up cancellation context
            CancellationContext context = new CancellationContext();
            cancelableObserver.setCancellationContext(context);
            context.addListener(ctx -> call.cancelByLocal(new IllegalStateException("Canceled by app")));
            // Set up startRequest to be called when stream is established (onStart)
            listener.setOnStartConsumer(dummy -> cancelableObserver.startRequest());
        }

        // Now call beforeStart() - use ClientResponseObserver if available (gRPC-compatible),
        // otherwise fall back to CancelableStreamObserver.beforeStart()
        if (responseObserver instanceof ClientResponseObserver) {
            // gRPC-compatible interface - beforeStart takes ClientCallStreamObserver
            ClientResponseObserver<Object, Object> clientResponseObserver =
                    (ClientResponseObserver<Object, Object>) responseObserver;
            clientResponseObserver.beforeStart(adapter);
        } else if (responseObserver instanceof CancelableStreamObserver) {
            // Legacy Dubbo interface - beforeStart takes ClientCallToObserverAdapter
            CancelableStreamObserver<Object> cancelableObserver = (CancelableStreamObserver<Object>) responseObserver;
            cancelableObserver.beforeStart(adapter);
        }

        // A native call budget applies to the complete stream, not just its initial headers.
        if (metadata.deadline == null) {
            call.start(metadata, listener);
        } else {
            DeadlineClientCallListener timed = new DeadlineClientCallListener(call, listener);
            call.start(metadata, timed);
            timed.arm(metadata.deadline, streamExecutor);
        }

        return adapter;
    }

    AsyncRpcResult invokeUnary(
            MethodDescriptor methodDescriptor,
            Invocation invocation,
            ClientCall call,
            ExecutorService callbackExecutor) {

        String timeoutSource = RpcUtils.timeoutSource(getUrl(), invocation, RpcUtils.getMethodName(invocation));
        int timeout = RpcUtils.calculateTimeout(getUrl(), invocation, RpcUtils.getMethodName(invocation), 3000);
        RpcDiagnostics.stage(
                invocation,
                "deadline.resolve",
                timeout <= 0 ? "failure" : "success",
                timeout <= 0 ? "TIMEOUT" : "",
                RpcDiagnostics.fields("timeoutMillis", timeout, "timeoutSource", timeoutSource));
        if (timeout <= 0) {
            if (invocation.get(TimeoutCountDown.CALL_ATTRIBUTE) != null) {
                return AsyncRpcResult.newDefaultAsyncResult(
                        TriRpcStatus.DEADLINE_EXCEEDED
                                .withDescription("Call deadline exceeded before dispatch")
                                .asException(),
                        invocation);
            }
            return AsyncRpcResult.newDefaultAsyncResult(
                    new RpcException(
                            RpcException.TIMEOUT_TERMINATE,
                            "No time left for making the following call: " + invocation.getServiceName() + "."
                                    + RpcUtils.getMethodName(invocation) + ", terminate directly."),
                    invocation);
        }
        invocation.setAttachment(TIMEOUT_KEY, String.valueOf(timeout));

        final AsyncRpcResult result;
        RequestMetadata request = createRequest(methodDescriptor, invocation, timeout);
        DeadlineFuture future = DeadlineFuture.newFuture(
                getUrl().getPath(), methodDescriptor.getMethodName(), getUrl().getAddress(), timeout, callbackExecutor);

        future.setDiagnosticSpan(request.diagnosticSpan);

        final Object pureArgument;

        if (methodDescriptor instanceof StubMethodDescriptor) {
            pureArgument = invocation.getArguments()[0];
        } else {
            pureArgument = invocation.getArguments();
        }
        result = new AsyncRpcResult(future, invocation);
        if (setFutureWhenSync || ((RpcInvocation) invocation).getInvokeMode() != InvokeMode.SYNC) {
            FutureContext.getContext().setCompatibleFuture(future);
        }

        result.setExecutor(callbackExecutor);
        ClientCall.Listener callListener = new UnaryClientCallListener(future, request.retryAttempt);

        // Create adapter for unary call (streamingResponse=false)
        ClientCallToObserverAdapter<Object> requestObserver = new ClientCallToObserverAdapter<>(call, false);
        call.start(request, callListener);
        // onStart is delivered only after response headers, which may never arrive.
        future.addTimeoutListener(() -> call.cancelByLocal(TriRpcStatus.CANCELLED.asException()));
        if (future.isDone()) {
            return result;
        }
        requestObserver.onNext(pureArgument);
        requestObserver.onCompleted();
        return result;
    }

    public static MethodDescriptor resolveMethodDescriptor(URL url, Invocation invocation) {
        ConsumerModel consumerModel = (ConsumerModel)
                (invocation.getServiceModel() != null ? invocation.getServiceModel() : url.getServiceModel());
        ServiceDescriptor serviceDescriptor = consumerModel.getServiceModel();
        MethodDescriptor methodDescriptor =
                serviceDescriptor.getMethod(invocation.getMethodName(), invocation.getParameterTypes());
        if (methodDescriptor == null) {
            if (RpcUtils.isGenericCall(
                    ((RpcInvocation) invocation).getParameterTypesDesc(), invocation.getMethodName())) {
                // Only reach when server generic
                methodDescriptor = ServiceDescriptorInternalCache.genericService()
                        .getMethod(invocation.getMethodName(), invocation.getParameterTypes());
            } else if (RpcUtils.isEcho(
                    ((RpcInvocation) invocation).getParameterTypesDesc(), invocation.getMethodName())) {
                methodDescriptor = ServiceDescriptorInternalCache.echoService()
                        .getMethod(invocation.getMethodName(), invocation.getParameterTypes());
            }
        }
        return methodDescriptor;
    }

    /** The header projection used by routers shares the real Triple metadata builder. */
    public static DefaultHttp2Headers createRoutingHeaders(URL url, Invocation invocation) {
        String encodings =
                String.join(",", url.getOrDefaultFrameworkModel().getSupportedExtensions(DeCompressor.class));
        return createRequestMetadata(url, resolveMethodDescriptor(url, invocation), invocation, null, encodings)
                .toHeaders();
    }

    RequestMetadata createRequest(MethodDescriptor methodDescriptor, Invocation invocation, Integer timeout) {
        final URL url = getUrl();
        RequestMetadata meta = createRequestMetadata(url, methodDescriptor, invocation, timeout, acceptEncodings);
        meta.diagnosticSpan = invocation.getDiagnosticSpan();
        if (methodDescriptor.getRpcType() != UNARY) {
            RpcDiagnostics.streamOpened(meta.diagnosticSpan);
        }
        RpcDiagnostics.stage(
                invocation,
                "stream.prepare",
                "pending",
                "",
                RpcDiagnostics.fields(
                        "rpcType",
                        methodDescriptor.getRpcType(),
                        "protocol",
                        "tri",
                        "timeoutMillis",
                        timeout,
                        "contentType",
                        meta.contentType.mediaType().getName(),
                        "contentTypeSource",
                        TripleContentType.source(
                                url,
                                methodDescriptor.getJavaMethodName(),
                                invocation.get(TripleContentType.REQUEST_TYPE))));
        if (http1 != null && !meta.contentType.isHttp()) {
            throw new IllegalArgumentException("HTTP/1.1 requires application/json or application/proto");
        }
        meta.http1 = http1;
        if (meta.contentType.isHttp()) {
            if (!TripleContentType.unaryMessage(methodDescriptor)) {
                throw new IllegalArgumentException("Bare HTTP requires a unary Protobuf method");
            }
            TripleConfig triple = ConfigManager.getProtocolOrDefault(url).getTripleOrDefault();
            meta.maxResponseBodySize = triple.getMaxResponseBodySizeOrDefault();
            meta.maxBodySize = triple.getMaxBodySizeOrDefault();
        }
        if (meta.contentType.isCustom()) {
            meta.packableMethod = new TripleCodecMethod(meta.contentType.codec(url), methodDescriptor);
        } else if (TripleContentType.isWrapper(meta.contentType)) {
            meta.packableMethod = ReflectionPackableMethod.explicitWrapper(methodDescriptor, url);
        } else if (meta.contentType.isJson()) {
            meta.packableMethod = jsonMethodCache.computeIfAbsent(methodDescriptor, md -> {
                if (md.getRpcType() == UNARY && !TripleContentType.unaryMessage(md)) {
                    ServiceDescriptor service = (invocation.getServiceModel() == null
                                    ? url.getServiceModel()
                                    : invocation.getServiceModel())
                            .getServiceModel();
                    if (service.getMethods(md.getJavaMethodName()).size() != 1) {
                        throw new IllegalArgumentException("Java JSON requires a unique method");
                    }
                }
                return JavaJsonPackableMethod.create(md, url.getOrDefaultFrameworkModel());
            });
        } else if (methodDescriptor instanceof PackableMethod) {
            meta.packableMethod = (PackableMethod) methodDescriptor;
        } else {
            meta.packableMethod = ConcurrentHashMapUtils.computeIfAbsent(
                    packableMethodCache,
                    methodDescriptor,
                    (md) -> packableMethodFactory.create(md, url, APPLICATION_GRPC_PROTO.getName()));
        }
        return meta;
    }

    private static RequestMetadata createRequestMetadata(
            URL url,
            MethodDescriptor methodDescriptor,
            Invocation invocation,
            Integer timeout,
            String acceptEncodings) {
        final String methodName = RpcUtils.getMethodName(invocation);
        Objects.requireNonNull(methodDescriptor, "MethodDescriptor not found for " + methodName);
        final RequestMetadata meta = new RequestMetadata();
        meta.convertNoLowerHeader = TripleProtocol.CONVERT_NO_LOWER_HEADER;
        meta.ignoreDefaultVersion = TripleProtocol.IGNORE_1_0_0_VERSION;
        meta.method = methodDescriptor;
        Object selected = invocation.get(TripleContentType.REQUEST_TYPE);
        if (selected == null) selected = invocation.get("tri.selected-content-type");
        meta.contentType = TripleContentType.outbound(url, methodDescriptor.getJavaMethodName(), selected);
        meta.scheme = getSchemeFromUrl(url);
        meta.compressor = meta.contentType.isHttp() ? Identity.IDENTITY : getConfiguredCompressor();
        meta.cancellationContext = RpcContext.getCancellationContext();
        meta.streamCancellation = (CancellationContext) invocation.get(STREAM_CANCELLATION_ATTRIBUTE);
        String authority = (String) url.getAttribute("rpc.authority");
        meta.address = authority == null ? url.getAddress() : authority;
        if (authority == null && "1.1".equals(url.getParameter(TripleContentType.HTTP_VERSION))) {
            int port = url.getParameter("tri.http1.port", url.getPort());
            if (port != url.getPort()) meta.address = url.setPort(port).getAddress();
        }
        meta.service = url.getPath();
        meta.group = url.getGroup();
        meta.version = url.getVersion();
        meta.acceptEncoding = acceptEncodings;
        meta.retryAttempt = (UnaryRetryState.Attempt) invocation.get(UnaryRetryState.ATTRIBUTE);
        meta.deadline = (TimeoutCountDown) invocation.get(TimeoutCountDown.CALL_ATTRIBUTE);
        if (timeout == null && meta.deadline != null) {
            timeout =
                    (int) Math.max(0, Math.min(meta.deadline.timeRemaining(TimeUnit.MILLISECONDS), Integer.MAX_VALUE));
        }
        if (timeout != null) {
            meta.timeout = meta.contentType.isHttp()
                    ? timeout.toString()
                    : GrpcUtils.getTimeoutHeaderValue(Long.valueOf(timeout), TimeUnit.MILLISECONDS);
        }
        String application = (String) invocation.getObjectAttachmentWithoutConvert(CommonConstants.APPLICATION_KEY);
        if (application == null) {
            application = (String) invocation.getObjectAttachmentWithoutConvert(CommonConstants.REMOTE_APPLICATION_KEY);
        }
        meta.application = application;
        meta.attachments = invocation.getObjectAttachments();
        meta.contentType.validateAttachments(meta.attachments);
        return meta;
    }

    @Override
    public boolean isAvailable() {
        if (!super.isAvailable()) {
            return false;
        }
        if (http1 != null) return true;
        if (!connectionClient.isConnected()) {
            return false;
        }
        if (connectionClient.hasAttribute(Constants.CHANNEL_ATTRIBUTE_READONLY_KEY)) {
            return false;
        }
        return true;
    }

    @Override
    public void destroy() {
        // in order to avoid closing a client multiple times, a counter is used in case of connection per jvm, every
        // time when client.close() is called, counter counts down once, and when counter reaches zero, client will be
        // closed.
        if (!super.isDestroyed()) {
            // double check to avoid dup close
            destroyLock.lock();
            try {
                if (super.isDestroyed()) {
                    return;
                }
                super.destroy();
                packableMethodCache.clear();
                jsonMethodCache.clear();
                if (invokers != null) {
                    invokers.remove(this);
                }
                try {
                    if (http1 != null) http1.close();
                    else connectionClient.release();
                } catch (Throwable t) {
                    logger.warn(PROTOCOL_FAILED_DESTROY_INVOKER, "", "", t.getMessage(), t);
                }

            } finally {
                destroyLock.unlock();
            }
        }
    }
}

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
import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;
import org.apache.dubbo.common.diagnostics.DiagnosticSpan;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.remoting.http12.exception.DecodeException;
import org.apache.dubbo.remoting.http12.exception.EncodeException;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.protocol.tri.call.ClientCall;
import org.apache.dubbo.rpc.protocol.tri.call.TripleClientCall;
import org.apache.dubbo.rpc.protocol.tri.compressor.Identity;
import org.apache.dubbo.rpc.protocol.tri.h12.grpc.GrpcCompositeCodec;
import org.apache.dubbo.rpc.protocol.tri.stream.ClientStream;
import org.apache.dubbo.rpc.protocol.tri.stream.ClientStreamFactory;
import org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.netty.util.AsciiString;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class TripleDiagnosticsTest {
    private ClientStream clientStream;
    private final FrameworkModel framework = new FrameworkModel();
    private final ApplicationModel application = framework.newApplication();
    private final URL url = URL.valueOf("tri://localhost:20880/Demo").setScopeModel(application.getDefaultModule());
    private final RpcInvocation invocation = new RpcInvocation("hello", "Demo", "Demo", new Class<?>[0], new Object[0]);

    @AfterEach
    void cleanup() {
        framework.destroy();
    }

    @Test
    void providerDecodeFailureBeforeFiltersSharesIdentityWithLaterProviderCall() throws Exception {
        PackableMethod packable = mock(PackableMethod.class, withSettings().extraInterfaces(MethodDescriptor.class));
        IOException failure = new IOException("broken request codec");
        when(packable.parseRequest(any(InputStream.class))).thenThrow(failure);
        DiagnosticSpan identity = RpcDiagnostics.prepareProvider(url, invocation);
        GrpcCompositeCodec codec = new GrpcCompositeCodec(url, framework, "application/grpc+proto");
        codec.loadPackableMethod((MethodDescriptor) packable);
        codec.setDiagnosticSpan(identity);
        assertSame(
                failure,
                assertThrows(
                                DecodeException.class,
                                () -> codec.decode(new ByteArrayInputStream(new byte[0]), Object.class, null))
                        .getCause());
        Map<String, Object> event = event("codec.provider.decode");
        assertEquals("SERIALIZATION", event.get("reason"));
        assertEquals(
                identity.getId(),
                RpcDiagnostics.start(url, invocation, "provider").getId());
    }

    @Test
    void providerEncodeFailureRetainsTheOriginalCodecCause() throws Exception {
        PackableMethod packable = mock(PackableMethod.class, withSettings().extraInterfaces(MethodDescriptor.class));
        IOException failure = new IOException("broken response codec");
        doThrow(failure).when(packable).packResponse(any(), any());
        GrpcCompositeCodec codec = new GrpcCompositeCodec(url, framework, "application/grpc+proto");
        codec.loadPackableMethod((MethodDescriptor) packable);
        codec.setDiagnosticSpan(RpcDiagnostics.prepareProvider(url, invocation));
        assertSame(
                failure,
                assertThrows(
                                EncodeException.class,
                                () -> codec.encode(new ByteArrayOutputStream(), "private-response", null))
                        .getCause());
        assertEquals("SERIALIZATION", event("codec.provider.encode").get("reason"));
    }

    @Test
    void clientEncodeFailureTerminatesTheCallBeforeAnyResponseIsDecoded() throws Exception {
        PackableMethod packable = mock(PackableMethod.class);
        doThrow(new IOException("request codec")).when(packable).packRequest(any(), any());
        ClientCall.Listener listener = mock(ClientCall.Listener.class);
        TripleClientCall call = startCall(packable, listener);

        call.sendMessage("private-request");
        call.onMessage(new ByteArrayInputStream(new byte[0]), 0, false);
        call.onComplete(TriRpcStatus.OK, null, null, false);

        assertEquals("SERIALIZATION", event("codec.client.encode").get("reason"));
        assertEquals("LATE_RESPONSE", event("transport.lateResponse").get("reason"));
        verify(packable, never()).parseResponse(any(InputStream.class), anyBoolean());
        verify(listener).onClose(any(), any(), anyBoolean());
    }

    @Test
    void clientDecodeFailureTerminatesTheCallExactlyOnce() throws Exception {
        PackableMethod packable = mock(PackableMethod.class);
        when(packable.parseResponse(any(InputStream.class), anyBoolean())).thenThrow(new IOException("response codec"));
        ClientCall.Listener listener = mock(ClientCall.Listener.class);
        TripleClientCall call = startCall(packable, listener);

        call.onMessage(new ByteArrayInputStream(new byte[0]), 0, false);
        call.onComplete(TriRpcStatus.OK, null, null, false);

        assertEquals("SERIALIZATION", event("codec.client.decode").get("reason"));
        verify(listener).onClose(any(), any(), anyBoolean());
    }

    private TripleClientCall startCall(PackableMethod packable, ClientCall.Listener listener) {
        RpcDiagnostics.start(url, invocation, "consumer");
        DiagnosticSpan attempt = RpcDiagnostics.beginAttempt(url, invocation);
        FrameworkModel streamFramework = mock(FrameworkModel.class);
        ClientStreamFactory factory = mock(ClientStreamFactory.class);
        ClientStream stream = mock(ClientStream.class);
        clientStream = stream;
        when(streamFramework.getActivateExtensions(ClientStreamFactory.class))
                .thenReturn(Collections.singletonList(factory));
        when(factory.createClientStream(any(), any(), any(), any(), any())).thenReturn(stream);
        RequestMetadata metadata = new RequestMetadata();
        metadata.diagnosticSpan = attempt;
        metadata.packableMethod = packable;
        metadata.service = "Demo";
        metadata.address = "localhost:20880";
        metadata.scheme = AsciiString.of("http");
        metadata.compressor = Identity.IDENTITY;
        metadata.method = mock(MethodDescriptor.class);
        when(metadata.method.getMethodName()).thenReturn("hello");
        when(metadata.method.getRpcType()).thenReturn(MethodDescriptor.RpcType.UNARY);
        TripleClientCall call = new TripleClientCall(
                mock(AbstractConnectionClient.class), Runnable::run, streamFramework, new TripleWriteQueue(256));
        call.start(metadata, listener);
        return call;
    }

    @Test
    void deadlineTimeoutAndLateResponsePreserveTheLogicalTimeoutReason() throws Exception {
        RpcDiagnostics.Call logical = RpcDiagnostics.start(url, invocation, "consumer");
        DeadlineFuture future = DeadlineFuture.newFuture("Demo", "hello", "localhost:20880", 100, null);
        future.setDiagnosticSpan(logical);
        future.whenComplete((response, error) -> logical.complete(error != null ? error : response.getException()))
                .get(2, TimeUnit.SECONDS);
        assertEquals("TIMEOUT", event("call.complete").get("reason"));
        assertEquals("false", ((Map<?, ?>) event("transport.timeout").get("details")).get("serverExecutionObserved"));
        future.received(TriRpcStatus.OK, new AppResponse("late"));
        assertEquals("LATE_RESPONSE", event("transport.lateResponse").get("reason"));
    }

    @Test
    void deadlineCancellationIsNotMisclassifiedAsARemoteFailure() {
        RpcDiagnostics.Call logical = RpcDiagnostics.start(url, invocation, "consumer");
        DeadlineFuture future = DeadlineFuture.newFuture("Demo", "hello", "localhost:20880", 60000, null);
        future.setDiagnosticSpan(logical);
        future.whenComplete((response, error) -> logical.complete(error != null ? error : response.getException()));
        future.cancel(false);
        assertEquals("CANCELLED", event("call.complete").get("reason"));
        DiagnosticRecorder recorder = DiagnosticRecorder.get(application);
        int before = ((List<?>) recorder.snapshot("", "", 0, 64).get("events")).size();
        future.cancel(false);
        assertEquals(before, ((List<?>) recorder.snapshot("", "", 0, 64).get("events")).size());
    }

    @Test
    void clientCompressionFailureTerminatesTheCallInsteadOfLeavingItPending() throws Exception {
        PackableMethod packable = mock(PackableMethod.class);
        ClientCall.Listener listener = mock(ClientCall.Listener.class);
        TripleClientCall call = startCall(packable, listener);
        when(clientStream.sendMessage(any(), anyInt(), any()))
                .thenThrow(new UncheckedIOException(new IOException("compressor")));

        call.sendMessage("private-request");

        ArgumentCaptor<TriRpcStatus> status = ArgumentCaptor.forClass(TriRpcStatus.class);
        verify(listener).onClose(status.capture(), any(), anyBoolean());
        assertEquals(TriRpcStatus.Code.INTERNAL, status.getValue().code);
    }

    private Map<String, Object> event(String phase) {
        List<Map<String, Object>> events = (List<Map<String, Object>>)
                DiagnosticRecorder.get(application).snapshot("", "", 0, 64).get("events");
        return events.stream()
                .filter(event -> phase.equals(event.get("stage")))
                .findFirst()
                .get();
    }
}

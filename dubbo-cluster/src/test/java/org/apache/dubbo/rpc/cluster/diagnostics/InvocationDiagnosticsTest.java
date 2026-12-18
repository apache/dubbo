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
package org.apache.dubbo.rpc.cluster.diagnostics;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.diagnostics.DiagnosticMetric;
import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;
import org.apache.dubbo.common.diagnostics.DiagnosticSpan;
import org.apache.dubbo.common.utils.Holder;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.AsyncRpcResult;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.SingleRouterChain;
import org.apache.dubbo.rpc.cluster.directory.DirectoryDiagnostics;
import org.apache.dubbo.rpc.cluster.router.RouterSnapshotNode;
import org.apache.dubbo.rpc.cluster.router.RouterSnapshotSwitcher;
import org.apache.dubbo.rpc.cluster.router.state.AbstractStateRouter;
import org.apache.dubbo.rpc.cluster.router.state.BitList;
import org.apache.dubbo.rpc.cluster.support.FailoverClusterInvoker;
import org.apache.dubbo.rpc.diagnostics.DiagnosticInvoker;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InvocationDiagnosticsTest {
    private final FrameworkModel framework = new FrameworkModel();
    private final ApplicationModel application = framework.newApplication();
    private final URL url =
            URL.valueOf("dubbo://localhost:20880/Demo?retries=1").setScopeModel(application.getDefaultModule());

    @AfterEach
    void cleanup() {
        RpcContext.removeContext();
        framework.destroy();
    }

    @Test
    void retryKeepsOneLogicalCallAndSeparateAttemptIdentifiers() {
        RpcInvocation invocation = invocation();
        Invoker<Object> provider = provider(url);
        when(provider.invoke(invocation))
                .thenThrow(new RpcException(RpcException.NETWORK_EXCEPTION, "disconnect"))
                .thenReturn(AsyncRpcResult.newDefaultAsyncResult("ok", invocation));
        Result result = new FailoverClusterInvoker<>(directory(Collections.singletonList(provider))).invoke(invocation);
        assertEquals("ok", result.getValue());
        List<Map<String, Object>> events = events();
        Map<?, ?> complete = details(event(events, "call.complete"));
        assertEquals("2", complete.get("attempts"));
        assertEquals("true", complete.get("recoveredAfterRetry"));
        assertEquals("NETWORK", event(events, "attempt.complete").get("reason"));
        assertEquals(invocation.getAttachment(RpcDiagnostics.CALL_ID), complete.get("diagnosticId"));
        assertFalse(invocation.getAttachment(RpcDiagnostics.ATTEMPT_ID).equals(complete.get("diagnosticId")));
    }

    @Test
    void missingAddressRecordsEvidenceEvenWithNoPhysicalAttempt() {
        RpcInvocation invocation = invocation();
        assertThrows(RpcException.class, () -> new FailoverClusterInvoker<>(directory(Collections.emptyList()))
                .invoke(invocation));
        Map<String, Object> complete = event(events(), "call.complete");
        assertEquals("NO_ADDRESS", complete.get("reason"));
        assertEquals("0", details(complete).get("attempts"));
    }

    @Test
    void forbiddenInvocationPreservesTheExceptionAndDoesNotIncrementNoAddressFailures() {
        RpcInvocation invocation = invocation();
        RpcException failure = new RpcException(RpcException.FORBIDDEN_EXCEPTION, "policy denied");
        Invoker<Object> provider = provider(url);
        when(provider.invoke(invocation)).thenThrow(failure);
        assertSame(failure, assertThrows(RpcException.class, () -> new DiagnosticInvoker<>(provider, "consumer")
                .invoke(invocation)));
        assertEquals("FORBIDDEN", event(events(), "call.complete").get("reason"));
        assertEquals(
                0,
                DiagnosticRecorder.get(application)
                        .counter(DiagnosticMetric.CALL_NO_ADDRESS)
                        .intValue());
    }

    @Test
    void asynchronousFailureCompletesTheDiagnosticOnlyWhenTheFutureCompletes() throws Exception {
        RpcInvocation invocation = invocation();
        CompletableFuture<AppResponse> firstResponse = new CompletableFuture<>();
        CompletableFuture<AppResponse> retryResponse = new CompletableFuture<>();
        Invoker<Object> provider = provider(url);
        // retries=1: the async failure of the first attempt is retried, and each attempt
        // must return its own AsyncRpcResult, as a real protocol invoker does.
        when(provider.invoke(invocation))
                .thenAnswer(ignored -> new AsyncRpcResult(firstResponse, invocation))
                .thenAnswer(ignored -> new AsyncRpcResult(retryResponse, invocation));
        Result result = new FailoverClusterInvoker<>(directory(Collections.singletonList(provider))).invoke(invocation);
        assertTrue(events().isEmpty());
        firstResponse.completeExceptionally(new RpcException(RpcException.TIMEOUT_EXCEPTION, "wait timeout"));
        // The retry is still in flight, so the logical call has not completed yet.
        assertTrue(events().stream().noneMatch(event -> "call.complete".equals(event.get("stage"))));
        retryResponse.completeExceptionally(new RpcException(RpcException.TIMEOUT_EXCEPTION, "wait timeout"));
        assertThrows(Exception.class, () -> result.get(1, TimeUnit.SECONDS));
        assertEquals("TIMEOUT", event(events(), "call.complete").get("reason"));
        assertEquals("2", details(event(events(), "call.complete")).get("attempts"));
    }

    @Test
    void providerFailuresBeforeBusinessInvocationPreserveTheOriginalException() {
        RpcInvocation invocation = invocation();
        invocation.setAttachment(RpcDiagnostics.CALL_ID, "call-client");
        Invoker<Object> provider = provider(url);
        RpcException failure = new RpcException(RpcException.FORBIDDEN_EXCEPTION, "filter rejected request");
        when(provider.invoke(invocation)).thenThrow(failure);
        assertSame(failure, assertThrows(RpcException.class, () -> new DiagnosticInvoker<>(provider, "provider")
                .invoke(invocation)));
        assertEquals("call-client", details(event(events(), "call.complete")).get("parentCallId"));
        assertEquals("provider", details(event(events(), "call.complete")).get("side"));
    }

    @Test
    void streamInitializationDefersLogicalCompletionUntilStreamTerminates() {
        RpcInvocation invocation = invocation();
        RpcDiagnostics.Call call = RpcDiagnostics.start(url, invocation, "consumer");
        DiagnosticSpan attempt = RpcDiagnostics.beginAttempt(url, invocation);
        RpcDiagnostics.streamOpened(attempt);
        call.complete(null);
        assertTrue(events().isEmpty());
        assertEquals(
                0,
                DiagnosticRecorder.get(application)
                        .counter(DiagnosticMetric.CONSUMER_CALL_SUCCESS)
                        .longValue());
        RpcDiagnostics.streamCompleted(attempt, new RpcException(RpcException.TIMEOUT_EXCEPTION, "stream deadline"));
        assertEquals("TIMEOUT", event(events(), "call.complete").get("reason"));
        RpcDiagnostics.streamCompleted(attempt, null);
        assertEquals(
                1,
                DiagnosticRecorder.get(application)
                        .counter(DiagnosticMetric.CONSUMER_CALL_FAILURE)
                        .longValue());
    }

    @Test
    void concurrentAttemptsCopyMutableContextAndShareOnlyTheLogicalCall() {
        RpcInvocation invocation = invocation();
        RpcDiagnostics.start(url, invocation, "consumer");
        Invocation first = RpcDiagnostics.copyForAttempt(invocation);
        Invocation second = RpcDiagnostics.copyForAttempt(invocation);
        DiagnosticSpan attempt1 = RpcDiagnostics.beginAttempt(url, first);
        DiagnosticSpan attempt2 = RpcDiagnostics.beginAttempt(url, second);
        assertSame(RpcDiagnostics.call(first), RpcDiagnostics.call(second));
        assertFalse(attempt1.getId().equals(attempt2.getId()));
        assertEquals(attempt1.getId(), first.getAttachment(RpcDiagnostics.ATTEMPT_ID));
        assertEquals(attempt2.getId(), second.getAttachment(RpcDiagnostics.ATTEMPT_ID));
        assertEquals(null, invocation.getAttachment(RpcDiagnostics.ATTEMPT_ID));
        first.put("private", "first");
        assertEquals(null, second.get("private"));
    }

    @Test
    void emptyRouteIsExecutedOnceAndIdentifiesTheRouterThatRemovedAllCandidates() {
        RpcInvocation invocation = invocation();
        RpcDiagnostics.Call call = RpcDiagnostics.start(url, invocation, "consumer");
        ZeroRouter router = new ZeroRouter(url);
        BitList<Invoker<Object>> candidates = new BitList<>(Collections.singletonList(provider(url)));
        SingleRouterChain<Object> chain = new SingleRouterChain<>(
                Collections.emptyList(), Collections.singletonList(router), true, mock(RouterSnapshotSwitcher.class));
        chain.setInvokers(candidates);
        assertTrue(chain.route(url, candidates.clone(), invocation).isEmpty());
        assertEquals(1, router.executions);
        call.complete(new RpcException(RpcException.NO_INVOKER_AVAILABLE_AFTER_FILTER, "no address after route"));
        assertEquals("ZeroRouter", details(event(events(), "call.complete")).get("firstZero"));
    }

    @Test
    void rejectedAddressVersionDoesNotBecomeTheAppliedVersionWhenCacheIsReused() {
        DirectoryDiagnostics directory = new DirectoryDiagnostics(url, url);
        long first = directory.received(Collections.singletonList(url), "interface");
        directory.applied(first, 2, 2, 0, 0, "ADDRESS_UPDATE");
        directory.received(Collections.singletonList(url.setProtocol("empty")), "interface");
        directory.rejected("EMPTY_PROTECTION_USING_CACHE", 0);
        directory.applied(directory.getCandidateVersion(), 2, 2, 0, 0, "CACHE_REUSE");
        assertEquals(2, directory.getReceivedVersion());
        assertEquals(1, directory.getAppliedVersion());
        Map<?, ?> snapshot = DiagnosticRecorder.get(application).snapshot("Demo", directory.getId(), 0, 64);
        List<?> states = (List<?>) snapshot.get("states");
        assertEquals(2, states.size());
        assertTrue(states.stream()
                .anyMatch(state -> ((Map<?, ?>) state).get("outcome").equals("rejected")));
        Map<?, ?> applied = (Map<?, ?>) states.stream()
                .filter(state -> ((Map<?, ?>) state).get("stage").equals("applied"))
                .findFirst()
                .get();
        assertEquals("dubbo://localhost:20880", ((Map<?, ?>) applied.get("details")).get("addressSample"));
        Map<?, ?> received = (Map<?, ?>) states.stream()
                .filter(state -> ((Map<?, ?>) state).get("outcome").equals("rejected"))
                .findFirst()
                .get();
        assertEquals("true", ((Map<?, ?>) received.get("details")).get("explicitEmpty"));
    }

    @Test
    void disablingDiagnosticsKeepsInvocationAndAttachmentsUntouched() {
        DiagnosticRecorder.get(application).configure(key -> key.equals("dubbo.diagnostics.enabled") ? "false" : null);
        RpcInvocation invocation = invocation();
        Invoker<Object> provider = provider(url);
        when(provider.invoke(invocation)).thenReturn(AsyncRpcResult.newDefaultAsyncResult("ok", invocation));
        assertEquals(
                "ok",
                new FailoverClusterInvoker<>(directory(Collections.singletonList(provider)))
                        .invoke(invocation)
                        .getValue());
        assertEquals(null, invocation.getAttachment(RpcDiagnostics.CALL_ID));
        assertTrue(events().isEmpty());
    }

    private RpcInvocation invocation() {
        return new RpcInvocation("hello", "Demo", "Demo", new Class<?>[0], new Object[0]);
    }

    @SuppressWarnings("unchecked")
    private Invoker<Object> provider(URL url) {
        Invoker<Object> invoker = mock(Invoker.class);
        when(invoker.getUrl()).thenReturn(url);
        when(invoker.getInterface()).thenReturn(Object.class);
        when(invoker.isAvailable()).thenReturn(true);
        return invoker;
    }

    @SuppressWarnings("unchecked")
    private Directory<Object> directory(List<Invoker<Object>> providers) {
        Directory<Object> directory = mock(Directory.class);
        when(directory.getUrl()).thenReturn(url);
        when(directory.getConsumerUrl()).thenReturn(url);
        when(directory.getInterface()).thenReturn(Object.class);
        when(directory.list(any())).thenReturn(providers);
        return directory;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> events() {
        return (List<Map<String, Object>>)
                DiagnosticRecorder.get(application).snapshot("", "", 0, 256).get("events");
    }

    private Map<String, Object> event(List<Map<String, Object>> events, String stage) {
        return events.stream()
                .filter(event -> stage.equals(event.get("stage")))
                .findFirst()
                .orElseThrow(AssertionError::new);
    }

    private Map<?, ?> details(Map<String, Object> event) {
        return (Map<?, ?>) event.get("details");
    }

    private static class ZeroRouter extends AbstractStateRouter<Object> {
        private int executions;

        private ZeroRouter(URL url) {
            super(url);
        }

        @Override
        protected BitList<Invoker<Object>> doRoute(
                BitList<Invoker<Object>> invokers,
                URL url,
                Invocation invocation,
                boolean print,
                Holder<RouterSnapshotNode<Object>> node,
                Holder<String> message) {
            executions++;
            return BitList.emptyList();
        }
    }
}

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
package org.apache.dubbo.xds.traffic;

import org.apache.dubbo.metadata.MetadataService;
import org.apache.dubbo.rpc.CancellationContext;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.MethodDescriptor.RpcType;
import org.apache.dubbo.rpc.protocol.InvokerWrapper;
import org.apache.dubbo.rpc.protocol.tri.TripleInvoker;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.registry.XdsEndpoint;
import org.apache.dubbo.xds.traffic.XdsCircuitBreaker.Permit;
import org.apache.dubbo.xds.traffic.XdsDiagnostics.Reason;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;

/** Applies admission at dispatch, including point-to-point native MetadataService calls. */
public final class XdsAdmissionInvoker<T> extends InvokerWrapper<T> {
    private final XdsEndpoint endpoint;
    private final Set<CancellationContext> ownedStreams = ConcurrentHashMap.newKeySet();
    // Point-to-point metadata has no LB/reference attribute. Never borrow a business detector.
    private XdsOutlierRuntime metadataOutliers;
    private boolean destroyed;

    private synchronized XdsOutlierRuntime.Selection metadataSelection(Snapshot snapshot) {
        if (destroyed) throw new IllegalStateException("Native xDS admission invoker destroyed");
        if (metadataOutliers == null) metadataOutliers = new XdsOutlierRuntime();
        metadataOutliers.retain(snapshot, endpoint::getSnapshot);
        if (metadataOutliers.isEjected(endpoint))
            throw TriRpcStatus.UNAVAILABLE
                    .withDescription("Native xDS metadata endpoint ejected")
                    .asException();
        return metadataOutliers.selection(endpoint);
    }

    private static void finished(XdsOutlierDetector.AttemptPermit outcome, Throwable error) {
        if (outcome != null)
            outcome.recordOutcome(error == null || TriRpcStatus.getStatus(error).isOk());
    }

    public XdsAdmissionInvoker(Invoker<T> delegate, XdsEndpoint endpoint) {
        super(delegate, delegate.getUrl());
        this.endpoint = endpoint;
    }

    @Override
    public Result invoke(Invocation invocation) {
        Snapshot snapshot = endpoint.getSnapshot();
        AdmissionDiagnostics diagnostics = new AdmissionDiagnostics(invocation, snapshot);
        diagnostics.event("xds.admission", "start", null);
        try {
            return invoke(invocation, snapshot, diagnostics);
        } catch (RuntimeException | Error error) {
            diagnostics.finish(error, diagnostics.rejection);
            throw error;
        }
    }

    private Result invoke(Invocation invocation, Snapshot snapshot, AdmissionDiagnostics diagnostics) {
        Cluster cluster = snapshot == null
                ? null
                : snapshot.getClusters().get(endpoint.getCluster().getName());
        if (cluster == null) {
            diagnostics.rejection = Reason.CLUSTER_REMOVED;
            throw TriRpcStatus.UNAVAILABLE
                    .withDescription("Native xDS cluster has been removed")
                    .asException();
        }
        XdsLoadStats stats = snapshot.getLoadStats();
        XdsOutlierRuntime.Selection selection =
                (XdsOutlierRuntime.Selection) invocation.get(XdsOutlierRuntime.ATTRIBUTE);
        if (invocation.get(XdsRouteSelection.ATTRIBUTE) == null) {
            try {
                XdsDropPolicy.apply(snapshot, cluster.getName());
            } catch (XdsCircuitBreaker.DropException dropped) {
                diagnostics.rejection = Reason.DROP;
                throw dropped;
            }
            selection = metadataSelection(snapshot);
        }
        Permit permit;
        try {
            permit = XdsCircuitBreaker.acquire(
                    endpoint.getSecurity().getBootstrap().getFingerprint(), cluster);
        } catch (XdsCircuitBreaker.DropException dropped) {
            diagnostics.rejection = Reason.CIRCUIT_REJECTED;
            stats.circuitDropped(cluster);
            throw dropped;
        }
        XdsLoadStats.Attempt attempt =
                stats.started(cluster, endpoint.getLocality().getLocality());
        CancellationContext streaming = null;
        XdsOutlierDetector.AttemptPermit outcome = null;
        XdsRouteSelection routeSelection = (XdsRouteSelection) invocation.get(XdsRouteSelection.ATTRIBUTE);
        boolean business =
                getInterface() != MetadataService.class && routeSelection != null && routeSelection.counts != null;
        long start = business ? System.nanoTime() : 0;
        try {
            if (TripleInvoker.resolveMethodDescriptor(getUrl(), invocation).getRpcType() != RpcType.UNARY) {
                streaming = (CancellationContext) invocation.get(TripleInvoker.STREAM_CANCELLATION_ATTRIBUTE);
                if (streaming == null) {
                    streaming = new CancellationContext();
                    invocation.put(TripleInvoker.STREAM_CANCELLATION_ATTRIBUTE, streaming);
                    CancellationContext owned = streaming;
                    ownedStreams.add(owned);
                    owned.addListener(ignored -> ownedStreams.remove(owned));
                }
                if (streaming.isCancelled())
                    throw TriRpcStatus.CANCELLED
                            .withCause(streaming.getCancellationCause())
                            .asException();
            }
            // Only an admitted transport dispatch creates an A50 attempt. LB active permits,
            // synthetic faults, EDS/circuit drops and stream establishment are not outcomes.
            outcome = selection == null ? null : selection.newAttempt(endpoint);
            XdsOutlierDetector.AttemptPermit terminalOutcome = outcome;
            CancellationContext lifecycle = streaming;
            if (lifecycle != null)
                lifecycle.addListener(ignored -> {
                    Throwable error = lifecycle.getCancellationCause();
                    finished(terminalOutcome, error);
                    attempt.finished(error);
                    permit.close();
                    diagnostics.finish(error, null);
                });
            diagnostics.dispatch();
            Result result = super.invoke(invocation);
            result.whenCompleteWithContext((response, error) -> {
                if (lifecycle == null) {
                    Throwable terminal = error == null && response != null ? response.getException() : error;
                    finished(terminalOutcome, terminal);
                    attempt.finished(terminal);
                    if (business) routeSelection.counts.finishAttempt(start, terminal, response);
                    permit.close();
                    diagnostics.finish(terminal, null);
                } else if (error != null || (response != null && response.hasException())) {
                    lifecycle.cancel(error == null ? response.getException() : error);
                }
            });
            return result;
        } catch (RuntimeException | Error error) {
            if (streaming != null) streaming.cancel(error);
            else if (business) routeSelection.counts.attempts.finish(start, error);
            finished(outcome, error);
            attempt.finished(error);
            permit.close();
            throw error;
        }
    }

    /** Diagnostic ownership only: transport, A50, LRS and circuit permits keep their existing terminals. */
    private final class AdmissionDiagnostics {
        private final Invocation invocation;
        private final Snapshot snapshot;
        private final AtomicBoolean terminal = new AtomicBoolean();
        private boolean dispatched;
        private Reason pendingTerminal;
        private Reason rejection = Reason.FAILURE;

        private AdmissionDiagnostics(Invocation invocation, Snapshot snapshot) {
            this.invocation = invocation;
            this.snapshot = snapshot;
        }

        private void event(String stage, String phase, Reason reason) {
            try {
                XdsDiagnostics.admission(invocation, snapshot, endpoint, stage, phase, reason, dispatched);
            } catch (Throwable ignored) {
                // Even optional diagnostics linkage must not affect admission or completion.
            }
        }

        private synchronized void dispatch() {
            dispatched = true;
            event("xds.endpoint", "start", null);
            event("xds.attempt", "start", null);
            if (pendingTerminal != null) complete(pendingTerminal);
        }

        private synchronized void finish(Throwable error, Reason rejected) {
            if (terminal.get()) return;
            try {
                Reason reason = rejected;
                if (reason == null || reason == Reason.FAILURE) {
                    reason = error == null
                            ? dispatched ? Reason.SUCCESS : Reason.CANCELLED
                            : TriRpcStatus.getStatus(error).code == TriRpcStatus.Code.CANCELLED
                                            || error instanceof java.util.concurrent.CancellationException
                                    ? Reason.CANCELLED
                                    : Reason.FAILURE;
                }
                if (rejected == null && !dispatched) {
                    // A lifecycle listener can run inline during registration. Order diagnostic start
                    // before terminal without changing whether the existing admission code dispatches.
                    pendingTerminal = reason;
                } else {
                    complete(reason);
                }
            } catch (Throwable ignored) {
                // Classification itself is optional evidence, never a new RPC failure.
            }
        }

        private void complete(Reason reason) {
            if (!terminal.compareAndSet(false, true)) return;
            event("xds.admission", "terminal", reason);
            if (dispatched) event("xds.attempt", "terminal", reason);
        }
    }

    @Override
    public synchronized void destroy() {
        destroyed = true;
        if (metadataOutliers != null) metadataOutliers.close();
        ownedStreams.forEach(stream -> stream.cancel(TriRpcStatus.CANCELLED
                .withDescription("Native xDS invoker destroyed")
                .asException()));
        super.destroy();
    }
}

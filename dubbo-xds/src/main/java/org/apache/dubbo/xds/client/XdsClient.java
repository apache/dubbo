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
package org.apache.dubbo.xds.client;

import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.BootstrapInfo;
import org.apache.dubbo.xds.bootstrap.Bootstrapper.ServerInfo;
import org.apache.dubbo.xds.traffic.XdsLoadBalance.UnsupportedPolicyException;
import org.apache.dubbo.xds.traffic.XdsLoadStats;
import org.apache.dubbo.xds.transport.XdsTransport;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import com.google.protobuf.Any;
import com.google.protobuf.Message;
import io.grpc.Status;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.service.discovery.v3.AggregatedDiscoveryServiceGrpc;
import io.grpc.xds.shaded.io.envoyproxy.envoy.service.discovery.v3.DiscoveryRequest;
import io.grpc.xds.shaded.io.envoyproxy.envoy.service.discovery.v3.DiscoveryResponse;

import static org.apache.dubbo.common.constants.LoggerCodeConstants.REGISTRY_FAILED_NOTIFY_EVENT;

/** A shared SotW ADS session. All protocol state is confined to one executor; user callbacks run separately. */
public final class XdsClient implements AutoCloseable {
    private static final ErrorTypeAwareLogger LOGGER = LoggerFactory.getErrorTypeAwareLogger(XdsClient.class);
    private static final int MAX_REJECTION_DETAILS = 8;
    private static final int MAX_RESOURCE_NAME_CHARS = 128;
    private static final int MAX_REJECTION_BYTES = 4096;
    private final XdsLoadStats loadStats = new XdsLoadStats();
    private final BootstrapInfo bootstrap;
    private final long fetchTimeoutMillis;
    private final XdsLoadReportClient loadReporting;
    private final ScheduledExecutorService stateExecutor = newStateExecutor();
    private final ExecutorService callbacks = Executors.newSingleThreadExecutor(r -> daemon(r, "Dubbo-xds-callback"));
    private final ThreadLocal<List<CompletableFuture<Void>>> handoffs = new ThreadLocal<>();
    private final AdsFlowControl flow = new AdsFlowControl();
    private final AtomicBoolean reportingRefreshQueued = new AtomicBoolean();
    private final Set<TypeState<?>> deferredFetchTimers = new LinkedHashSet<>();
    private Runnable initialRead;
    private final Map<String, TypeState<?>> types = new LinkedHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Map<Integer, AdsConnection> higherServers = new LinkedHashMap<>();
    private AdsConnection active;
    private boolean connectivityFailure;
    private ClientCallStreamObserver<DiscoveryRequest> stream;
    private ScheduledFuture<?> reconnect;
    private long streamGeneration;
    private int serverIndex;
    private int failures;
    private volatile String connectionState = "IDLE";
    private volatile Map<String, ResourceMetadata> resourceMetadata = Collections.emptyMap();
    private volatile Map<String, Map<String, ? extends Message>> acceptedResources = Collections.emptyMap();

    public XdsClient(BootstrapInfo bootstrap) {
        this(bootstrap, Duration.ofSeconds(15));
    }

    public XdsClient(BootstrapInfo bootstrap, Duration fetchTimeout) {
        this.bootstrap = Objects.requireNonNull(bootstrap, "bootstrap");
        fetchTimeoutMillis = fetchTimeout.toMillis();
        if (fetchTimeoutMillis <= 0) {
            throw new IllegalArgumentException("Initial resource fetch timeout must be positive");
        }
        loadReporting = new XdsLoadReportClient(bootstrap, loadStats.getReports(), stateExecutor);
        loadStats.getReports().setChangeListener(() -> {
            if (reportingRefreshQueued.compareAndSet(false, true)) {
                enqueue(() -> {
                    reportingRefreshQueued.set(false);
                    loadReporting.refresh();
                });
            }
        });
    }

    public Map<String, String> getLoadReportingStates() {
        return loadReporting.getStates();
    }

    public XdsLoadStats getLoadStats() {
        return loadStats;
    }

    public interface ResourceWatcher<T> {
        void onChanged(T resource);

        /** Metadata is captured with the resource on the protocol executor, not when this callback runs. */
        default void onChanged(T resource, ResourceMetadata metadata) {
            onChanged(resource);
        }

        /** Version-only acceptance must not repeat the legacy resource-change notification. */
        default void onMetadataChanged(ResourceMetadata metadata) {}

        void onAbsent();

        /** A rejection attributed to this resource, distinct from a stream or unidentifiable response error. */
        default void onRejected(Throwable error) {
            onError(error);
        }

        void onError(Throwable error);
    }

    /** Validators run on the protocol executor before accepting or ACKing a response. */
    public <T extends Message> void addValidator(XdsResourceType<T> type, Consumer<T> validator) {
        submit(() -> state(type).validators.add(Objects.requireNonNull(validator, "validator")));
    }

    public <T extends Message> AutoCloseable watch(XdsResourceType<T> type, String name, ResourceWatcher<T> watcher) {
        return watch(type, name, watcher, ignored -> {});
    }

    /** A subscription may require execution semantics that a diagnostic/discovery watch does not. */
    public <T extends Message> AutoCloseable watch(
            XdsResourceType<T> type, String name, ResourceWatcher<T> watcher, Consumer<T> validator) {
        Objects.requireNonNull(watcher, "watcher");
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("Resource name is required");
        }
        Registration<T> registration = new Registration<>(watcher, Objects.requireNonNull(validator, "validator"));
        submit(() -> {
            if (registration.cancelled.get()) {
                return;
            }
            TypeState<T> state = state(type);
            Subscription<T> subscription = state.subscriptions.computeIfAbsent(name, key -> new Subscription<>());
            subscription.registrations.add(registration);
            publishAcceptedResources(state);
            if (state.resources.containsKey(name)) {
                T resource = state.resources.get(name);
                try {
                    registration.validator.accept(resource);
                    ResourceMetadata metadata = metadata(state, name, subscription);
                    dispatch(registration, () -> watcher.onChanged(resource, metadata));
                } catch (RuntimeException error) {
                    // A cached value incompatible with this subscriber is a named rejection,
                    // not a transport error that can leave its dependency pending forever.
                    dispatch(registration, () -> watcher.onRejected(error));
                }
            } else if (subscription.absent) {
                dispatch(registration, watcher::onAbsent);
            } else if (state.resourceRejections.containsKey(name)) {
                IllegalArgumentException error = resourceError(type, name, state.resourceRejections.get(name).reason);
                dispatch(registration, () -> watcher.onRejected(error));
            }
            refreshMetadata();
            updateHigherSubscriptions(state);
            if (connectivityFailure && canFallBack()) {
                fallBack();
            } else if (stream == null) {
                if (reconnect == null) {
                    connect();
                }
            } else {
                request(state, null);
            }
        });
        return () -> {
            if (registration.cancelled.compareAndSet(false, true) && !closed.get()) {
                enqueue(() -> {
                    TypeState<T> state = state(type);
                    Subscription<T> subscription = state.subscriptions.get(name);
                    if (subscription == null) {
                        return;
                    }
                    subscription.registrations.remove(registration);
                    if (subscription.registrations.isEmpty()) {
                        cancelTimer(subscription);
                        state.subscriptions.remove(name);
                        state.resources.remove(name);
                        state.origins.remove(name);
                        state.resourceVersions.remove(name);
                        state.resourceRejections.remove(name);
                        state.unattributedResources.remove(name);
                        if (type == XdsResourceType.CDS) loadStats.retired(name);
                        state.acceptedAt.remove(name);
                        publishAcceptedResources(state);
                        if (stream != null) {
                            // An empty list cancels explicit watches; do not open an idle ADS connection for it.
                            request(state, null);
                        }
                        updateHigherSubscriptions(state);
                        refreshMetadata();
                    }
                    if (!hasSubscriptions()) {
                        stopAllStreams();
                        connectionState = "IDLE";
                    }
                });
            }
        };
    }

    public String getConnectionState() {
        return connectionState;
    }

    /** Aggregate wire-size estimates for this shared ADS session. No resource identifiers or contents. */
    public Map<String, Long> inspectAdsFlowControl() {
        return flow.snapshot();
    }

    /**
     * A graph callback can forward its snapshot to a serialized discovery executor. Track admission to
     * that executor, never metadata RPC completion or the arrival of another xDS resource.
     */
    public void trackDiscoveryHandoff(CompletableFuture<Void> accepted) {
        List<CompletableFuture<Void>> pending = handoffs.get();
        if (pending != null) pending.add(Objects.requireNonNull(accepted, "accepted"));
    }

    public Map<String, ResourceMetadata> getResourceMetadata() {
        return resourceMetadata;
    }

    /**
     * Last committed resources, independent of watcher callback progress. Validators must only read this view:
     * candidates are not published until every validator has run and per-resource acceptance/deletion is complete.
     * A cached-watch validation failure does not revoke a resource accepted for another subscriber.
     */
    @SuppressWarnings("unchecked")
    <T extends Message> Map<String, T> acceptedResources(XdsResourceType<T> type) {
        return (Map<String, T>) acceptedResources.getOrDefault(type.getTypeUrl(), Collections.emptyMap());
    }

    private <T extends Message> void publishAcceptedResources(TypeState<T> state) {
        Map<String, Map<String, ? extends Message>> result = new LinkedHashMap<>(acceptedResources);
        if (state.resources.isEmpty()) {
            result.remove(state.type.getTypeUrl());
        } else {
            result.put(state.type.getTypeUrl(), Collections.unmodifiableMap(new LinkedHashMap<>(state.resources)));
        }
        acceptedResources = Collections.unmodifiableMap(result);
    }

    public <T extends Message> CompletableFuture<Map<String, T>> snapshot(XdsResourceType<T> type) {
        CompletableFuture<Map<String, T>> result = new CompletableFuture<>();
        try {
            submit(() -> result.complete(Collections.unmodifiableMap(new LinkedHashMap<>(state(type).resources))));
        } catch (IllegalStateException e) {
            result.completeExceptionally(e);
        }
        return result;
    }

    private void connect() {
        if (closed.get() || !hasSubscriptions()) {
            return;
        }
        connectionState = "CONNECTING";
        ++streamGeneration;
        active = new AdsConnection(serverIndex);
        active.open();
    }

    /** Retried higher-priority streams carry the current subscriptions, with one read credit each.
     * The first watched response promotes that same stream, retaining its nonce and transport. */
    private final class AdsConnection implements ClientResponseObserver<DiscoveryRequest, DiscoveryResponse> {
        final int index;
        XdsTransport transport;
        ClientCallStreamObserver<DiscoveryRequest> outbound;
        ScheduledFuture<?> retry;
        boolean responded;
        int attempts;

        AdsConnection(int index) {
            this.index = index;
        }

        void open() {
            try {
                transport = XdsTransport.connect(bootstrap.getServers().get(index));
                AggregatedDiscoveryServiceGrpc.newStub(transport.getChannel()).streamAggregatedResources(this);
                for (TypeState<?> type : types.values()) {
                    if (type.subscriptions.isEmpty()) continue;
                    if (active == this) {
                        type.nonce = "";
                        request(type, null);
                    } else if (higherServers.get(index) == this) {
                        subscribe(type);
                    }
                }
            } catch (RuntimeException | LinkageError error) {
                disconnected(error);
            }
        }

        @Override
        public void beforeStart(ClientCallStreamObserver<DiscoveryRequest> writer) {
            outbound = writer;
            boolean selected = active == this;
            boolean waiting = selected && flow.busy();
            writer.disableAutoRequestWithInitial(waiting ? 0 : 1);
            if (selected) {
                stream = writer;
                long generation = streamGeneration;
                if (waiting) initialRead = () -> requestNext(generation);
            }
            writer.setOnReadyHandler(() -> enqueue(() -> {
                if (this == active && writer.isReady()) types.values().forEach(XdsClient.this::armTimers);
            }));
        }

        void subscribe(TypeState<?> state) {
            if (outbound == null) return;
            try {
                outbound.onNext(DiscoveryRequest.newBuilder()
                        .setNode(bootstrap.getNode())
                        .setTypeUrl(state.type.getTypeUrl())
                        .addAllResourceNames(state.subscriptions.keySet())
                        .build());
            } catch (RuntimeException error) {
                disconnected(error);
            }
        }

        @Override
        public void onNext(DiscoveryResponse value) {
            enqueue(() -> {
                if (active == this) {
                    responded = true;
                    connectivityFailure = false;
                    response(streamGeneration, value);
                } else if (higherServers.get(index) == this) {
                    TypeState<?> type = types.get(value.getTypeUrl());
                    if (type != null && !type.subscriptions.isEmpty()) {
                        promote(this, value);
                    } else {
                        try {
                            outbound.request(1);
                        } catch (RuntimeException error) {
                            disconnected(error);
                        }
                    }
                }
            });
        }

        @Override
        public void onError(Throwable error) {
            enqueue(() -> disconnected(error));
        }

        @Override
        public void onCompleted() {
            onError(Status.UNAVAILABLE.withDescription("ADS stream closed").asRuntimeException());
        }

        void disconnected(Throwable error) {
            if (active == this) {
                failed(streamGeneration, error);
            } else if (higherServers.get(index) == this) {
                close();
                AdsConnection replacement = new AdsConnection(index);
                replacement.attempts = Math.min(attempts + 1, 10);
                higherServers.put(index, replacement);
                replacement.retry = stateExecutor.schedule(
                        replacement::open, retryDelay(replacement.attempts), TimeUnit.MILLISECONDS);
            }
        }

        void close() {
            if (retry != null) retry.cancel(false);
            if (transport != null) transport.close();
            outbound = null;
        }
    }

    private void updateHigherSubscriptions(TypeState<?> type) {
        for (AdsConnection connection : new ArrayList<>(higherServers.values())) connection.subscribe(type);
    }

    private void promote(AdsConnection connection, DiscoveryResponse first) {
        higherServers.remove(connection.index);
        higherServers.values().removeIf(other -> {
            if (other.index < connection.index) return false;
            other.close();
            return true;
        });
        stopStream();
        serverIndex = connection.index;
        active = connection;
        active.responded = true;
        stream = connection.outbound;
        connectivityFailure = false;
        long generation = streamGeneration;
        for (TypeState<?> type : types.values()) {
            type.version = "";
            type.nonce = "";
            type.subscriptions.values().forEach(subscription -> subscription.requestedGeneration = generation);
            armTimers(type);
        }
        if (flow.busy()) initialRead = () -> response(generation, first);
        else response(generation, first);
    }

    private boolean canFallBack() {
        if (serverIndex + 1 >= bootstrap.getServers().size()) return false;
        for (TypeState<?> type : types.values()) {
            for (Map.Entry<String, ? extends Subscription<?>> entry : type.subscriptions.entrySet()) {
                if (!type.resources.containsKey(entry.getKey()) && !entry.getValue().absent) return true;
            }
        }
        return false;
    }

    private void fallBack() {
        stopStream();
        AdsConnection higher = new AdsConnection(serverIndex++);
        higherServers.put(higher.index, higher);
        higher.retry = stateExecutor.schedule(higher::open, retryDelay(1), TimeUnit.MILLISECONDS);
        types.values().forEach(type -> type.version = "");
        failures = 0;
        connectivityFailure = false;
        connect();
    }

    private static long retryDelay(int failures) {
        return Math.min(30_000L, 200L << Math.min(failures - 1, 7));
    }

    private void failed(long generation, Throwable error) {
        if (closed.get() || generation != streamGeneration || active == null) return;
        connectivityFailure = !active.responded;
        if (connectivityFailure && canFallBack()) {
            fallBack();
            return;
        }
        stopStream();
        connectionState = "BACKOFF";
        if (bootstrap.getServers().size() == 1
                || (connectivityFailure
                        && serverIndex + 1 == bootstrap.getServers().size())) {
            for (TypeState<?> type : types.values()) notifyError(type, error);
        }
        if (hasSubscriptions()) {
            failures = Math.min(failures + 1, 10);
            reconnect = stateExecutor.schedule(
                    () -> {
                        reconnect = null;
                        connect();
                    },
                    retryDelay(failures),
                    TimeUnit.MILLISECONDS);
        }
    }

    private void response(long generation, DiscoveryResponse response) {
        long started = System.nanoTime();
        int bytes = response.getSerializedSize();
        int largest = 0;
        for (Any resource : response.getResourcesList()) {
            largest = Math.max(largest, resource.getSerializedSize());
        }
        flow.begin(bytes, largest, started);
        List<Runnable> notifications = new ArrayList<>();
        try {
            TypeState<?> type = types.get(response.getTypeUrl());
            if (type != null && !type.subscriptions.isEmpty()) {
                connectionState = "READY";
                failures = 0;
                receive(type, response, notifications);
                if (!notifications.isEmpty() && flow.hasPendingErrors()) {
                    // An error after this delivery must not disappear into a pre-recovery error.
                    // At most one response can wait for delivery, so there are at most two batches.
                    type.subscriptions
                            .values()
                            .forEach(subscription -> subscription.registrations.forEach(reg -> {
                                if (reg.errorPending.get()) reg.errorPending = new AtomicBoolean();
                            }));
                }
            }
        } finally {
            if (notifications.isEmpty()) {
                consumed(generation, bytes, started);
            } else {
                try {
                    callbacks.execute(() -> deliver(generation, bytes, started, notifications));
                } catch (RejectedExecutionException shutdown) {
                    consumed(generation, bytes, started);
                }
            }
        }
    }

    private void deliver(long generation, int bytes, long started, List<Runnable> notifications) {
        List<CompletableFuture<Void>> pending = new ArrayList<>();
        handoffs.set(pending);
        try {
            notifications.forEach(Runnable::run);
        } finally {
            handoffs.remove();
            CompletableFuture.allOf(pending.toArray(new CompletableFuture<?>[0]))
                    .whenComplete((ignored, error) -> enqueue(() -> consumed(generation, bytes, started)));
        }
    }

    private void consumed(long generation, int bytes, long started) {
        flow.end(bytes, started);
        if (!flow.busy() && initialRead != null) {
            // Only the live stream owns this initial read. Retired streams cannot add credits to it.
            Runnable read = initialRead;
            initialRead = null;
            read.run();
        } else {
            requestNext(generation);
        }
        if (!flow.busy() && !deferredFetchTimers.isEmpty()) {
            deferredFetchTimers.forEach(this::armTimers);
            deferredFetchTimers.clear();
        }
    }

    private void requestNext(long generation) {
        if (closed.get() || stream == null || generation != streamGeneration) return;
        try {
            stream.request(1);
        } catch (RuntimeException error) {
            failed(generation, error);
        }
    }

    /**
     * Applies a SotW response with per-resource validity (gRFC A46). Valid resources are accepted even when other
     * resources in the same response are rejected; the response is then NACKed with the previously accepted type
     * version, invalid resources keep their last-good value, and an unattributable failure suppresses deletion
     * inference for full-state types so that an unreadable resource is never treated as removed.
     */
    private <T extends Message> void receive(
            TypeState<T> state, DiscoveryResponse response, List<Runnable> notifications) {
        state.nonce = response.getNonce();
        Map<String, T> parsed = new LinkedHashMap<>();
        Map<String, String> invalid = new LinkedHashMap<>();
        List<String> unattributed = new ArrayList<>();
        for (Any raw : response.getResourcesList()) {
            String name = null;
            try {
                T resource = state.type.parse(raw);
                name = state.type.name(resource);
                if (invalid.containsKey(name) || parsed.containsKey(name)) {
                    parsed.remove(name);
                    invalid.put(name, "Duplicate resource name");
                    continue;
                }
                for (Consumer<T> validator : state.validators) {
                    validator.accept(resource);
                }
                Subscription<T> subscription = state.subscriptions.get(name);
                if (subscription != null) {
                    for (Registration<T> registration : subscription.registrations) {
                        if (!registration.cancelled.get()) registration.validator.accept(resource);
                    }
                }
                parsed.put(name, resource);
            } catch (Exception error) {
                if (name == null) {
                    name = state.type.nameOf(raw);
                }
                String reason = reason(error);
                if (name == null) {
                    unattributed.add(reason);
                } else {
                    parsed.remove(name);
                    invalid.put(name, reason);
                }
            }
        }
        ServerInfo server = bootstrap.getServers().get(serverIndex);
        String responseVersion = response.getVersionInfo();
        boolean rejected = !invalid.isEmpty() || !unattributed.isEmpty();
        if (rejected) {
            state.rejection = summarize("Invalid " + state.type.getTypeUrl() + " resource: ", invalid, unattributed);
        } else {
            state.version = responseVersion;
            state.rejection = null;
        }
        state.unattributedRejection =
                unattributed.isEmpty() ? null : summarize("", Collections.emptyMap(), unattributed);
        state.unattributedRejectedVersion = unattributed.isEmpty() ? null : responseVersion;
        state.unattributedResources.clear();
        if (state.unattributedRejection != null) {
            state.unattributedResources.addAll(state.subscriptions.keySet());
            state.unattributedResources.removeAll(parsed.keySet());
            state.unattributedResources.removeAll(invalid.keySet());
        }
        boolean inferDeletion = state.type.isFullState() && !server.ignoresResourceDeletion() && unattributed.isEmpty();
        for (Map.Entry<String, Subscription<T>> entry : state.subscriptions.entrySet()) {
            String name = entry.getKey();
            Subscription<T> subscription = entry.getValue();
            T resource = parsed.get(name);
            String invalidReason = invalid.get(name);
            if (resource != null) {
                state.resourceRejections.remove(name);
                String previousVersion = state.resourceVersions.put(name, responseVersion);
                T old = state.resources.put(name, resource);
                ServerInfo previousOrigin = state.origins.put(name, server);
                if (resource instanceof Cluster) loadStats.accepted((Cluster) resource, server);
                state.acceptedAt.put(name, System.currentTimeMillis());
                subscription.absent = false;
                cancelTimer(subscription);
                ResourceMetadata metadata = metadata(state, name, subscription);
                // SELF LRS belongs to the resource's control plane, even if a fallback returns identical contents.
                if (!resource.equals(old) || (state.type == XdsResourceType.CDS && previousOrigin != server)) {
                    for (Registration<T> registration : subscription.registrations) {
                        notifications.add(() ->
                                notifyWatcher(registration, () -> registration.watcher.onChanged(resource, metadata)));
                    }
                } else if (!Objects.equals(previousVersion, responseVersion)) {
                    for (Registration<T> registration : subscription.registrations) {
                        notifications.add(() ->
                                notifyWatcher(registration, () -> registration.watcher.onMetadataChanged(metadata)));
                    }
                }
            } else if (invalidReason != null) {
                // Keep the last-good value (if any); only this resource's watchers observe the rejection.
                state.resourceRejections.put(
                        name, new ResourceRejection(invalidReason, responseVersion, streamGeneration));
                subscription.absent = false;
                cancelTimer(subscription);
                IllegalArgumentException error = resourceError(state.type, name, invalidReason);
                for (Registration<T> registration : subscription.registrations) {
                    notifications.add(() -> notifyWatcher(registration, () -> registration.watcher.onRejected(error)));
                }
            } else if (inferDeletion
                    && (state.resources.containsKey(name) || state.resourceRejections.containsKey(name))) {
                // A named rejection proves receipt too; omission can remove it without a last-good value.
                state.resourceRejections.remove(name);
                state.resourceVersions.remove(name);
                state.resources.remove(name);
                state.origins.remove(name);
                if (state.type == XdsResourceType.CDS) loadStats.retired(name);
                state.acceptedAt.remove(name);
                cancelTimer(subscription);
                if (!subscription.absent) {
                    subscription.absent = true;
                    for (Registration<T> registration : subscription.registrations) {
                        notifications.add(() -> notifyWatcher(registration, registration.watcher::onAbsent));
                    }
                }
            }
        }
        if (state.unattributedRejection != null) {
            // The failed payload may belong to any subscription that this response did not update.
            IllegalArgumentException error = new IllegalArgumentException(summarize(
                    "Invalid " + state.type.getTypeUrl() + " resource: ", Collections.emptyMap(), unattributed));
            for (Map.Entry<String, Subscription<T>> entry : state.subscriptions.entrySet()) {
                if (!parsed.containsKey(entry.getKey()) && !invalid.containsKey(entry.getKey())) {
                    for (Registration<T> registration : entry.getValue().registrations) {
                        notifications.add(() -> notifyWatcher(registration, () -> registration.watcher.onError(error)));
                    }
                }
            }
        }
        // Publish only committed last-good values, before any asynchronous observer can see this response.
        publishAcceptedResources(state);
        request(
                state,
                rejected
                        ? com.google.rpc.Status.newBuilder()
                                .setCode(Status.Code.INVALID_ARGUMENT.value())
                                .setMessage(state.rejection)
                                .build()
                        : null);
        refreshMetadata();
    }

    private static String reason(Exception error) {
        String message = error.getMessage();
        // Validation messages name the unsupported construct; they never carry credentials or payloads.
        return error instanceof UnsupportedPolicyException
                        || error instanceof java.io.IOException
                        || error instanceof IllegalArgumentException
                ? error.getClass().getSimpleName() + (message == null ? "" : ": " + truncate(message))
                : error.getClass().getSimpleName();
    }

    private static IllegalArgumentException resourceError(XdsResourceType<?> type, String name, String reason) {
        BoundedDescription result = new BoundedDescription();
        result.append("Invalid ").append(type.getTypeUrl()).append(" resource ");
        result.append(truncate(name, MAX_RESOURCE_NAME_CHARS)).append(": ").append(reason);
        return new IllegalArgumentException(result.toString());
    }

    private static String summarize(String prefix, Map<String, String> named, List<String> unattributed) {
        BoundedDescription result = new BoundedDescription();
        result.append(prefix);
        int shown = 0;
        for (Map.Entry<String, String> entry : named.entrySet()) {
            if (shown == MAX_REJECTION_DETAILS) break;
            if (shown++ > 0) result.append("; ");
            // Names are diagnostic-only here: never shorten the actual subscription or cache key.
            result.append(truncate(entry.getKey(), MAX_RESOURCE_NAME_CHARS))
                    .append(": ")
                    .append(entry.getValue());
        }
        for (String reason : unattributed) {
            if (shown == MAX_REJECTION_DETAILS) break;
            if (shown++ > 0) result.append("; ");
            result.append(reason);
        }
        int omitted = named.size() + unattributed.size() - shown;
        if (omitted > 0)
            result.append("; and ").append(Integer.toString(omitted)).append(" more");
        return result.toString();
    }

    private static String truncate(String message) {
        return truncate(message, 256);
    }

    private static String truncate(String message, int maxChars) {
        int end = 0;
        for (int chars = 0; chars < maxChars && end < message.length(); chars++) {
            end += Character.charCount(message.codePointAt(end));
        }
        return end == message.length() ? message : message.substring(0, end) + "...";
    }

    /** Builds directly within the wire budget, without materializing unbounded names or splitting UTF-8. */
    private static final class BoundedDescription {
        private final StringBuilder text = new StringBuilder();
        private int bytes;
        private boolean full;

        BoundedDescription append(String value) {
            for (int offset = 0; !full && offset < value.length(); ) {
                int codePoint = value.codePointAt(offset);
                offset += Character.charCount(codePoint);
                // Exception messages are arbitrary Java strings; normalize isolated UTF-16 surrogates too.
                if (codePoint >= 0xd800 && codePoint <= 0xdfff) codePoint = 0xfffd;
                int size = codePoint <= 0x7f ? 1 : codePoint <= 0x7ff ? 2 : codePoint <= 0xffff ? 3 : 4;
                if (bytes + size > MAX_REJECTION_BYTES) {
                    full = true;
                    break;
                }
                text.appendCodePoint(codePoint);
                bytes += size;
            }
            return this;
        }

        @Override
        public String toString() {
            return text.toString();
        }
    }

    private void request(TypeState<?> state, com.google.rpc.Status error) {
        if (stream == null) {
            return;
        }
        DiscoveryRequest.Builder request = DiscoveryRequest.newBuilder()
                .setNode(bootstrap.getNode())
                .setTypeUrl(state.type.getTypeUrl())
                .setVersionInfo(state.version)
                .setResponseNonce(state.nonce)
                .addAllResourceNames(state.subscriptions.keySet());
        if (error != null) {
            request.setErrorDetail(error);
        }
        try {
            stream.onNext(request.build());
            // onNext may only queue the request while the channel is connecting. A57 requires both send and ready.
            state.subscriptions.values().forEach(subscription -> subscription.requestedGeneration = streamGeneration);
            armTimers(state);
        } catch (RuntimeException e) {
            failed(streamGeneration, e);
        }
    }

    private <T extends Message> void armTimers(TypeState<T> state) {
        if (closed.get() || stream == null || !stream.isReady()) {
            return;
        }
        for (Map.Entry<String, Subscription<T>> entry : state.subscriptions.entrySet()) {
            String name = entry.getKey();
            Subscription<T> subscription = entry.getValue();
            // A named NACK proves receipt only on its own stream. Reconnect grants unresolved subscriptions
            // a full new fetch window, while last-good and terminal absence remain untimed.
            if (subscription.requestedGeneration == streamGeneration
                    && !state.resources.containsKey(name)
                    && !subscription.absent
                    && !rejectedOnCurrentStream(state, name)) {
                // A ready writer can subscribe while the previous batch still owns the only read
                // credit, even across reconnect. Do not charge that delay to a new subscription.
                if (flow.busy() && subscription.timer == null) deferredFetchTimers.add(state);
                else armTimer(state, name, subscription);
            }
        }
    }

    private boolean rejectedOnCurrentStream(TypeState<?> state, String name) {
        ResourceRejection rejection = state.resourceRejections.get(name);
        return rejection != null && rejection.generation == streamGeneration;
    }

    private <T extends Message> void armTimer(TypeState<T> state, String name, Subscription<T> subscription) {
        if (subscription.timer == null) {
            long generation = streamGeneration;
            subscription.timer = stateExecutor.schedule(
                    () -> {
                        subscription.timer = null;
                        if (!closed.get()
                                && generation == streamGeneration
                                && state.subscriptions.get(name) == subscription
                                && !state.resources.containsKey(name)
                                && !subscription.absent
                                && !rejectedOnCurrentStream(state, name)) {
                            subscription.absent = true;
                            state.resourceRejections.remove(name);
                            state.unattributedResources.remove(name);
                            for (Registration<T> registration : subscription.registrations) {
                                dispatch(registration, registration.watcher::onAbsent);
                            }
                            refreshMetadata();
                        }
                    },
                    fetchTimeoutMillis,
                    TimeUnit.MILLISECONDS);
        }
    }

    private static void cancelTimer(Subscription<?> subscription) {
        if (subscription.timer != null) {
            subscription.timer.cancel(false);
            subscription.timer = null;
        }
    }

    private void refreshMetadata() {
        Map<String, ResourceMetadata> result = new LinkedHashMap<>();
        for (TypeState<?> type : types.values()) {
            for (Map.Entry<String, ? extends Subscription<?>> entry : type.subscriptions.entrySet()) {
                String name = entry.getKey();
                result.put(type.type.getTypeUrl() + ":" + name, metadata(type, name, entry.getValue()));
            }
        }
        resourceMetadata = Collections.unmodifiableMap(result);
    }

    /** Called only on the protocol executor; every returned value is an immutable point-in-time copy. */
    private static ResourceMetadata metadata(TypeState<?> type, String name, Subscription<?> subscription) {
        ResourceRejection namedRejection = type.resourceRejections.get(name);
        String rejection = namedRejection == null ? null : namedRejection.reason;
        String rejectedVersion = namedRejection == null ? null : namedRejection.version;
        boolean present = type.resources.containsKey(name);
        if (rejection == null && type.unattributedResources.contains(name)) {
            // Only resources not successfully updated by this response can own the unreadable payload.
            rejection = type.unattributedRejection;
            rejectedVersion = type.unattributedRejectedVersion;
        }
        return new ResourceMetadata(
                type.resourceVersions.getOrDefault(name, present ? type.version : ""),
                type.nonce,
                present,
                subscription.absent,
                type.acceptedAt.getOrDefault(name, 0L),
                rejection,
                rejectedVersion);
    }

    private <T extends Message> void notifyError(TypeState<T> type, Throwable error) {
        for (Subscription<T> subscription : type.subscriptions.values()) {
            for (Registration<T> registration : subscription.registrations) {
                // Reconnects can fail while a previous response is still held by a slow consumer.
                // Only transport errors are coalesced. Never drop data, absence or NACK callbacks.
                AtomicBoolean pending = registration.errorPending;
                if (!pending.compareAndSet(false, true)) {
                    flow.coalesced();
                    continue;
                }
                flow.queuedError();
                try {
                    callbacks.execute(() -> {
                        pending.set(false);
                        flow.dequeuedError();
                        notifyWatcher(registration, () -> registration.watcher.onError(error));
                    });
                } catch (RejectedExecutionException shutdown) {
                    pending.set(false);
                    flow.dequeuedError();
                }
            }
        }
    }

    private <T extends Message> void dispatch(Registration<T> registration, Runnable callback) {
        try {
            callbacks.execute(() -> notifyWatcher(registration, callback));
        } catch (RejectedExecutionException ignored) {
            // Closing the shared runtime also cancels callbacks.
        }
    }

    private void notifyWatcher(Registration<?> registration, Runnable callback) {
        if (registration.cancelled.get() || closed.get()) return;
        try {
            callback.run();
        } catch (Throwable error) {
            LOGGER.warn(REGISTRY_FAILED_NOTIFY_EVENT, "", "", "xDS resource watcher failed", error);
        }
    }

    @SuppressWarnings("unchecked")
    private <T extends Message> TypeState<T> state(XdsResourceType<T> type) {
        return (TypeState<T>) types.computeIfAbsent(type.getTypeUrl(), key -> new TypeState<>(type));
    }

    private boolean hasSubscriptions() {
        return types.values().stream().anyMatch(type -> !type.subscriptions.isEmpty());
    }

    private void stopAllStreams() {
        higherServers.values().forEach(AdsConnection::close);
        higherServers.clear();
        stopStream();
        if (serverIndex != 0) types.values().forEach(type -> type.version = "");
        serverIndex = 0;
        failures = 0;
        connectivityFailure = false;
    }

    private void stopStream() {
        ++streamGeneration;
        initialRead = null;
        deferredFetchTimers.clear();
        if (reconnect != null) {
            reconnect.cancel(false);
            reconnect = null;
        }
        // A disconnected/backing-off stream must never spend a resource's initial fetch window.
        for (TypeState<?> type : types.values()) {
            type.subscriptions.values().forEach(subscription -> {
                cancelTimer(subscription);
                subscription.requestedGeneration = 0;
            });
        }
        stream = null;
        if (active != null) active.close();
        active = null;
    }

    private void submit(Runnable task) {
        if (closed.get()) {
            throw new IllegalStateException("xDS client is closed");
        }
        try {
            stateExecutor.execute(task);
        } catch (RejectedExecutionException e) {
            throw new IllegalStateException("xDS client is closed", e);
        }
    }

    private void enqueue(Runnable task) {
        if (!closed.get()) {
            try {
                stateExecutor.execute(task);
            } catch (RejectedExecutionException ignored) {
                // A channel callback raced with shutdown.
            }
        }
    }

    private static ScheduledExecutorService newStateExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> daemon(r, "Dubbo-xds-state"));
        // Cancellation must release queued fetch/reconnect tasks immediately, including during shutdown.
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            stateExecutor.execute(() -> {
                loadReporting.close();
                stopAllStreams();
                types.clear();
                acceptedResources = Collections.emptyMap();
                loadStats.close();
                resourceMetadata = Collections.emptyMap();
                connectionState = "CLOSED";
                flow.close();
            });
            stateExecutor.shutdown();
            callbacks.shutdownNow();
        }
    }

    /** Only the protocol executor writes these counters. Diagnostics can sample them from any thread. */
    private static final class AdsFlowControl {
        private long received;
        private long completed;
        private long pendingBytes;
        private long maxResponseBytes;
        private long maxResourceBytes;
        private long oldest;
        private long maxProcessingNanos;
        private long pendingErrors;
        private long coalescedErrors;

        synchronized boolean hasPendingErrors() {
            return pendingErrors != 0;
        }

        synchronized void queuedError() {
            pendingErrors++;
        }

        synchronized void dequeuedError() {
            if (pendingErrors > 0) pendingErrors--;
        }

        synchronized void coalesced() {
            coalescedErrors++;
        }

        synchronized void begin(int bytes, int largest, long started) {
            if (!busy()) oldest = started;
            received++;
            pendingBytes += bytes;
            maxResponseBytes = Math.max(maxResponseBytes, bytes);
            maxResourceBytes = Math.max(maxResourceBytes, largest);
        }

        synchronized void end(int bytes, long started) {
            completed++;
            pendingBytes -= bytes;
            maxProcessingNanos = Math.max(maxProcessingNanos, System.nanoTime() - started);
        }

        synchronized boolean busy() {
            return received != completed;
        }

        synchronized void close() {
            pendingBytes = 0;
            pendingErrors = 0;
            completed = received;
        }

        synchronized Map<String, Long> snapshot() {
            Map<String, Long> stats = new LinkedHashMap<>();
            stats.put("receivedResponses", received);
            stats.put("pendingStreamErrors", pendingErrors);
            stats.put("coalescedStreamErrors", coalescedErrors);
            stats.put("pendingResponses", received - completed);
            stats.put("pendingResponseBytes", pendingBytes);
            stats.put("maxResponseBytes", maxResponseBytes);
            stats.put("maxResourceBytes", maxResourceBytes);
            stats.put("pendingMillis", busy() ? TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - oldest) : 0L);
            stats.put("maxProcessingMillis", TimeUnit.NANOSECONDS.toMillis(maxProcessingNanos));
            return Collections.unmodifiableMap(stats);
        }
    }

    private static final class TypeState<T extends Message> {
        final XdsResourceType<T> type;
        final Map<String, T> resources = new LinkedHashMap<>();
        final Map<String, ServerInfo> origins = new LinkedHashMap<>();
        final Map<String, Long> acceptedAt = new LinkedHashMap<>();
        final Map<String, Subscription<T>> subscriptions = new LinkedHashMap<>();
        final List<Consumer<T>> validators = new ArrayList<>();
        final Map<String, String> resourceVersions = new LinkedHashMap<>();
        final Map<String, ResourceRejection> resourceRejections = new LinkedHashMap<>();
        final Set<String> unattributedResources = new LinkedHashSet<>();
        String version = "";
        String nonce = "";
        String rejection;
        String unattributedRejectedVersion;
        String unattributedRejection;

        TypeState(XdsResourceType<T> type) {
            this.type = type;
        }
    }

    private static final class ResourceRejection {
        final String reason;
        final String version;
        final long generation;

        ResourceRejection(String reason, String version, long generation) {
            this.reason = reason;
            this.version = version;
            this.generation = generation;
        }
    }

    private static final class Subscription<T extends Message> {
        final Set<Registration<T>> registrations = new LinkedHashSet<>();
        ScheduledFuture<?> timer;
        long requestedGeneration;
        boolean absent;
    }

    private static final class Registration<T extends Message> {
        final ResourceWatcher<T> watcher;
        final Consumer<T> validator;
        final AtomicBoolean cancelled = new AtomicBoolean();
        AtomicBoolean errorPending = new AtomicBoolean();

        Registration(ResourceWatcher<T> watcher, Consumer<T> validator) {
            this.watcher = watcher;
            this.validator = validator;
        }
    }

    public enum ResourceStatus {
        REQUESTED,
        ACKED,
        ABSENT,
        NACKED_WITH_LAST_GOOD,
        NACKED_WITHOUT_RESOURCE
    }

    public static final class ResourceMetadata {
        private final String version;
        private final String nonce;
        private final boolean present;
        private final boolean absent;
        private final long acceptedAt;
        private final String rejection;
        private final String rejectedVersion;

        ResourceMetadata(
                String version,
                String nonce,
                boolean present,
                boolean absent,
                long acceptedAt,
                String rejection,
                String rejectedVersion) {
            this.version = version;
            this.nonce = nonce;
            this.present = present;
            this.absent = absent;
            this.acceptedAt = acceptedAt;
            this.rejection = rejection;
            this.rejectedVersion = rejectedVersion;
        }

        /** The response version whose update of this resource was rejected, or {@code null}. */
        public String getRejectedVersion() {
            return rejectedVersion;
        }

        /** Distinguishes a rejected update with a usable prior resource from an unresolved subscription. */
        public ResourceStatus getStatus() {
            if (rejection != null) {
                return present ? ResourceStatus.NACKED_WITH_LAST_GOOD : ResourceStatus.NACKED_WITHOUT_RESOURCE;
            }
            if (present) return ResourceStatus.ACKED;
            return absent ? ResourceStatus.ABSENT : ResourceStatus.REQUESTED;
        }

        public String getVersion() {
            return version;
        }

        public String getNonce() {
            return nonce;
        }

        public boolean isPresent() {
            return present;
        }

        public boolean isAbsent() {
            return absent;
        }

        public long getAcceptedAt() {
            return acceptedAt;
        }

        public String getRejection() {
            return rejection;
        }
    }
}

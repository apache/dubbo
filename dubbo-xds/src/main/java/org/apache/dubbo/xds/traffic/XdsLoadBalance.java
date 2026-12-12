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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.remoting.api.connection.ConnectionStateProvider.State;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.cluster.LoadBalance;
import org.apache.dubbo.xds.client.XdsResourceGraph;
import org.apache.dubbo.xds.client.XdsResourceGraph.Snapshot;
import org.apache.dubbo.xds.registry.XdsEndpoint;
import org.apache.dubbo.xds.security.NativeTlsAdapter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.grpc.xds.shaded.io.envoyproxy.envoy.config.endpoint.v3.LocalityLbEndpoints;

/** Locality selection is separate from endpoint policy and route cluster weights. */
public final class XdsLoadBalance implements LoadBalance, AutoCloseable {
    private final Map<String, RoundRobin> cursors = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> active = new ConcurrentHashMap<>();
    private final XdsPriorityState priorities = new XdsPriorityState();
    private final Map<String, TopologyWatch> topologyWatches = new LinkedHashMap<>();
    private final Map<String, XdsRingHash> rings = new ConcurrentHashMap<>();
    private final XdsOutlierRuntime outliers = new XdsOutlierRuntime();

    public XdsOutlierRuntime getOutlierRuntime() {
        return outliers;
    }

    private volatile boolean closed;

    public static void validate(Cluster cluster) {
        XdsLbPolicy.from(cluster);
    }

    /** A27/A48: endpoint weights (including zero) do not participate in RR or least-request. */
    public static boolean ignoresEndpointWeights(Cluster cluster) {
        return XdsLbPolicy.from(cluster).ignoresEndpointWeights();
    }

    /** Contains only a protocol enum and a typed-policy flag, so it is safe to report in NACK diagnostics. */
    public static final class UnsupportedPolicyException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        UnsupportedPolicyException(Cluster.LbPolicy policy, boolean typed) {
            super("Native xDS LB policy is not enabled: " + policy + (typed ? " (typed policy)" : ""));
        }
    }

    static int choiceCount(Cluster cluster) {
        return XdsLbPolicy.from(cluster).getChoiceCount();
    }

    // Security/traffic updates may rebuild Invokers while the same logical endpoint is still busy.
    static String key(XdsEndpoint endpoint) {
        return key(
                endpoint.getTarget() + "/" + endpoint.getCluster().getName(),
                endpoint.getLocality(),
                endpoint.getEndpoint());
    }

    private static String key(String scope, LocalityLbEndpoints locality, LbEndpoint endpoint) {
        return scope + "/" + locality.getPriority() + "/" + locality.getLocality() + "/"
                + endpoint.getEndpoint().getAddress().getSocketAddress().getAddress() + ":"
                + endpoint.getEndpoint().getAddress().getSocketAddress().getPortValue();
    }

    public int priorityWatchCount() {
        return priorities.watchCount();
    }

    // Candidate identity belongs to this endpoint picker, not the locality-scoped permit counter.
    private static String socketKey(XdsEndpoint endpoint) {
        return XdsRingHash.address(endpoint.getHost(), endpoint.getPort());
    }

    public long active(XdsEndpoint endpoint) {
        AtomicLong count = active.get(key(endpoint));
        return count == null ? 0 : count.get();
    }

    /** Track every dispatched attempt, including RR calls during an online policy switch. */
    public Permit acquire(Invoker<?> invoker) {
        if (closed)
            throw TriRpcStatus.CANCELLED
                    .withDescription("Native xDS LB has been closed")
                    .asException();
        String key = key(NativeTlsAdapter.endpoint(invoker.getUrl()));
        AtomicLong count = active.compute(key, (unused, current) -> {
            if (current == null) current = new AtomicLong();
            current.incrementAndGet();
            return current;
        });
        Permit permit = new Permit(key, count);
        if (closed) {
            permit.close();
            throw TriRpcStatus.CANCELLED
                    .withDescription("Native xDS LB has been closed")
                    .asException();
        }
        return permit;
    }

    public final class Permit implements AutoCloseable {
        private final String key;
        private final AtomicLong count;
        private final AtomicBoolean released = new AtomicBoolean();

        private Permit(String key, AtomicLong count) {
            this.key = key;
            this.count = count;
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                active.compute(
                        key, (unused, current) -> count.decrementAndGet() == 0 && current == count ? null : current);
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        topologyWatches.values().forEach(watch -> watch.detach.run());
        topologyWatches.clear();
        cursors.clear();
        rings.values().forEach(XdsRingHash::close);
        rings.clear();
        priorities.close();
        outliers.close();
        // Outstanding permits retain their counters until actual completion/cancellation.
    }

    @Override
    public <T> Invoker<T> select(List<Invoker<T>> invokers, URL url, Invocation invocation) {
        Invoker<T> selected = selectReady(invokers, url, invocation);
        if (selected == null)
            throw TriRpcStatus.UNAVAILABLE
                    .withDescription("Native xDS priority is connecting")
                    .asException();
        return selected;
    }

    /** Returns null when priority policy must buffer; caller owns budget and cancellation. */
    public synchronized <T> Invoker<T> selectReady(List<Invoker<T>> invokers, URL url, Invocation invocation) {
        if (closed) throw new IllegalStateException("Native xDS LB has been closed");
        XdsRouteSelection selected = (XdsRouteSelection) invocation.get(XdsRouteSelection.ATTRIBUTE);
        if (selected == null) {
            throw new RpcException("Native xDS endpoint selection has no route context");
        }
        Cluster cluster = selected.getSnapshot().getClusters().get(selected.getCluster());
        Snapshot snapshot = selected.getSnapshot();
        observe(snapshot);
        if (snapshot.isClosed()) throw TriRpcStatus.UNAVAILABLE.asException();
        // A concurrent graph publication has already retired these transports. Re-list under
        // the same call budget rather than reintroducing them after the cleanup notification.
        if (snapshot.hasNewerTopology()) return null;
        retainTopology(snapshot, selected.getCluster(), invokers);
        XdsEndpoint source = invokers.isEmpty()
                ? null
                : NativeTlsAdapter.endpoint(invokers.get(0).getUrl());
        outliers.retain(selected.getSnapshot(), source == null ? null : source::getSnapshot);
        // Clear a previous retry/buffered pick. This is a local attribute, never wire metadata.
        invocation.put(XdsOutlierRuntime.ATTRIBUTE, null);
        if (cluster == null) {
            throw TriRpcStatus.UNAVAILABLE
                    .withDescription("Native xDS selected cluster is unavailable")
                    .asException();
        }
        if (invokers.isEmpty()) {
            throw TriRpcStatus.UNAVAILABLE
                    .withDescription("Native xDS cluster has no endpoints")
                    .asException();
        }
        XdsLbPolicy policy = XdsLbPolicy.from(cluster);
        List<Invoker<T>> eligible = new ArrayList<>();
        for (Invoker<T> invoker : invokers) {
            if (eligible(invoker, policy) && !outliers.isEjected(NativeTlsAdapter.endpoint(invoker.getUrl())))
                eligible.add(invoker);
        }
        String scope = selected.getSnapshot().getTarget() + "/" + selected.getCluster();
        List<Invoker<T>> ready = readyForPolicy(scope, eligible, policy);
        if (ready == null) return null;
        if (ready.isEmpty()) {
            throw TriRpcStatus.UNAVAILABLE
                    .withDescription("Native xDS cluster has no ready locality")
                    .asException();
        }
        scope += "/priority/"
                + Integer.toUnsignedLong(NativeTlsAdapter.endpoint(ready.get(0).getUrl())
                        .getLocality()
                        .getPriority());
        Invoker<T> picked = selectPolicy(policy, ready, scope, url, selected.getRequestHash(), false);
        if (picked != null)
            invocation.put(XdsOutlierRuntime.ATTRIBUTE, outliers.selection(NativeTlsAdapter.endpoint(picked.getUrl())));
        return picked;
    }

    private void observe(Snapshot snapshot) {
        if (snapshot.isClosed()) return;
        String target = snapshot.getTarget() + "/";
        TopologyWatch previous = topologyWatches.get(target);
        if (previous != null) {
            if (previous.latest == snapshot || previous.latest.isSameGraph(snapshot)) return;
            previous.detach.run();
            priorities.retain(target, Collections.emptySet());
            topologyWatches.remove(target);
        }
        TopologyWatch watch = new TopologyWatch(target, snapshot);
        if (watch.detach != null && !snapshot.isClosed()) topologyWatches.put(target, watch);
    }

    private final class TopologyWatch {
        final String target;
        final Runnable detach;
        Snapshot latest;

        TopologyWatch(String target, Snapshot initial) {
            this.target = target;
            latest = initial;
            detach = initial.observeTopology(this::changed);
        }

        void changed(Snapshot snapshot) {
            synchronized (XdsLoadBalance.this) {
                if (closed || topologyWatches.get(target) != this) return;
                latest = snapshot;
                if (snapshot.isClosed()) topologyWatches.remove(target);
                retainTopology(snapshot, null, Collections.emptyList());
            }
        }
    }

    private <T> void retainTopology(Snapshot snapshot, String selectedCluster, List<Invoker<T>> invokers) {
        Set<String> desiredCursors = new LinkedHashSet<>();
        Map<String, Set<String>> desiredRings = new LinkedHashMap<>();
        String target = snapshot.getTarget() + "/";
        Set<String> desiredEndpoints = selectedCluster == null ? new LinkedHashSet<>() : null;
        for (Cluster cluster : snapshot.isClosed()
                ? Collections.<Cluster>emptyList()
                : snapshot.getClusters().values()) {
            XdsLbPolicy policy = XdsLbPolicy.from(cluster);
            String scope = target + cluster.getName();
            ClusterLoadAssignment assignment = snapshot.getEndpoints().get(XdsResourceGraph.edsName(cluster));
            if (assignment != null) {
                for (LocalityLbEndpoints locality : assignment.getEndpointsList()) {
                    Set<String> addresses = new LinkedHashSet<>();
                    for (LbEndpoint endpoint : locality.getLbEndpointsList()) {
                        if (!eligible(locality, endpoint, policy)) continue;
                        if (desiredEndpoints != null) desiredEndpoints.add(key(scope, locality, endpoint));
                        addresses.add(XdsRingHash.address(
                                endpoint.getEndpoint()
                                        .getAddress()
                                        .getSocketAddress()
                                        .getAddress(),
                                endpoint.getEndpoint()
                                        .getAddress()
                                        .getSocketAddress()
                                        .getPortValue()));
                    }
                    if (!addresses.isEmpty())
                        collectScopes(
                                policy,
                                scope + "/priority/" + Integer.toUnsignedLong(locality.getPriority()),
                                scope + "/" + locality.getLocality(),
                                addresses,
                                desiredCursors,
                                desiredRings);
                }
            } else if (cluster.getName().equals(selectedCluster)) {
                // Non-EDS callers can supply the full topology directly; never use the READY picker here.
                for (Invoker<T> invoker : invokers) {
                    XdsEndpoint endpoint = NativeTlsAdapter.endpoint(invoker.getUrl());
                    if (!eligible(invoker, policy)) continue;
                    Set<String> addresses = new LinkedHashSet<>();
                    addresses.add(XdsRingHash.address(endpoint.getHost(), endpoint.getPort()));
                    collectScopes(
                            policy,
                            scope + "/priority/"
                                    + Integer.toUnsignedLong(
                                            endpoint.getLocality().getPriority()),
                            scope + "/" + endpoint.getLocality().getLocality(),
                            addresses,
                            desiredCursors,
                            desiredRings);
                }
            }
        }
        // All clusters, priorities and wrapper layers in this target's snapshot participate, even
        // when absent from a narrowed/currently usable picker. Other explicit targets are independent.
        if (desiredEndpoints != null) priorities.retain(target, desiredEndpoints);
        cursors.keySet().removeIf(key -> key.startsWith(target) && !desiredCursors.contains(key));
        for (String key : new ArrayList<>(rings.keySet())) {
            if (!key.startsWith(target)) continue;
            Set<String> addresses = desiredRings.get(key);
            if (addresses == null) rings.remove(key).close();
            else rings.get(key).retainEndpoints(addresses);
        }
    }

    private static void collectScopes(
            XdsLbPolicy policy,
            String scope,
            String locality,
            Set<String> addresses,
            Set<String> desiredCursors,
            Map<String, Set<String>> desiredRings) {
        switch (policy.getKind()) {
            case ROUND_ROBIN:
                desiredCursors.add(scope + "/rr");
                break;
            case RING_HASH:
                desiredRings
                        .computeIfAbsent(scope + "/ring", ignored -> new LinkedHashSet<>())
                        .addAll(addresses);
                break;
            case WRR_LOCALITY:
                collectScopes(
                        policy.getChild(),
                        scope + "/wrr/" + locality,
                        locality,
                        addresses,
                        desiredCursors,
                        desiredRings);
                break;
            case LEAST_REQUEST:
                break;
            default:
                throw new IllegalArgumentException("Unsupported native xDS policy kind");
        }
    }

    private <T> List<Invoker<T>> readyForPolicy(String scope, List<Invoker<T>> eligible, XdsLbPolicy policy) {
        if (!policy.isRingHash() || policy.getKind() == XdsLbPolicy.Kind.RING_HASH)
            return priorities.ready(scope, eligible, policy.isRingHash());
        // A wrapped ring's failure threshold belongs to each locality ring, not the entire
        // priority. Aggregate usable locality children with ordinary priority semantics.
        Map<String, List<Invoker<T>>> localities = new LinkedHashMap<>();
        for (Invoker<T> invoker : eligible) {
            XdsEndpoint endpoint = NativeTlsAdapter.endpoint(invoker.getUrl());
            String locality = endpoint.getLocality().getPriority() + "/"
                    + endpoint.getLocality().getLocality();
            localities.computeIfAbsent(locality, ignored -> new ArrayList<>()).add(invoker);
        }
        List<Invoker<T>> candidates = new ArrayList<>();
        for (List<Invoker<T>> locality : localities.values()) {
            boolean ready = false;
            int failures = 0;
            for (Invoker<T> invoker : locality) {
                State state = XdsPriorityState.state(invoker);
                if (state == State.READY && invoker.isAvailable()) ready = true;
                if (state == State.TRANSIENT_FAILURE) failures++;
            }
            if (ready || (failures < 2 && failures < locality.size())) candidates.addAll(locality);
        }
        List<Invoker<T>> ready = priorities.ready(scope, candidates, false);
        if (ready == null || ready.isEmpty()) return ready;
        int priority =
                NativeTlsAdapter.endpoint(ready.get(0).getUrl()).getLocality().getPriority();
        List<Invoker<T>> ringMembers = new ArrayList<>();
        for (Invoker<T> invoker : candidates)
            if (NativeTlsAdapter.endpoint(invoker.getUrl()).getLocality().getPriority() == priority)
                ringMembers.add(invoker);
        return ringMembers;
    }

    private <T> Invoker<T> selectPolicy(
            XdsLbPolicy policy, List<Invoker<T>> ready, String scope, URL url, long requestHash, boolean inLocality) {
        switch (policy.getKind()) {
            case ROUND_ROBIN:
                return cursors.computeIfAbsent(scope + "/rr", unused -> new RoundRobin())
                        .select(ready);
            case LEAST_REQUEST:
                return leastRequest(ready, policy.getChoiceCount());
            case RING_HASH:
                XdsRingHash hash = rings.compute(
                        scope + "/ring",
                        (key, previous) ->
                                XdsRingHash.update(previous, ready, policy.getRingConfig(), url, !inLocality));
                return hash.select(ready, requestHash);
            case WRR_LOCALITY:
                return selectLocality(policy.getChild(), ready, scope, url, requestHash);
            default:
                throw new IllegalArgumentException("Unsupported native xDS policy kind");
        }
    }

    private <T> Invoker<T> selectLocality(
            XdsLbPolicy child, List<Invoker<T>> ready, String scope, URL url, long requestHash) {
        Map<String, List<Invoker<T>>> localities = new LinkedHashMap<>();
        Map<String, Long> weights = new LinkedHashMap<>();
        for (Invoker<T> invoker : ready) {
            XdsEndpoint endpoint = NativeTlsAdapter.endpoint(invoker.getUrl());
            String key = endpoint.getTarget() + "/" + endpoint.getCluster().getName() + "/"
                    + endpoint.getLocality().getLocality();
            long weight = endpoint.getLocality().hasLoadBalancingWeight()
                    ? Integer.toUnsignedLong(
                            endpoint.getLocality().getLoadBalancingWeight().getValue())
                    : 1;
            if (weight == 0) {
                continue;
            }
            localities.computeIfAbsent(key, unused -> new ArrayList<>()).add(invoker);
            weights.put(key, weight);
        }
        // A wrapped ring retains connecting endpoints in its own locality, but a locality
        // with no READY child must not receive the weighted pick while another is usable.
        if (child.isRingHash()) {
            weights.keySet().removeIf(key -> localities.get(key).stream()
                    .noneMatch(invoker -> XdsPriorityState.state(invoker) == State.READY && invoker.isAvailable()));
        }
        long total = 0;
        for (long weight : weights.values()) {
            total = Math.addExact(total, weight);
        }
        if (total == 0) {
            throw TriRpcStatus.UNAVAILABLE
                    .withDescription("Native xDS cluster has no ready locality")
                    .asException();
        }
        long pick = ThreadLocalRandom.current().nextLong(total);
        for (Map.Entry<String, Long> weight : weights.entrySet()) {
            pick -= weight.getValue();
            if (pick < 0) {
                return selectPolicy(
                        child,
                        localities.get(weight.getKey()),
                        scope + "/wrr/" + weight.getKey(),
                        url,
                        requestHash,
                        true);
            }
        }
        throw new RpcException("Native xDS locality selection failed");
    }

    private static boolean eligible(Invoker<?> invoker, XdsLbPolicy policy) {
        XdsEndpoint endpoint = NativeTlsAdapter.endpoint(invoker.getUrl());
        return eligible(endpoint.getLocality(), endpoint.getEndpoint(), policy);
    }

    private static boolean eligible(LocalityLbEndpoints locality, LbEndpoint endpoint, XdsLbPolicy policy) {
        if (locality.hasLoadBalancingWeight()
                && locality.getLoadBalancingWeight().getValue() == 0) {
            return false;
        }
        switch (endpoint.getHealthStatus()) {
            case UNKNOWN:
            case HEALTHY:
                break;
            default:
                return false;
        }
        // A27/A48 ignore endpoint weights; only ring hash excludes zero-weight endpoints.
        return policy.ignoresEndpointWeights()
                || !endpoint.hasLoadBalancingWeight()
                || endpoint.getLoadBalancingWeight().getValue() != 0;
    }

    private <T> Invoker<T> leastRequest(List<Invoker<T>> invokers, int choices) {
        // A48 ignores endpoint weights, including duplicate logical addresses.
        Map<String, Invoker<T>> unique = new LinkedHashMap<>();
        for (Invoker<T> invoker : invokers)
            unique.putIfAbsent(socketKey(NativeTlsAdapter.endpoint(invoker.getUrl())), invoker);
        List<Invoker<T>> candidates = new ArrayList<>(unique.values());
        Invoker<T> selected = candidates.get(ThreadLocalRandom.current().nextInt(candidates.size()));
        long minimum = active(NativeTlsAdapter.endpoint(selected.getUrl()));
        for (int i = 1; i < choices; i++) {
            Invoker<T> sampled = candidates.get(ThreadLocalRandom.current().nextInt(candidates.size()));
            long count = active(NativeTlsAdapter.endpoint(sampled.getUrl()));
            if (count < minimum) {
                selected = sampled;
                minimum = count;
            }
        }
        return selected;
    }

    private static final class RoundRobin {
        private long next;

        synchronized <T> Invoker<T> select(List<Invoker<T>> invokers) {
            // Never retain Invokers: replacement/removal is reflected on the very next pick.
            Map<String, Invoker<T>> unique = new LinkedHashMap<>();
            for (Invoker<T> invoker : invokers)
                unique.putIfAbsent(socketKey(NativeTlsAdapter.endpoint(invoker.getUrl())), invoker);
            List<Invoker<T>> candidates = new ArrayList<>(unique.values());
            return candidates.get((int) Math.floorMod(next++, (long) candidates.size()));
        }
    }
}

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
package org.apache.dubbo.rpc.cluster;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.Version;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.utils.CollectionUtils;
import org.apache.dubbo.common.utils.Holder;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.cluster.router.RouterResult;
import org.apache.dubbo.rpc.cluster.router.RouterSnapshotNode;
import org.apache.dubbo.rpc.cluster.router.RouterSnapshotSwitcher;
import org.apache.dubbo.rpc.cluster.router.state.BitList;
import org.apache.dubbo.rpc.cluster.router.state.StateRouter;
import org.apache.dubbo.rpc.cluster.router.state.TailStateRouter;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.apache.dubbo.common.constants.LoggerCodeConstants.CLUSTER_FAILED_STOP;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.CLUSTER_NO_VALID_PROVIDER;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.INTERNAL_ERROR;

/**
 * Router chain
 */
public class SingleRouterChain<T> {
    private static final ErrorTypeAwareLogger logger = LoggerFactory.getErrorTypeAwareLogger(SingleRouterChain.class);

    /**
     * full list of addresses from registry, classified by method name.
     */
    private volatile BitList<Invoker<T>> invokers = BitList.emptyList();

    /**
     * containing all routers, reconstruct every time 'route://' urls change.
     */
    private volatile List<Router> routers = Collections.emptyList();

    /**
     * Fixed router instances: ConfigConditionRouter, TagRouter, e.g.,
     * the rule for each instance may change but the instance will never delete or recreate.
     */
    private volatile List<Router> builtinRouters = Collections.emptyList();

    private volatile StateRouter<T> headStateRouter;

    private volatile List<StateRouter<T>> stateRouters;

    /**
     * Should continue route if current router's result is empty
     */
    private final boolean shouldFailFast;

    private final RouterSnapshotSwitcher routerSnapshotSwitcher;

    private final ReadWriteLock lock = new ReentrantReadWriteLock();

    // Per chain and per invocation: no mutable selection state is shared across snapshot switches.
    private final Object preRoutingContextKey = new Object();

    public SingleRouterChain(
            List<Router> routers,
            List<StateRouter<T>> stateRouters,
            boolean shouldFailFast,
            RouterSnapshotSwitcher routerSnapshotSwitcher) {
        initWithRouters(routers);

        initWithStateRouters(stateRouters);

        this.shouldFailFast = shouldFailFast;
        this.routerSnapshotSwitcher = routerSnapshotSwitcher;
    }

    private void initWithStateRouters(List<StateRouter<T>> stateRouters) {
        StateRouter<T> stateRouter = TailStateRouter.getInstance();
        for (int i = stateRouters.size() - 1; i >= 0; i--) {
            StateRouter<T> nextStateRouter = stateRouters.get(i);
            nextStateRouter.setNextRouter(
                    new CandidateGuard(nextStateRouter.getClass().getSimpleName(), stateRouter));
            stateRouter = nextStateRouter;
        }
        this.headStateRouter = stateRouter;
        this.stateRouters = Collections.unmodifiableList(stateRouters);
    }

    /**
     * the resident routers must being initialized before address notification.
     * only for ut
     */
    public void initWithRouters(List<Router> builtinRouters) {
        this.builtinRouters = builtinRouters;
        this.routers = new LinkedList<>(builtinRouters);
    }

    /**
     * If we use route:// protocol in version before 2.7.0, each URL will generate a Router instance, so we should
     * keep the routers up to date, that is, each time router URLs changes, we should update the routers list, only
     * keep the builtinRouters which are available all the time and the latest notified routers which are generated
     * from URLs.
     *
     * @param routers routers from 'router://' rules in 2.6.x or before.
     */
    public void addRouters(List<Router> routers) {
        List<Router> newRouters = new LinkedList<>();
        newRouters.addAll(builtinRouters);
        newRouters.addAll(routers);
        CollectionUtils.sort(newRouters);
        this.routers = newRouters;
    }

    public List<Router> getRouters() {
        return routers;
    }

    public StateRouter<T> getHeadStateRouter() {
        return headStateRouter;
    }

    public List<Invoker<T>> route(URL url, BitList<Invoker<T>> availableInvokers, Invocation invocation) {
        if (invokers.getOriginList() != availableInvokers.getOriginList()) {
            logger.error(
                    INTERNAL_ERROR,
                    "",
                    "Router's invoker size: " + invokers.getOriginList().size() + " Invocation's invoker size: "
                            + availableInvokers.getOriginList().size(),
                    "Reject to route, because the invokers has changed.");
            throw new IllegalStateException("reject to route, because the invokers has changed.");
        }
        if (RpcContext.getServiceContext().isNeedPrintRouterSnapshot()) {
            return routeAndPrint(url, availableInvokers, invocation);
        } else {
            return simpleRoute(url, availableInvokers, invocation);
        }
    }

    public List<Invoker<T>> routeAndPrint(URL url, BitList<Invoker<T>> availableInvokers, Invocation invocation) {
        RouterSnapshotNode<T> snapshot = buildRouterSnapshot(url, availableInvokers, invocation);
        logRouterSnapshot(url, invocation, snapshot);
        return snapshot.getChainOutputInvokers();
    }

    public List<Invoker<T>> simpleRoute(URL url, BitList<Invoker<T>> availableInvokers, Invocation invocation) {
        List<Router> currentRouters = routers;
        if (hasPreRoutingRouter(currentRouters)) {
            return routeWithPreSelection(url, availableInvokers, invocation, currentRouters, null);
        }
        BitList<Invoker<T>> resultInvokers = availableInvokers.clone();

        // 1. route state router
        resultInvokers = headStateRouter.route(resultInvokers, url, invocation, false, null);
        if (resultInvokers.isEmpty() && (shouldFailFast || routers.isEmpty())) {
            printRouterSnapshot(url, availableInvokers, invocation);
            return BitList.emptyList();
        }

        if (routers.isEmpty()) {
            return resultInvokers;
        }
        List<Invoker<T>> commonRouterResult = resultInvokers.cloneToArrayList();
        // 2. route common router
        for (Router router : routers) {
            // Copy resultInvokers to a arrayList. BitList not support
            int inputSize = commonRouterResult.size();
            RouterResult<Invoker<T>> routeResult = router.route(commonRouterResult, url, invocation, false);
            commonRouterResult = routeResult.getResult();
            RpcDiagnostics.route(
                    invocation,
                    router.getClass().getSimpleName(),
                    inputSize,
                    commonRouterResult.size(),
                    router.isForce(),
                    router.isRuntime());
            if (CollectionUtils.isEmpty(commonRouterResult) && shouldFailFast) {
                printRouterSnapshot(url, availableInvokers, invocation);
                return BitList.emptyList();
            }

            // stop continue routing
            if (!routeResult.isNeedContinueRoute()) {
                return commonRouterResult;
            }
        }

        if (commonRouterResult.isEmpty()) {
            printRouterSnapshot(url, availableInvokers, invocation);
            return BitList.emptyList();
        }

        return commonRouterResult;
    }

    /**
     * store each router's input and output, log out if empty
     */
    private void printRouterSnapshot(URL url, BitList<Invoker<T>> availableInvokers, Invocation invocation) {
        if (logger.isWarnEnabled()) {
            RpcDiagnostics.Call call = RpcDiagnostics.call(invocation);
            String message = "No provider available after route for service " + url.getServiceKey()
                    + ". Input invokers: " + availableInvokers.size() + ". "
                    + (call == null ? "No call diagnostics available." : call.routeSummary());
            if (routerSnapshotSwitcher.isEnable()) {
                routerSnapshotSwitcher.setSnapshot(message);
            }
            logger.warn(CLUSTER_NO_VALID_PROVIDER, "No provider available after route for the service", "", message);
        }
    }

    /**
     * Build each router's result
     */
    public RouterSnapshotNode<T> buildRouterSnapshot(
            URL url, BitList<Invoker<T>> availableInvokers, Invocation invocation) {
        BitList<Invoker<T>> resultInvokers = availableInvokers.clone();
        RouterSnapshotNode<T> parentNode = new RouterSnapshotNode<>("Parent", resultInvokers.clone());
        parentNode.setNodeOutputInvokers(resultInvokers.clone());
        List<Router> currentRouters = routers;
        if (hasPreRoutingRouter(currentRouters)) {
            routeWithPreSelection(url, availableInvokers, invocation, currentRouters, parentNode);
            return parentNode;
        }

        // 1. route state router
        Holder<RouterSnapshotNode<T>> nodeHolder = new Holder<>();
        nodeHolder.set(parentNode);

        resultInvokers = headStateRouter.route(resultInvokers, url, invocation, true, nodeHolder);

        // result is empty, log out
        if (routers.isEmpty() || (resultInvokers.isEmpty() && shouldFailFast)) {
            parentNode.setChainOutputInvokers(resultInvokers.clone());
            return parentNode;
        }

        RouterSnapshotNode<T> commonRouterNode = new RouterSnapshotNode<>("CommonRouter", resultInvokers.clone());
        parentNode.appendNode(commonRouterNode);
        List<Invoker<T>> commonRouterResult = resultInvokers;

        // 2. route common router
        for (Router router : routers) {
            // Copy resultInvokers to a arrayList. BitList not support
            List<Invoker<T>> inputInvokers = new ArrayList<>(commonRouterResult);

            RouterSnapshotNode<T> currentNode =
                    new RouterSnapshotNode<>(router.getClass().getSimpleName(), inputInvokers);

            // append to router node chain
            commonRouterNode.appendNode(currentNode);
            commonRouterNode = currentNode;

            RouterResult<Invoker<T>> routeStateResult = router.route(inputInvokers, url, invocation, true);
            List<Invoker<T>> routeResult = routeStateResult.getResult();
            String routerMessage = routeStateResult.getMessage();

            RpcDiagnostics.route(
                    invocation,
                    router.getClass().getSimpleName(),
                    inputInvokers.size(),
                    routeResult.size(),
                    router.isForce(),
                    router.isRuntime());
            currentNode.setNodeOutputInvokers(routeResult);
            currentNode.setRouterMessage(routerMessage);

            commonRouterResult = routeResult;

            // result is empty, log out
            if (CollectionUtils.isEmpty(routeResult) && shouldFailFast) {
                break;
            }

            if (!routeStateResult.isNeedContinueRoute()) {
                break;
            }
        }
        commonRouterNode.setChainOutputInvokers(commonRouterNode.getNodeOutputInvokers());

        // 3. set router chain output reverse
        RouterSnapshotNode<T> currentNode = commonRouterNode;
        while (currentNode != null) {
            RouterSnapshotNode<T> parent = currentNode.getParentNode();
            if (parent != null) {
                // common router only has one child invoke
                parent.setChainOutputInvokers(currentNode.getChainOutputInvokers());
            }
            currentNode = parent;
        }
        return parentNode;
    }

    private boolean hasPreRoutingRouter(List<Router> currentRouters) {
        for (Router router : currentRouters) {
            if (router instanceof PreRoutingRouter) {
                return true;
            }
        }
        return false;
    }

    /** Execution and snapshots deliberately share the same opt-in selection contract. */
    private List<Invoker<T>> routeWithPreSelection(
            URL url,
            BitList<Invoker<T>> availableInvokers,
            Invocation invocation,
            List<Router> currentRouters,
            RouterSnapshotNode<T> parentNode) {
        boolean snapshot = parentNode != null;
        RouterSnapshotNode<T> lastNode = parentNode;
        List<Invoker<T>> candidates = availableInvokers.cloneToArrayList();
        PreRoutingContext context = new PreRoutingContext();
        for (Router router : currentRouters) {
            if (!(router instanceof PreRoutingRouter)) {
                continue;
            }
            List<Invoker<T>> input = new ArrayList<>(candidates);
            RouterResult<Invoker<T>> result = router.route(new ArrayList<>(input), url, invocation, snapshot);
            candidates = result.getResult();
            // Keep the registry BitList universe intact; selection cannot introduce another invoker.
            if (!isIdentitySubset(input, candidates)) {
                throw new IllegalStateException("Pre-routing selection expanded candidates: "
                        + router.getClass().getSimpleName());
            }
            context.validate(candidates, url, invocation, router.getClass().getSimpleName());
            context.validators.add((PreRoutingRouter) router);
            context.previous = new ArrayList<>(candidates);
            RpcDiagnostics.route(
                    invocation,
                    router.getClass().getSimpleName(),
                    input.size(),
                    candidates.size(),
                    router.isForce(),
                    router.isRuntime());
            if (snapshot) {
                RouterSnapshotNode<T> node =
                        new RouterSnapshotNode<>(router.getClass().getSimpleName(), input);
                lastNode.appendNode(node);
                node.setNodeOutputInvokers(new ArrayList<>(candidates));
                node.setRouterMessage(result.getMessage());
                lastNode = node;
            }
            if (candidates.isEmpty() || !result.isNeedContinueRoute()) {
                return finishPreSelection(url, availableInvokers, invocation, candidates, lastNode);
            }
        }

        // Intersect into a clone, never new BitList(selected): state-router bitmap caches use origin identity.
        BitList<Invoker<T>> selected = availableInvokers.clone();
        java.util.IdentityHashMap<Invoker<T>, Boolean> selectedIdentities = new java.util.IdentityHashMap<>();
        context.previous.forEach(invoker -> selectedIdentities.put(invoker, Boolean.TRUE));
        selected.removeIf(invoker -> !selectedIdentities.containsKey(invoker));
        Object previousContext = invocation.put(preRoutingContextKey, context);
        try {
            Holder<RouterSnapshotNode<T>> holder = null;
            if (snapshot) {
                holder = new Holder<>();
                holder.set(lastNode);
            }
            BitList<Invoker<T>> stateResult = headStateRouter.route(selected, url, invocation, snapshot, holder);
            context.validate(
                    stateResult, url, invocation, headStateRouter.getClass().getSimpleName());
            candidates = stateResult.cloneToArrayList();
            // An empty selected subset is terminal even when legacy fail-fast routing is disabled.
            if (!candidates.isEmpty()) {
                if (snapshot) {
                    RouterSnapshotNode<T> commonNode = new RouterSnapshotNode<>("CommonRouter", stateResult.clone());
                    commonNode.setNodeOutputInvokers(stateResult.clone());
                    lastNode.appendNode(commonNode);
                    lastNode = commonNode;
                }
                for (Router router : currentRouters) {
                    if (router instanceof PreRoutingRouter) {
                        continue;
                    }
                    List<Invoker<T>> input = new ArrayList<>(candidates);
                    RouterResult<Invoker<T>> result = router.route(new ArrayList<>(input), url, invocation, snapshot);
                    candidates = result.getResult();
                    // Validate before both fail-fast and needContinue=false, including in-place mutations.
                    context.validate(
                            candidates, url, invocation, router.getClass().getSimpleName());
                    RpcDiagnostics.route(
                            invocation,
                            router.getClass().getSimpleName(),
                            input.size(),
                            candidates.size(),
                            router.isForce(),
                            router.isRuntime());
                    if (snapshot) {
                        RouterSnapshotNode<T> node =
                                new RouterSnapshotNode<>(router.getClass().getSimpleName(), input);
                        lastNode.appendNode(node);
                        node.setNodeOutputInvokers(new ArrayList<>(candidates));
                        node.setRouterMessage(result.getMessage());
                        lastNode = node;
                    }
                    if (candidates.isEmpty() || !result.isNeedContinueRoute()) {
                        break;
                    }
                }
            }
            return finishPreSelection(url, availableInvokers, invocation, candidates, lastNode);
        } finally {
            if (previousContext == null) {
                invocation.getAttributes().remove(preRoutingContextKey);
            } else {
                invocation.put(preRoutingContextKey, previousContext);
            }
        }
    }

    private List<Invoker<T>> finishPreSelection(
            URL url,
            BitList<Invoker<T>> availableInvokers,
            Invocation invocation,
            List<Invoker<T>> candidates,
            RouterSnapshotNode<T> lastNode) {
        if (lastNode == null) {
            if (candidates.isEmpty()) {
                printRouterSnapshot(url, availableInvokers, invocation);
            }
        } else {
            for (RouterSnapshotNode<T> node = lastNode; node != null; node = node.getParentNode()) {
                node.setChainOutputInvokers(new ArrayList<>(candidates));
            }
        }
        return candidates;
    }

    private static boolean isIdentitySubset(List<?> input, List<?> result) {
        java.util.IdentityHashMap<Object, Boolean> remaining = new java.util.IdentityHashMap<>();
        for (Object invoker : input) {
            remaining.put(invoker, Boolean.TRUE);
        }
        for (Object invoker : result) {
            if (remaining.remove(invoker) == null) {
                return false;
            }
        }
        return true;
    }

    private final class PreRoutingContext {
        private final List<PreRoutingRouter> validators = new ArrayList<>();
        private List<Invoker<T>> previous = Collections.emptyList();
        private RuntimeException conflict;

        private void validate(List<Invoker<T>> result, URL url, Invocation invocation, String routerName) {
            if (conflict != null) {
                throw conflict;
            }
            try {
                for (PreRoutingRouter validator : validators) {
                    validator.validateCandidates(previous, result, url, invocation, routerName);
                }
            } catch (RuntimeException error) {
                // Some custom state routers catch downstream failures and restore their original input.
                // A rejected governance boundary must remain rejected even if such a router catches it.
                conflict = error;
                throw error;
            }
            previous = new ArrayList<>(result);
        }
    }

    /** Check before the next state router and again on unwind (custom routers may restore a subset). */
    private final class CandidateGuard implements StateRouter<T> {
        private final String previousRouter;
        private final StateRouter<T> delegate;

        private CandidateGuard(String previousRouter, StateRouter<T> delegate) {
            this.previousRouter = previousRouter;
            this.delegate = delegate;
        }

        @Override
        public BitList<Invoker<T>> route(
                BitList<Invoker<T>> candidates,
                URL url,
                Invocation invocation,
                boolean snapshot,
                Holder<RouterSnapshotNode<T>> holder) {
            PreRoutingContext context = (PreRoutingContext) invocation.get(preRoutingContextKey);
            if (context != null) {
                context.validate(candidates, url, invocation, previousRouter);
            }
            BitList<Invoker<T>> result = delegate.route(candidates, url, invocation, snapshot, holder);
            if (context != null) {
                context.validate(result, url, invocation, delegate.getClass().getSimpleName());
            }
            return result;
        }

        @Override
        public URL getUrl() {
            return delegate.getUrl();
        }

        @Override
        public boolean isRuntime() {
            return delegate.isRuntime();
        }

        @Override
        public boolean isForce() {
            return delegate.isForce();
        }

        @Override
        public void notify(BitList<Invoker<T>> candidates) {
            delegate.notify(candidates);
        }

        @Override
        public String buildSnapshot() {
            return delegate.buildSnapshot();
        }

        @Override
        public void setNextRouter(StateRouter<T> nextRouter) {
            delegate.setNextRouter(nextRouter);
        }
    }

    private void logRouterSnapshot(URL url, Invocation invocation, RouterSnapshotNode<T> snapshotNode) {
        if (snapshotNode.getChainOutputInvokers() == null
                || snapshotNode.getChainOutputInvokers().isEmpty()) {
            if (logger.isWarnEnabled()) {
                String message = "No provider available after route for the service " + url.getServiceKey()
                        + " from registry " + url.getAddress()
                        + " on the consumer " + NetUtils.getLocalHost()
                        + " using the dubbo version " + Version.getVersion() + ". Router snapshot is below: \n"
                        + snapshotNode.toString();
                if (routerSnapshotSwitcher.isEnable()) {
                    routerSnapshotSwitcher.setSnapshot(message);
                }
                logger.warn(
                        CLUSTER_NO_VALID_PROVIDER, "No provider available after route for the service", "", message);
            }
        } else {
            if (logger.isInfoEnabled()) {
                String message = "Router snapshot service " + url.getServiceKey()
                        + " from registry " + url.getAddress()
                        + " on the consumer " + NetUtils.getLocalHost()
                        + " using the dubbo version " + Version.getVersion() + " is below: \n"
                        + snapshotNode.toString();
                if (routerSnapshotSwitcher.isEnable()) {
                    routerSnapshotSwitcher.setSnapshot(message);
                }
                logger.info(message);
            }
        }
    }

    /**
     * Notify router chain of the initial addresses from registry at the first time.
     * Notify whenever addresses in registry change.
     */
    public void setInvokers(BitList<Invoker<T>> invokers) {
        this.invokers = (invokers == null ? BitList.emptyList() : invokers);
        routers.forEach(router -> router.notify(this.invokers));
        stateRouters.forEach(router -> router.notify(this.invokers));
    }

    /**
     * for uts only
     */
    @Deprecated
    public void setHeadStateRouter(StateRouter<T> headStateRouter) {
        this.headStateRouter = headStateRouter;
    }

    /**
     * for uts only
     */
    @Deprecated
    public List<StateRouter<T>> getStateRouters() {
        return stateRouters;
    }

    public ReadWriteLock getLock() {
        return lock;
    }

    public void destroy() {
        invokers = BitList.emptyList();
        for (Router router : routers) {
            try {
                router.stop();
            } catch (Exception e) {
                logger.error(
                        CLUSTER_FAILED_STOP,
                        "route stop failed",
                        "",
                        "Error trying to stop router " + router.getClass(),
                        e);
            }
        }
        routers = Collections.emptyList();
        builtinRouters = Collections.emptyList();

        for (StateRouter<T> router : stateRouters) {
            try {
                router.stop();
            } catch (Exception e) {
                logger.error(
                        CLUSTER_FAILED_STOP,
                        "StateRouter stop failed",
                        "",
                        "Error trying to stop StateRouter " + router.getClass(),
                        e);
            }
        }
        stateRouters = Collections.emptyList();
        headStateRouter = TailStateRouter.getInstance();
    }
}

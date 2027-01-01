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
package org.apache.dubbo.rpc.cluster.directory;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.Version;
import org.apache.dubbo.common.config.Configuration;
import org.apache.dubbo.common.config.ConfigurationUtils;
import org.apache.dubbo.common.constants.LoggerCodeConstants;
import org.apache.dubbo.common.diagnostics.RegistryPushTrace;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.threadpool.manager.FrameworkExecutorRepository;
import org.apache.dubbo.common.utils.ConcurrentHashSet;
import org.apache.dubbo.common.utils.LockUtils;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.common.utils.StringUtils;
import org.apache.dubbo.metrics.event.MetricsEventBus;
import org.apache.dubbo.metrics.model.key.MetricsKey;
import org.apache.dubbo.metrics.registry.event.RegistryEvent;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.Router;
import org.apache.dubbo.rpc.cluster.RouterChain;
import org.apache.dubbo.rpc.cluster.SingleRouterChain;
import org.apache.dubbo.rpc.cluster.router.state.BitList;
import org.apache.dubbo.rpc.cluster.support.ClusterUtils;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;
import org.apache.dubbo.rpc.model.ApplicationModel;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Collectors;

import static org.apache.dubbo.common.constants.CommonConstants.CONSUMER;
import static org.apache.dubbo.common.constants.CommonConstants.DEFAULT_RECONNECT_TASK_PERIOD;
import static org.apache.dubbo.common.constants.CommonConstants.DEFAULT_RECONNECT_TASK_TRY_COUNT;
import static org.apache.dubbo.common.constants.CommonConstants.INTERFACE_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.MONITOR_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.PATH_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.PROTOCOL_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.RECONNECT_TASK_PERIOD;
import static org.apache.dubbo.common.constants.CommonConstants.RECONNECT_TASK_TRY_COUNT;
import static org.apache.dubbo.common.constants.CommonConstants.REGISTER_IP_KEY;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.CLUSTER_NO_VALID_PROVIDER;
import static org.apache.dubbo.common.utils.StringUtils.isNotEmpty;
import static org.apache.dubbo.rpc.cluster.Constants.CONSUMER_URL_KEY;
import static org.apache.dubbo.rpc.cluster.Constants.REFER_KEY;

/**
 * Abstract implementation of Directory: Invoker list returned from this Directory's list method have been filtered by Routers
 */
public abstract class AbstractDirectory<T> implements Directory<T> {

    // logger
    private static final ErrorTypeAwareLogger logger = LoggerFactory.getErrorTypeAwareLogger(AbstractDirectory.class);

    private final URL url;

    private volatile boolean destroyed = false;

    protected volatile URL consumerUrl;

    protected RouterChain<T> routerChain;

    protected final Map<String, String> queryMap;

    /**
     * Invokers initialized flag.
     */
    private volatile boolean invokersInitialized = false;

    /**
     * All invokers from registry
     */
    private volatile BitList<Invoker<T>> invokers = BitList.emptyList();

    /**
     * Valid Invoker. All invokers from registry exclude unavailable and disabled invokers.
     */
    private volatile BitList<Invoker<T>> validInvokers = BitList.emptyList();

    /**
     * Waiting to reconnect invokers.
     */
    protected volatile List<Invoker<T>> invokersToReconnect = new CopyOnWriteArrayList<>();

    /**
     * Disabled Invokers. Will not be recovered in reconnect task, but be recovered if registry remove it.
     */
    protected final Set<Invoker<T>> disabledInvokers = new ConcurrentHashSet<>();

    private final Semaphore checkConnectivityPermit = new Semaphore(1);

    private final ScheduledExecutorService connectivityExecutor;

    private volatile ScheduledFuture<?> connectivityCheckFuture;

    private final ReentrantReadWriteLock invokerRefreshLock = new ReentrantReadWriteLock(true);

    private final ReentrantReadWriteLock.ReadLock invokerRefreshReadLock = invokerRefreshLock.readLock();
    private final ReentrantReadWriteLock.WriteLock invokerRefreshWriteLock = invokerRefreshLock.writeLock();

    /**
     * The max count of invokers for each reconnect task select to try to reconnect.
     */
    private final int reconnectTaskTryCount;

    /**
     * The period of reconnect task if needed. (in ms)
     */
    private final int reconnectTaskPeriod;

    private ApplicationModel applicationModel;
    protected final DirectoryDiagnostics diagnostics;

    public AbstractDirectory(URL url) {
        this(url, null, false);
    }

    public AbstractDirectory(URL url, boolean isUrlFromRegistry) {
        this(url, null, isUrlFromRegistry);
    }

    public AbstractDirectory(URL url, RouterChain<T> routerChain, boolean isUrlFromRegistry) {
        if (url == null) {
            throw new IllegalArgumentException("url == null");
        }

        this.url = url.removeAttribute(REFER_KEY).removeAttribute(MONITOR_KEY);

        Map<String, String> queryMap;
        Object referParams = url.getAttribute(REFER_KEY);
        if (referParams instanceof Map) {
            queryMap = (Map<String, String>) referParams;
            this.consumerUrl = (URL) url.getAttribute(CONSUMER_URL_KEY);
        } else {
            queryMap = StringUtils.parseQueryString(url.getParameterAndDecoded(REFER_KEY));
        }

        // remove some local only parameters
        applicationModel = url.getOrDefaultApplicationModel();
        this.queryMap =
                applicationModel.getBeanFactory().getBean(ClusterUtils.class).mergeLocalParams(queryMap);

        if (consumerUrl == null) {
            String host =
                    isNotEmpty(queryMap.get(REGISTER_IP_KEY)) ? queryMap.get(REGISTER_IP_KEY) : this.url.getHost();
            String path = isNotEmpty(queryMap.get(PATH_KEY)) ? queryMap.get(PATH_KEY) : queryMap.get(INTERFACE_KEY);
            String consumedProtocol = isNotEmpty(queryMap.get(PROTOCOL_KEY)) ? queryMap.get(PROTOCOL_KEY) : CONSUMER;

            URL consumerUrlFrom = this.url
                    .setHost(host)
                    .setPort(0)
                    .setProtocol(consumedProtocol)
                    .setPath(path);
            if (isUrlFromRegistry) {
                // reserve parameters if url is already a consumer url
                consumerUrlFrom = consumerUrlFrom.clearParameters();
            }
            this.consumerUrl = consumerUrlFrom.addParameters(queryMap);
        }

        this.connectivityExecutor = applicationModel
                .getFrameworkModel()
                .getBeanFactory()
                .getBean(FrameworkExecutorRepository.class)
                .getConnectivityScheduledExecutor();
        Configuration configuration = ConfigurationUtils.getGlobalConfiguration(url.getOrDefaultModuleModel());
        this.reconnectTaskTryCount = configuration.getInt(RECONNECT_TASK_TRY_COUNT, DEFAULT_RECONNECT_TASK_TRY_COUNT);
        this.reconnectTaskPeriod = configuration.getInt(RECONNECT_TASK_PERIOD, DEFAULT_RECONNECT_TASK_PERIOD);
        setRouterChain(routerChain);
        diagnostics = new DirectoryDiagnostics(this.url, this.consumerUrl);
    }

    @Override
    public List<Invoker<T>> list(Invocation invocation) throws RpcException {
        if (destroyed) {
            throw new RpcException(
                    "Directory of type " + this.getClass().getSimpleName() + " already destroyed for service "
                            + getConsumerUrl().getServiceKey() + " from registry "
                            + getUrl().removeParameters("accessKey", "secretKey"));
        }

        BitList<Invoker<T>> availableInvokers;
        SingleRouterChain<T> singleChain = null;
        try {
            if (routerChain != null) {
                routerChain.getLock().readLock().lock();
            }
            boolean lockAcquired = false;
            try {
                if (!invokerRefreshReadLock.tryLock(LockUtils.DEFAULT_TIMEOUT, TimeUnit.MILLISECONDS)) {
                    throw new RpcException(
                            "Failed to acquire read lock on invokerRefreshLock within timeout. " + "Timeout: "
                                    + LockUtils.DEFAULT_TIMEOUT + "ms, " + "Lock state: [readLockHeld="
                                    + invokerRefreshLock.getReadLockCount() + ", writeLockHeld="
                                    + invokerRefreshLock.isWriteLocked() + ", writeLockHeldByCurrentThread="
                                    + invokerRefreshLock.isWriteLockedByCurrentThread() + "], Service: "
                                    + getConsumerUrl().getServiceKey());
                }
                lockAcquired = true;
                // use clone to avoid being modified at doList().
                if (invokersInitialized) {
                    availableInvokers = validInvokers.clone();
                } else {
                    availableInvokers = invokers.clone();
                }
                RpcDiagnostics.Call diagnosticCall = RpcDiagnostics.call(invocation);
                if (diagnosticCall != null) {
                    diagnosticCall.directory(
                            diagnostics.getId(),
                            diagnostics.getAppliedVersion(),
                            invokers.size(),
                            availableInvokers.size());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RpcException(
                        "Interrupted while acquiring read lock for invoker access, cause: " + e.getMessage(), e);
            } finally {
                if (lockAcquired) {
                    invokerRefreshReadLock.unlock();
                }
            }

            if (routerChain != null) {
                singleChain = routerChain.getSingleChain(getConsumerUrl(), availableInvokers, invocation);
                singleChain.getLock().readLock().lock();
            }
            List<Invoker<T>> routedResult = doList(singleChain, availableInvokers, invocation);
            if (routedResult.isEmpty()) {
                // 2-2 - No provider available.

                logger.warn(
                        CLUSTER_NO_VALID_PROVIDER,
                        "provider server or registry center crashed",
                        "",
                        "No provider available after connectivity filter for the service "
                                + getConsumerUrl().getServiceKey()
                                + " All routed invokers' size: " + routedResult.size()
                                + " from registry " + this
                                + " on the consumer " + NetUtils.getLocalHost()
                                + " using the dubbo version " + Version.getVersion() + ".");
            }
            return Collections.unmodifiableList(routedResult);
        } finally {
            if (singleChain != null) {
                singleChain.getLock().readLock().unlock();
            }
            if (routerChain != null) {
                routerChain.getLock().readLock().unlock();
            }
        }
    }

    @Override
    public URL getUrl() {
        return url;
    }

    public RouterChain<T> getRouterChain() {
        return routerChain;
    }

    public void setRouterChain(RouterChain<T> routerChain) {
        this.routerChain = routerChain;
    }

    protected void addRouters(List<Router> routers) {
        routers = routers == null ? Collections.emptyList() : routers;
        routerChain.addRouters(routers);
    }

    public URL getConsumerUrl() {
        return consumerUrl;
    }

    public void setConsumerUrl(URL consumerUrl) {
        this.consumerUrl = consumerUrl;
    }

    @Override
    public boolean isDestroyed() {
        return destroyed;
    }

    @Override
    public void destroy() {
        destroyed = true;
        destroyInvokers();
        invokersToReconnect.clear();
        disabledInvokers.clear();
        diagnostics.destroy();
    }

    @Override
    public void discordAddresses() {
        // do nothing by default
    }

    @Override
    public void addInvalidateInvoker(Invoker<T> invoker) {
        LockUtils.safeLock(invokerRefreshWriteLock, LockUtils.DEFAULT_TIMEOUT, () -> {
            // 1. remove this invoker from validInvokers list, this invoker will not be listed in the next time
            if (removeValidInvoker(invoker)) {
                // 2. add this invoker to reconnect list
                invokersToReconnect.add(invoker);
                diagnostics.counts(
                        invokers.size(),
                        validInvokers.size(),
                        disabledInvokers.size(),
                        invokersToReconnect.size(),
                        "CONNECTIVITY_LOST");
                // 3. try start check connectivity task
                checkConnectivity();

                logger.info("The invoker " + invoker.getUrl()
                        + " has been added to invalidate list due to connectivity problem. "
                        + "Will trying to reconnect to it in the background.");
            }
        });
    }

    public void checkConnectivity() {
        // try to submit task, to ensure there is only one task at most for each directory
        if (checkConnectivityPermit.tryAcquire()) {
            this.connectivityCheckFuture = connectivityExecutor.schedule(
                    () -> {
                        try {
                            if (isDestroyed()) {
                                return;
                            }
                            RpcContext.getServiceContext().setConsumerUrl(getConsumerUrl());
                            List<Invoker<T>> needDeleteList = new ArrayList<>();
                            List<Invoker<T>> invokersToTry = new ArrayList<>();

                            // 1. pick invokers from invokersToReconnect
                            // limit max reconnectTaskTryCount, prevent this task hang up all the connectivityExecutor
                            // for long time
                            LockUtils.safeLock(invokerRefreshWriteLock, LockUtils.DEFAULT_TIMEOUT, () -> {
                                if (invokersToReconnect.size() < reconnectTaskTryCount) {
                                    invokersToTry.addAll(invokersToReconnect);
                                } else {
                                    for (int i = 0; i < reconnectTaskTryCount; i++) {
                                        Invoker<T> tInvoker = invokersToReconnect.get(
                                                ThreadLocalRandom.current().nextInt(invokersToReconnect.size()));
                                        if (!invokersToTry.contains(tInvoker)) {
                                            // ignore if is selected, invokersToTry's size is always smaller than
                                            // reconnectTaskTryCount + 1
                                            invokersToTry.add(tInvoker);
                                        }
                                    }
                                }
                            });

                            // 2. try to check the invoker's status
                            for (Invoker<T> invoker : invokersToTry) {
                                AtomicBoolean invokerExist = new AtomicBoolean(false);
                                LockUtils.safeLock(invokerRefreshWriteLock, LockUtils.DEFAULT_TIMEOUT, () -> {
                                    invokerExist.set(invokers.contains(invoker));
                                });
                                // Should not lock here, `invoker.isAvailable` may need some time to check
                                if (invokerExist.get()) {
                                    if (invoker.isAvailable()) {
                                        needDeleteList.add(invoker);
                                    }
                                } else {
                                    needDeleteList.add(invoker);
                                }
                            }

                            // 3. recover valid invoker
                            LockUtils.safeLock(invokerRefreshWriteLock, LockUtils.DEFAULT_TIMEOUT, () -> {
                                for (Invoker<T> tInvoker : needDeleteList) {
                                    if (invokers.contains(tInvoker)) {
                                        addValidInvoker(tInvoker);
                                        logger.info("Recover service address: " + tInvoker.getUrl()
                                                + "  from invalid list.");
                                    } else {
                                        logger.info(
                                                "The invoker " + tInvoker.getUrl()
                                                        + " has been removed from invokers list. Will remove it in reconnect list.");
                                    }
                                    invokersToReconnect.remove(tInvoker);
                                }
                            });
                        } catch (Throwable t) {
                            logger.error(
                                    LoggerCodeConstants.INTERNAL_ERROR,
                                    "",
                                    "",
                                    "Error occurred when check connectivity. ",
                                    t);
                        } finally {
                            checkConnectivityPermit.release();
                        }

                        // 4. submit new task if it has more to recover
                        LockUtils.safeLock(invokerRefreshWriteLock, LockUtils.DEFAULT_TIMEOUT, () -> {
                            if (!invokersToReconnect.isEmpty()) {
                                checkConnectivity();
                            }
                        });
                        diagnostics.counts(
                                invokers.size(),
                                validInvokers.size(),
                                disabledInvokers.size(),
                                invokersToReconnect.size(),
                                "CONNECTIVITY_CHECK");
                        MetricsEventBus.publish(RegistryEvent.refreshDirectoryEvent(
                                applicationModel, getSummary(), getDirectoryMeta()));
                    },
                    reconnectTaskPeriod,
                    TimeUnit.MILLISECONDS);
        }
        MetricsEventBus.publish(
                RegistryEvent.refreshDirectoryEvent(applicationModel, getSummary(), getDirectoryMeta()));
    }

    /**
     * Refresh invokers from total invokers
     * 1. all the invokers in need to reconnect list should be removed in the valid invokers list
     * 2. all the invokers in disabled invokers list should be removed in the valid invokers list
     * 3. all the invokers disappeared from total invokers should be removed in the need to reconnect list
     * 4. all the invokers disappeared from total invokers should be removed in the disabled invokers list
     */
    public void refreshInvoker() {
        LockUtils.safeLock(invokerRefreshWriteLock, LockUtils.DEFAULT_TIMEOUT, () -> {
            if (invokersInitialized) {
                refreshInvokerInternal();
            }
        });
        MetricsEventBus.publish(
                RegistryEvent.refreshDirectoryEvent(applicationModel, getSummary(), getDirectoryMeta()));
    }

    protected Map<String, String> getDirectoryMeta() {
        return Collections.emptyMap();
    }

    private void refreshInvokerInternal() {
        BitList<Invoker<T>> copiedInvokers = invokers.clone();
        refreshInvokers(copiedInvokers, invokersToReconnect);
        refreshInvokers(copiedInvokers, disabledInvokers);
        validInvokers = copiedInvokers;
    }

    private void refreshInvokers(BitList<Invoker<T>> targetInvokers, Collection<Invoker<T>> invokersToRemove) {
        List<Invoker<T>> needToRemove = new LinkedList<>();
        for (Invoker<T> tInvoker : invokersToRemove) {
            if (targetInvokers.contains(tInvoker)) {
                targetInvokers.remove(tInvoker);
            } else {
                needToRemove.add(tInvoker);
            }
        }
        invokersToRemove.removeAll(needToRemove);
    }

    @Override
    public void addDisabledInvoker(Invoker<T> invoker) {
        LockUtils.safeLock(invokerRefreshWriteLock, LockUtils.DEFAULT_TIMEOUT, () -> {
            if (invokers.contains(invoker)) {
                disabledInvokers.add(invoker);
                removeValidInvoker(invoker);
                logger.info("Disable service address: " + invoker.getUrl() + ".");
            }
        });
        MetricsEventBus.publish(
                RegistryEvent.refreshDirectoryEvent(applicationModel, getSummary(), getDirectoryMeta()));
    }

    @Override
    public void recoverDisabledInvoker(Invoker<T> invoker) {
        LockUtils.safeLock(invokerRefreshWriteLock, LockUtils.DEFAULT_TIMEOUT, () -> {
            if (disabledInvokers.remove(invoker)) {
                try {
                    addValidInvoker(invoker);
                    logger.info("Recover service address: " + invoker.getUrl() + "  from disabled list.");
                } catch (Throwable ignore) {

                }
            }
        });
        MetricsEventBus.publish(
                RegistryEvent.refreshDirectoryEvent(applicationModel, getSummary(), getDirectoryMeta()));
    }

    protected final void refreshRouter(BitList<Invoker<T>> newlyInvokers, Runnable switchAction) {
        try {
            long version = diagnostics.getCandidateVersion();
            RegistryPushTrace trace = RegistryPushTrace.current();
            String service = trace == null ? null : getConsumerUrl().getServiceKey();
            routerChain.setInvokers(newlyInvokers.clone(), () -> {
                switchAction.run();
                diagnostics.applied(
                        version,
                        newlyInvokers.size(),
                        newlyInvokers.isEmpty() ? 0 : validInvokers.size(),
                        newlyInvokers.isEmpty() ? 0 : disabledInvokers.size(),
                        newlyInvokers.isEmpty() ? 0 : invokersToReconnect.size(),
                        newlyInvokers.isEmpty() ? "EXPLICIT_EMPTY" : "ADDRESS_UPDATE");
                if (trace != null) {
                    trace.record(
                            "invoker.publish",
                            "success",
                            "",
                            RpcDiagnostics.fields(
                                    "service", service, "publishedVersion", version, "invokers", newlyInvokers.size()));
                }
            });
        } catch (Throwable t) {
            diagnostics.rejected("ROUTER_REFRESH_FAILED", newlyInvokers.size());
            logger.error(
                    LoggerCodeConstants.INTERNAL_ERROR,
                    "",
                    "",
                    "Error occurred when refreshing router chain. " + "The addresses from notification: "
                            + newlyInvokers.stream()
                                    .map(Invoker::getUrl)
                                    .map(URL::getAddress)
                                    .collect(Collectors.joining(", ")),
                    t);

            throw t;
        }
    }

    /**
     * for ut only
     */
    @Deprecated
    public Semaphore getCheckConnectivityPermit() {
        return checkConnectivityPermit;
    }

    /**
     * for ut only
     */
    @Deprecated
    public ScheduledFuture<?> getConnectivityCheckFuture() {
        return connectivityCheckFuture;
    }

    public BitList<Invoker<T>> getInvokers() {
        // return clone to avoid being modified.
        return invokers.clone();
    }

    public BitList<Invoker<T>> getValidInvokers() {
        // return clone to avoid being modified.
        return validInvokers.clone();
    }

    public List<Invoker<T>> getInvokersToReconnect() {
        return invokersToReconnect;
    }

    public Set<Invoker<T>> getDisabledInvokers() {
        return disabledInvokers;
    }

    protected void setInvokers(BitList<Invoker<T>> invokers) {
        LockUtils.safeLock(invokerRefreshWriteLock, LockUtils.DEFAULT_TIMEOUT, () -> {
            this.invokers = invokers;
            refreshInvokerInternal();
            this.invokersInitialized = true;
        });

        MetricsEventBus.publish(
                RegistryEvent.refreshDirectoryEvent(applicationModel, getSummary(), getDirectoryMeta()));
    }

    protected void destroyInvokers() {
        // set empty instead of clearing to support concurrent access.
        LockUtils.safeLock(invokerRefreshWriteLock, LockUtils.DEFAULT_TIMEOUT, () -> {
            this.invokers = BitList.emptyList();
            this.validInvokers = BitList.emptyList();
            this.invokersInitialized = false;
        });
    }

    private boolean addValidInvoker(Invoker<T> invoker) {
        AtomicBoolean result = new AtomicBoolean(false);
        LockUtils.safeLock(invokerRefreshWriteLock, LockUtils.DEFAULT_TIMEOUT, () -> {
            result.set(this.validInvokers.add(invoker));
        });
        MetricsEventBus.publish(
                RegistryEvent.refreshDirectoryEvent(applicationModel, getSummary(), getDirectoryMeta()));
        diagnostics.counts(
                invokers.size(),
                validInvokers.size(),
                disabledInvokers.size(),
                invokersToReconnect.size(),
                "CONNECTIVITY_RECOVERED");
        return result.get();
    }

    private boolean removeValidInvoker(Invoker<T> invoker) {
        AtomicBoolean result = new AtomicBoolean(false);
        LockUtils.safeLock(invokerRefreshWriteLock, LockUtils.DEFAULT_TIMEOUT, () -> {
            result.set(this.validInvokers.remove(invoker));
        });
        MetricsEventBus.publish(
                RegistryEvent.refreshDirectoryEvent(applicationModel, getSummary(), getDirectoryMeta()));
        diagnostics.counts(
                invokers.size(),
                validInvokers.size(),
                disabledInvokers.size(),
                invokersToReconnect.size(),
                "CONNECTIVITY_OR_DISABLED");
        return result.get();
    }

    public DirectoryDiagnostics getDiagnostics() {
        return diagnostics;
    }

    protected abstract List<Invoker<T>> doList(
            SingleRouterChain<T> singleRouterChain, BitList<Invoker<T>> invokers, Invocation invocation)
            throws RpcException;

    protected String joinValidInvokerAddresses() {
        BitList<Invoker<T>> validInvokers = getValidInvokers().clone();
        if (validInvokers.isEmpty()) {
            return "empty";
        }
        return validInvokers.stream()
                .limit(5)
                .map(Invoker::getUrl)
                .map(URL::getAddress)
                .collect(Collectors.joining(","));
    }

    private Map<MetricsKey, Map<String, Integer>> getSummary() {
        Map<MetricsKey, Map<String, Integer>> summaryMap = new HashMap<>();

        summaryMap.put(MetricsKey.DIRECTORY_METRIC_NUM_VALID, groupByServiceKey(getValidInvokers()));
        summaryMap.put(MetricsKey.DIRECTORY_METRIC_NUM_DISABLE, groupByServiceKey(getDisabledInvokers()));
        summaryMap.put(MetricsKey.DIRECTORY_METRIC_NUM_TO_RECONNECT, groupByServiceKey(getInvokersToReconnect()));
        summaryMap.put(MetricsKey.DIRECTORY_METRIC_NUM_ALL, groupByServiceKey(getInvokers()));
        return summaryMap;
    }

    private Map<String, Integer> groupByServiceKey(Collection<Invoker<T>> invokers) {
        return Collections.singletonMap(getConsumerUrl().getServiceKey(), invokers.size());
    }

    @Override
    public String toString() {
        return "Directory(" + "invokers: "
                + invokers.size() + "["
                + invokers.stream()
                        .map(Invoker::getUrl)
                        .map(URL::getAddress)
                        .limit(3)
                        .collect(Collectors.joining(", "))
                + "]" + ", validInvokers: "
                + validInvokers.size() + "["
                + validInvokers.stream()
                        .map(Invoker::getUrl)
                        .map(URL::getAddress)
                        .limit(3)
                        .collect(Collectors.joining(", "))
                + "]" + ", invokersToReconnect: "
                + invokersToReconnect.size() + "["
                + invokersToReconnect.stream()
                        .map(Invoker::getUrl)
                        .map(URL::getAddress)
                        .limit(3)
                        .collect(Collectors.joining(", "))
                + "]" + ')';
    }
}

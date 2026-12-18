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
package org.apache.dubbo.registry.client;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.constants.RegistryConstants;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.utils.CollectionUtils;
import org.apache.dubbo.common.utils.ConcurrentHashMapUtils;
import org.apache.dubbo.common.utils.ConcurrentHashSet;
import org.apache.dubbo.metadata.AbstractServiceNameMapping;
import org.apache.dubbo.metadata.MappingChangedEvent;
import org.apache.dubbo.metadata.MappingListener;
import org.apache.dubbo.metadata.ServiceNameMapping;
import org.apache.dubbo.metrics.event.MetricsEventBus;
import org.apache.dubbo.metrics.registry.event.RegistryEvent;
import org.apache.dubbo.registry.NotifyListener;
import org.apache.dubbo.registry.client.event.ServiceInstancesChangedEvent;
import org.apache.dubbo.registry.client.event.listener.ServiceInstancesChangedListener;
import org.apache.dubbo.registry.support.FailbackRegistry;
import org.apache.dubbo.registry.support.RegistryDiagnostics;
import org.apache.dubbo.rpc.diagnostics.RpcDiagnostics;
import org.apache.dubbo.rpc.model.ApplicationModel;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import static org.apache.dubbo.common.constants.CommonConstants.CHECK_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.INTERFACE_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.PROVIDER_SIDE;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.INTERNAL_ERROR;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.REGISTRY_FAILED_NOTIFY_EVENT;
import static org.apache.dubbo.common.constants.RegistryConstants.REGISTRY_CLUSTER_KEY;
import static org.apache.dubbo.common.constants.RegistryConstants.REGISTRY_TYPE_KEY;
import static org.apache.dubbo.common.constants.RegistryConstants.SERVICE_REGISTRY_TYPE;
import static org.apache.dubbo.common.function.ThrowableAction.execute;
import static org.apache.dubbo.common.utils.CollectionUtils.toTreeSet;
import static org.apache.dubbo.metadata.ServiceNameMapping.toStringKeys;
import static org.apache.dubbo.registry.client.ServiceDiscoveryFactory.getExtension;

/**
 * TODO, this bridge implementation is not necessary now, protocol can interact with service discovery directly.
 * <p>
 * ServiceDiscoveryRegistry is a very special Registry implementation, which is used to bridge the old interface-level service discovery model
 * with the new service discovery model introduced in 3.0 in a compatible manner.
 * <p>
 * It fully complies with the extension specification of the Registry SPI, but is different from the specific implementation of zookeeper and Nacos,
 * because it does not interact with any real third-party registry, but only with the relevant components of ServiceDiscovery in the process.
 * In short, it bridges the old interface model and the new service discovery model:
 * <p>
 * - register() aggregates interface level data into MetadataInfo by mainly interacting with MetadataService.
 * - subscribe() triggers the whole subscribe process of the application level service discovery model.
 * - Maps interface to applications depending on ServiceNameMapping.
 * - Starts the new service discovery listener (InstanceListener) and makes NotifierListeners part of the InstanceListener.
 */
public class ServiceDiscoveryRegistry extends FailbackRegistry {

    protected final ErrorTypeAwareLogger logger = LoggerFactory.getErrorTypeAwareLogger(getClass());

    private final ServiceDiscovery serviceDiscovery;

    private final AbstractServiceNameMapping serviceNameMapping;

    /* apps - listener */
    private final Map<String, ServiceInstancesChangedListener> serviceListeners = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<MappingListener>> mappingListeners = new ConcurrentHashMap<>();
    /* This lock has the same scope and lifecycle as its corresponding instance listener.
    It's used to make sure that only one interface mapping to the same app list can do subscribe or unsubscribe at the same moment.
    And the lock should be destroyed when listener destroying its corresponding instance listener.
    * */
    private final ConcurrentMap<String, Lock> appSubscriptionLocks = new ConcurrentHashMap<>();

    public ServiceDiscoveryRegistry(URL registryURL, ApplicationModel applicationModel) {
        super(registryURL);
        this.serviceDiscovery = createServiceDiscovery(registryURL);
        this.serviceNameMapping =
                (AbstractServiceNameMapping) ServiceNameMapping.getDefaultExtension(registryURL.getScopeModel());
        super.applicationModel = applicationModel;
    }

    // Currently, for test purpose
    protected ServiceDiscoveryRegistry(
            URL registryURL, ServiceDiscovery serviceDiscovery, ServiceNameMapping serviceNameMapping) {
        super(registryURL);
        this.serviceDiscovery = serviceDiscovery;
        this.serviceNameMapping = (AbstractServiceNameMapping) serviceNameMapping;
    }

    public ServiceDiscovery getServiceDiscovery() {
        return serviceDiscovery;
    }

    /**
     * Create the {@link ServiceDiscovery} from the registry {@link URL}
     *
     * @param registryURL the {@link URL} to connect the registry
     * @return non-null
     */
    protected ServiceDiscovery createServiceDiscovery(URL registryURL) {
        return getServiceDiscovery(registryURL
                .addParameter(INTERFACE_KEY, ServiceDiscovery.class.getName())
                .removeParameter(REGISTRY_TYPE_KEY));
    }

    /**
     * Get the instance {@link ServiceDiscovery} from the registry {@link URL} using
     * {@link ServiceDiscoveryFactory} SPI
     *
     * @param registryURL the {@link URL} to connect the registry
     * @return
     */
    private ServiceDiscovery getServiceDiscovery(URL registryURL) {
        ServiceDiscoveryFactory factory = getExtension(registryURL);
        return factory.getServiceDiscovery(registryURL);
    }

    @Override
    protected boolean shouldRegister(URL providerURL) {

        String side = providerURL.getSide();

        boolean should = PROVIDER_SIDE.equals(side); // Only register the Provider.

        if (!should && logger.isDebugEnabled()) {
            logger.debug(String.format("The URL[%s] should not be registered.", providerURL));
        }

        if (!acceptable(providerURL)) {
            logger.info("URL " + providerURL + " will not be registered to Registry. Registry " + this.getUrl()
                    + " does not accept service of this protocol type.");
            return false;
        }

        return should;
    }

    protected boolean shouldSubscribe(URL subscribedURL) {
        return !shouldRegister(subscribedURL);
    }

    @Override
    public final void register(URL url) {
        if (!shouldRegister(url)) { // Should Not Register
            return;
        }
        doRegister(url);
    }

    @Override
    public void doRegister(URL url) {
        // fixme, add registry-cluster is not necessary anymore
        url = addRegistryClusterKey(url);
        serviceDiscovery.register(url);
        RegistryDiagnostics.record(
                getUrl(),
                url,
                "service.aggregate",
                "success",
                "",
                RpcDiagnostics.fields("remoteAccepted", false, "scope", "local-application-metadata"));
    }

    @Override
    public final void unregister(URL url) {
        if (!shouldRegister(url)) {
            return;
        }
        doUnregister(url);
    }

    @Override
    public void doUnregister(URL url) {
        // fixme, add registry-cluster is not necessary anymore
        url = addRegistryClusterKey(url);
        serviceDiscovery.unregister(url);
    }

    @Override
    public final void subscribe(URL url, NotifyListener listener) {
        if (!shouldSubscribe(url)) { // Should Not Subscribe
            return;
        }
        url = addRegistryClusterKey(url);
        super.subscribe(url, listener);
    }

    @Override
    public void doSubscribe(URL url, NotifyListener listener) {
        url = addRegistryClusterKey(url);

        serviceDiscovery.subscribe(url, listener);

        Set<String> mappingByUrl = ServiceNameMapping.getMappingByUrl(url);
        String mappingSource = mappingByUrl == null ? "mapping-listener" : "explicit-url";

        String key = ServiceNameMapping.buildMappingKey(url);

        if (mappingByUrl == null) {
            Lock mappingLock = serviceNameMapping.getMappingLock(key);
            try {
                mappingLock.lock();
                mappingByUrl = serviceNameMapping.getMapping(url);
                try {
                    DefaultMappingListener mappingListener = findMappingListener(url, listener);
                    if (mappingListener == null) {
                        mappingListener = new DefaultMappingListener(url, mappingByUrl, listener);
                        mappingByUrl = serviceNameMapping.getAndListen(this.getUrl(), url, mappingListener);
                        // update the initial mapping apps we started to listen, to make sure it reflects the real value
                        // used do subscription before any event.
                        // it's protected by the mapping lock, so it won't override the event value.
                        mappingListener.updateInitialApps(mappingByUrl);
                        synchronized (mappingListeners) {
                            ConcurrentHashMapUtils.computeIfAbsent(
                                            mappingListeners,
                                            url.getProtocolServiceKey(),
                                            (k) -> new ConcurrentHashSet<>())
                                    .add(mappingListener);
                        }
                    } else if (CollectionUtils.isEmpty(mappingByUrl)) {
                        mappingByUrl = serviceNameMapping.getAndListen(this.getUrl(), url, mappingListener);
                        mappingListener.updateInitialApps(mappingByUrl);
                    } else {
                        mappingListener.updateInitialApps(mappingByUrl);
                    }
                } catch (Exception e) {
                    RegistryDiagnostics.record(
                            getUrl(),
                            url,
                            "mapping.resolve",
                            "failure",
                            "MAPPING_UNAVAILABLE",
                            RpcDiagnostics.fields("exceptionType", e.getClass().getName(), "source", mappingSource));
                    logger.warn(
                            INTERNAL_ERROR,
                            "",
                            "",
                            "Cannot find app mapping for service " + url.getServiceInterface() + ", will not migrate.",
                            e);
                }

                if (CollectionUtils.isEmpty(mappingByUrl)) {
                    RegistryDiagnostics.record(
                            getUrl(),
                            url,
                            "mapping.resolve",
                            "pending",
                            "NO_MAPPING",
                            RpcDiagnostics.fields("applications", 0, "source", mappingSource));
                    logger.info(
                            "[METADATA_REGISTER] No interface-apps mapping found in local cache, stop subscribing, will automatically wait for mapping listener callback: "
                                    + url);
                    //                if (check) {
                    //                    throw new IllegalStateException("Should has at least one way to know which
                    // services this interface belongs to, subscription url: " + url);
                    //                }
                    return;
                }
            } finally {
                mappingLock.unlock();
            }
        }
        RegistryDiagnostics.record(
                getUrl(),
                url,
                "mapping.resolve",
                "success",
                "",
                RpcDiagnostics.fields(
                        "applications", mappingByUrl == null ? 0 : mappingByUrl.size(), "source", mappingSource));
        subscribeURLs(url, listener, mappingByUrl);
    }

    @Override
    public final void unsubscribe(URL url, NotifyListener listener) {
        if (!shouldSubscribe(url)) { // Should Not Subscribe
            return;
        }
        url = addRegistryClusterKey(url);
        super.unsubscribe(url, listener);
    }

    @Override
    public List<URL> getCacheUrls(URL url) {
        return Collections.emptyList();
    }

    private URL addRegistryClusterKey(URL url) {
        String registryCluster = serviceDiscovery.getUrl().getParameter(REGISTRY_CLUSTER_KEY);
        if (registryCluster != null && url.getParameter(REGISTRY_CLUSTER_KEY) == null) {
            url = url.addParameter(REGISTRY_CLUSTER_KEY, registryCluster);
        }
        return url;
    }

    @Override
    public void doUnsubscribe(URL url, NotifyListener listener) {
        // TODO: remove service name mapping listener
        serviceDiscovery.unsubscribe(url, listener);
        String protocolServiceKey = url.getProtocolServiceKey();
        Set<String> serviceNames = serviceNameMapping.getMapping(url);

        synchronized (mappingListeners) {
            Set<MappingListener> keyedListeners = mappingListeners.get(protocolServiceKey);
            if (keyedListeners != null) {
                List<MappingListener> matched = keyedListeners.stream()
                        .filter(mappingListener -> mappingListener instanceof DefaultMappingListener
                                && (Objects.equals(((DefaultMappingListener) mappingListener).getListener(), listener)))
                        .collect(Collectors.toList());
                for (MappingListener mappingListener : matched) {
                    serviceNameMapping.stopListen(url, mappingListener);
                    keyedListeners.remove(mappingListener);
                }
                if (keyedListeners.isEmpty()) {
                    mappingListeners.remove(protocolServiceKey, Collections.emptySet());
                }
            }
        }
        if (CollectionUtils.isNotEmpty(serviceNames)) {
            String serviceNamesKey = toStringKeys(serviceNames);
            Lock appSubscriptionLock = getAppSubscription(serviceNamesKey);
            try {
                appSubscriptionLock.lock();
                ServiceInstancesChangedListener instancesChangedListener = serviceListeners.get(serviceNamesKey);
                if (instancesChangedListener != null) {
                    instancesChangedListener.removeListener(url.getServiceKey(), listener);
                    if (!instancesChangedListener.hasListeners()) {
                        instancesChangedListener.destroy();
                        serviceListeners.remove(serviceNamesKey);
                        removeAppSubscriptionLock(serviceNamesKey);
                    }
                }
            } finally {
                appSubscriptionLock.unlock();
            }
        }
    }

    @Override
    public List<URL> lookup(URL url) {
        throw new UnsupportedOperationException("");
    }

    @Override
    public boolean isAvailable() {
        // serviceDiscovery isAvailable has a default method, which can be used as a reference when implementing
        return serviceDiscovery.isAvailable();
    }

    @Override
    public void destroy() {
        super.destroy();
        registryManager.removeDestroyedRegistry(this);
        // stop ServiceDiscovery
        execute(serviceDiscovery::destroy);
        // destroy all event listener
        for (ServiceInstancesChangedListener listener : serviceListeners.values()) {
            listener.destroy();
        }
        appSubscriptionLocks.clear();
        serviceListeners.clear();
        mappingListeners.clear();
    }

    @Override
    public boolean isServiceDiscovery() {
        return true;
    }

    protected void subscribeURLs(URL url, NotifyListener listener, Set<String> serviceNames) {
        RegistryDiagnostics.record(
                getUrl(),
                url,
                "instance.subscribe",
                "pending",
                "",
                RpcDiagnostics.fields("applications", serviceNames.size()));
        serviceNames = toTreeSet(serviceNames);
        String serviceNamesKey = toStringKeys(serviceNames);
        String serviceKey = url.getServiceKey();
        logger.info(
                String.format("Trying to subscribe from apps %s for service key %s, ", serviceNamesKey, serviceKey));

        // register ServiceInstancesChangedListener
        Lock appSubscriptionLock = getAppSubscription(serviceNamesKey);
        try {
            appSubscriptionLock.lock();
            ServiceInstancesChangedListener serviceInstancesChangedListener = serviceListeners.get(serviceNamesKey);
            if (serviceInstancesChangedListener == null) {
                serviceInstancesChangedListener = serviceDiscovery.createListener(serviceNames);
                serviceListeners.put(serviceNamesKey, serviceInstancesChangedListener);
                boolean initialized = false;
                try {
                    // Register the push callback BEFORE the initial pull, so any push arriving
                    // during or right after the pull is delivered to our listener instead of
                    // being swallowed by the discovery SDK's local cache. See DUBBO issue on
                    // "instance push loss during initial subscribe".
                    ServiceInstancesChangedListener listenerForRegister = serviceInstancesChangedListener;
                    String serviceDiscoveryName =
                            url.getParameter(RegistryConstants.REGISTRY_CLUSTER_KEY, url.getProtocol());
                    MetricsEventBus.post(
                            RegistryEvent.toSsEvent(
                                    url.getApplicationModel(),
                                    serviceKey,
                                    Collections.singletonList(serviceDiscoveryName)),
                            () -> {
                                serviceDiscovery.addServiceInstancesChangedListener(listenerForRegister);
                                return null;
                            });

                    for (String serviceName : serviceNames) {
                        // Hold the same intrinsic lock as ServiceInstancesChangedListener.doOnEvent()
                        // to serialize with any concurrent push callback. If a push has already
                        // populated this serviceName, treat push as authoritative and skip the pull —
                        // otherwise a stale pull result could overwrite fresher push data.
                        synchronized (serviceInstancesChangedListener) {
                            if (serviceInstancesChangedListener
                                    .getAllInstances()
                                    .containsKey(serviceName)) {
                                continue;
                            }
                            List<ServiceInstance> serviceInstances = serviceDiscovery.getInstances(serviceName);
                            if (CollectionUtils.isNotEmpty(serviceInstances)) {
                                serviceInstancesChangedListener.onEvent(
                                        new ServiceInstancesChangedEvent(serviceName, serviceInstances));
                            }
                        }
                    }
                    initialized = true;
                } finally {
                    if (!initialized) {
                        serviceListeners.remove(serviceNamesKey, serviceInstancesChangedListener);
                        serviceInstancesChangedListener.destroy();
                    }
                }
            }

            if (!serviceInstancesChangedListener.isDestroyed()) {
                listener.addServiceListener(serviceInstancesChangedListener);
                serviceInstancesChangedListener.addListenerAndNotify(url, listener);
            } else {
                logger.info(String.format("Listener of %s has been destroyed by another thread.", serviceNamesKey));
                serviceListeners.remove(serviceNamesKey);
            }
        } finally {
            appSubscriptionLock.unlock();
        }
    }

    /**
     * Supports or not ?
     *
     * @param registryURL the {@link URL url} of registry
     * @return if supported, return <code>true</code>, or <code>false</code>
     */
    public static boolean supports(URL registryURL) {
        return SERVICE_REGISTRY_TYPE.equalsIgnoreCase(registryURL.getParameter(REGISTRY_TYPE_KEY));
    }

    public Map<String, ServiceInstancesChangedListener> getServiceListeners() {
        return serviceListeners;
    }

    private class DefaultMappingListener implements MappingListener {
        private final ErrorTypeAwareLogger logger = LoggerFactory.getErrorTypeAwareLogger(DefaultMappingListener.class);
        private final URL url;
        private final NotifyListener listener;
        private volatile Set<String> oldApps;
        private volatile boolean stopped;

        public DefaultMappingListener(URL subscribedURL, Set<String> serviceNames, NotifyListener listener) {
            this.url = subscribedURL;
            this.oldApps = serviceNames;
            this.listener = listener;
        }

        @Override
        public synchronized void onEvent(MappingChangedEvent event) {
            logger.info("Received mapping notification from meta server, " + event);

            if (stopped) {
                logger.warn(
                        INTERNAL_ERROR,
                        "",
                        "",
                        "Listener has been stopped, ignore mapping notification, check why listener is not removed.");
                return;
            }
            Set<String> newApps = event.getApps();
            Set<String> tempOldApps = oldApps;

            Lock mappingLock = serviceNameMapping.getMappingLock(event.getServiceKey());
            try {
                mappingLock.lock();
                if (CollectionUtils.isEmpty(newApps) || CollectionUtils.equals(newApps, tempOldApps)) {
                    return;
                }
                logger.info("Mapping of service " + event.getServiceKey() + "changed from " + tempOldApps + " to "
                        + newApps);

                if (CollectionUtils.isEmpty(tempOldApps) && !newApps.isEmpty()) {
                    serviceNameMapping.putCachedMapping(ServiceNameMapping.buildMappingKey(url), newApps);
                    subscribeURLsWithFailback(url, listener, newApps);
                    oldApps = newApps;
                    return;
                }

                for (String newAppName : newApps) {
                    if (!tempOldApps.contains(newAppName)) {
                        serviceNameMapping.removeCachedMapping(ServiceNameMapping.buildMappingKey(url));
                        serviceNameMapping.putCachedMapping(ServiceNameMapping.buildMappingKey(url), newApps);
                        // old instance listener related to old app list that needs to be destroyed after subscribe
                        // refresh.
                        ServiceInstancesChangedListener oldListener = listener.getServiceListener();
                        if (oldListener != null) {
                            String appKey = toStringKeys(toTreeSet(tempOldApps));
                            Lock appSubscriptionLock = getAppSubscription(appKey);
                            try {
                                appSubscriptionLock.lock();
                                oldListener.removeListener(url.getServiceKey(), listener);
                                if (!oldListener.hasListeners()) {
                                    oldListener.destroy();
                                    serviceListeners.remove(appKey);
                                    removeAppSubscriptionLock(appKey);
                                }
                            } finally {
                                appSubscriptionLock.unlock();
                            }
                        }

                        subscribeURLsWithFailback(url, listener, newApps);
                        oldApps = newApps;
                        return;
                    }
                }
            } finally {
                mappingLock.unlock();
            }
        }

        protected NotifyListener getListener() {
            return listener;
        }

        // writing of oldApps is protected by mapping lock to guarantee sequence consistency.
        public void updateInitialApps(Set<String> oldApps) {
            if (oldApps != null && !CollectionUtils.equals(oldApps, this.oldApps)) {
                this.oldApps = oldApps;
                logger.info("Update initial mapping apps from " + this.oldApps + " to " + oldApps);
            }
        }

        @Override
        public void stop() {
            stopped = true;
        }
    }

    private DefaultMappingListener findMappingListener(URL url, NotifyListener listener) {
        synchronized (mappingListeners) {
            Set<MappingListener> keyedListeners = mappingListeners.get(url.getProtocolServiceKey());
            if (keyedListeners != null) {
                for (MappingListener mappingListener : keyedListeners) {
                    if (mappingListener instanceof DefaultMappingListener) {
                        DefaultMappingListener defaultMappingListener = (DefaultMappingListener) mappingListener;
                        if (!defaultMappingListener.stopped
                                && Objects.equals(defaultMappingListener.getListener(), listener)) {
                            return defaultMappingListener;
                        }
                    }
                }
            }
            return null;
        }
    }

    private void subscribeURLsWithFailback(URL url, NotifyListener listener, Set<String> serviceNames) {
        try {
            subscribeURLs(url, listener, serviceNames);
            removeFailedSubscribed(url, listener);
        } catch (Exception e) {
            boolean check = getUrl().getParameter(CHECK_KEY, true) && url.getParameter(CHECK_KEY, true);
            if (check) {
                throw e;
            }
            logger.error(
                    REGISTRY_FAILED_NOTIFY_EVENT,
                    "",
                    "",
                    "Failed to subscribe " + url + ", waiting for retry, cause: " + e.getMessage(),
                    e);
            addFailedSubscribed(url, listener);
        }
    }

    public Lock getAppSubscription(String key) {
        return ConcurrentHashMapUtils.computeIfAbsent(appSubscriptionLocks, key, _k -> new ReentrantLock());
    }

    public void removeAppSubscriptionLock(String key) {
        Lock lock = appSubscriptionLocks.get(key);
        if (lock != null) {
            try {
                lock.lock();
                appSubscriptionLocks.remove(key);
            } finally {
                lock.unlock();
            }
        }
    }
}

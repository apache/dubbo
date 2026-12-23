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

import org.apache.dubbo.common.ProtocolServiceKey;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.URLBuilder;
import org.apache.dubbo.common.config.configcenter.DynamicConfiguration;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.constants.RegistryConstants;
import org.apache.dubbo.common.extension.ExtensionLoader;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.url.component.DubboServiceAddressURL;
import org.apache.dubbo.common.url.component.ServiceConfigURL;
import org.apache.dubbo.common.utils.Assert;
import org.apache.dubbo.common.utils.CollectionUtils;
import org.apache.dubbo.common.utils.ConcurrentHashMapUtils;
import org.apache.dubbo.common.utils.ConfigUtils;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.common.utils.StringUtils;
import org.apache.dubbo.metadata.MetadataInfo;
import org.apache.dubbo.registry.AddressListener;
import org.apache.dubbo.registry.Constants;
import org.apache.dubbo.registry.ProviderFirstParams;
import org.apache.dubbo.registry.Registry;
import org.apache.dubbo.registry.integration.AbstractConfiguratorListener;
import org.apache.dubbo.registry.integration.DynamicDirectory;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.RpcServiceContext;
import org.apache.dubbo.rpc.cluster.ClusterInvoker;
import org.apache.dubbo.rpc.cluster.Configurator;
import org.apache.dubbo.rpc.cluster.RouterChain;
import org.apache.dubbo.rpc.cluster.SingleRouterChain;
import org.apache.dubbo.rpc.cluster.directory.StaticDirectory;
import org.apache.dubbo.rpc.cluster.router.state.BitList;
import org.apache.dubbo.rpc.model.ModuleModel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.apache.dubbo.common.constants.CommonConstants.APPLICATION_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.DISABLED_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.ENABLED_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.INSTANCE_REGISTER_MODE;
import static org.apache.dubbo.common.constants.CommonConstants.IS_EXTRA;
import static org.apache.dubbo.common.constants.CommonConstants.PREFERRED_PROTOCOL;
import static org.apache.dubbo.common.constants.CommonConstants.PROTOCOL_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.SIDE_KEY;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.PROTOCOL_FAILED_DESTROY_INVOKER;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.PROTOCOL_FAILED_REFER_INVOKER;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.PROTOCOL_UNSUPPORTED;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.REGISTRY_FAILED_REFRESH_ADDRESS;
import static org.apache.dubbo.common.constants.LoggerCodeConstants.REGISTRY_INSTANCES_DISABLED;
import static org.apache.dubbo.common.constants.RegistryConstants.DEFAULT_HASHMAP_LOAD_FACTOR;
import static org.apache.dubbo.common.constants.RegistryConstants.EMPTY_PROTOCOL;
import static org.apache.dubbo.common.constants.RegistryConstants.REGISTER_MODE_KEY;
import static org.apache.dubbo.common.constants.RegistryConstants.REGISTRY_KEY;
import static org.apache.dubbo.common.constants.RegistryConstants.REGISTRY_TYPE_KEY;
import static org.apache.dubbo.common.constants.RegistryConstants.SERVICE_REGISTRY_TYPE;
import static org.apache.dubbo.registry.Constants.CONFIGURATORS_SUFFIX;
import static org.apache.dubbo.rpc.Constants.MERGER_KEY;
import static org.apache.dubbo.rpc.model.ScopeModelUtil.getModuleModel;

public class ServiceDiscoveryRegistryDirectory<T> extends DynamicDirectory<T> {
    private static final ErrorTypeAwareLogger logger =
            LoggerFactory.getErrorTypeAwareLogger(ServiceDiscoveryRegistryDirectory.class);

    /**
     * instance address to invoker mapping.
     * The initial value is null and the midway may be assigned to null, please use the local variable reference
     */
    private volatile Map<ProtocolServiceKeyWithAddress, Invoker<T>> urlInvokerMap;

    /**
     * Whether the directory is empty because every matched instance was explicitly disabled,
     * as opposed to no provider having been discovered at all. A deliberate disable keeps the
     * {@code FORBIDDEN_EXCEPTION} raised for {@link #forbidden} (see {@link #doList}); it must
     * not be reclassified as a plain "no provider discovered" failure. Package-private for tests.
     */
    volatile boolean allMatchedInstancesDisabled;

    private volatile ReferenceConfigurationListener referenceConfigurationListener;
    private volatile boolean enableConfigurationListen = true;
    private volatile List<URL> originalUrls = null;
    private volatile Map<String, String> overrideQueryMap;
    private final Set<String> providerFirstParams;
    private final ModuleModel moduleModel;
    private final ProtocolServiceKey consumerProtocolServiceKey;
    private final ConcurrentMap<ProtocolServiceKey, URL> customizedConsumerUrlMap = new ConcurrentHashMap<>();

    public ServiceDiscoveryRegistryDirectory(Class<T> serviceType, URL url) {
        super(serviceType, url);
        moduleModel = getModuleModel(url.getScopeModel());

        Set<ProviderFirstParams> providerFirstParams = url.getOrDefaultApplicationModel()
                .getExtensionLoader(ProviderFirstParams.class)
                .getSupportedExtensionInstances();
        if (CollectionUtils.isEmpty(providerFirstParams)) {
            this.providerFirstParams = null;
        } else {
            if (providerFirstParams.size() == 1) {
                this.providerFirstParams = Collections.unmodifiableSet(
                        providerFirstParams.iterator().next().params());
            } else {
                Set<String> params = new HashSet<>();
                for (ProviderFirstParams paramsFilter : providerFirstParams) {
                    if (paramsFilter.params() == null) {
                        break;
                    }
                    params.addAll(paramsFilter.params());
                }
                this.providerFirstParams = Collections.unmodifiableSet(params);
            }
        }

        String protocol = consumerUrl.getParameter(PROTOCOL_KEY, consumerUrl.getProtocol());
        consumerProtocolServiceKey = new ProtocolServiceKey(
                consumerUrl.getServiceInterface(),
                consumerUrl.getVersion(),
                consumerUrl.getGroup(),
                !CommonConstants.CONSUMER.equals(protocol) ? protocol : null);
    }

    @Override
    public List<Invoker<T>> doList(
            SingleRouterChain<T> singleRouterChain, BitList<Invoker<T>> invokers, Invocation invocation) {
        try {
            return filterMedia(super.doList(singleRouterChain, invokers, invocation), invocation, multiGroup);
        } catch (RpcException error) {
            URL registryUrl = getUrl();
            URL reference = getConsumerUrl();
            boolean nativeRegistry =
                    "xds".equals(registryUrl.getProtocol()) || "xds".equals(registryUrl.getParameter(REGISTRY_KEY));
            if (nativeRegistry
                    && "dubbo".equals(reference.getParameter(PROTOCOL_KEY, reference.getProtocol()))
                    && error.isForbidden()
                    && forbidden
                    && !allMatchedInstancesDisabled
                    && isEmpty()) {
                // Binary discovery keeps its ordinary Cluster policy. Classify only the directory
                // failure before dispatch; a provider authorization failure is never caught here.
                throw new RpcException(
                        RpcException.NETWORK_EXCEPTION, "Native xDS has no discovered binary providers", error);
            }
            throw error;
        }
    }

    private List<Invoker<T>> filterMedia(List<Invoker<T>> routed, Invocation invocation, boolean grouped) {
        if (routed.isEmpty() || invocation == null) return routed;
        String protocol = consumerProtocolServiceKey.getProtocol();
        if (protocol != null && !protocol.isEmpty() && !"tri".equals(protocol)) return routed;
        URL consumer = getConsumerUrl();
        String method = invocation.getMethodName();
        Object override = invocation.get("tri.content-type");
        if (override == null) override = invocation.get("tri.selected-content-type");
        String configured =
                override == null ? consumer.getMethodParameter(method, "tri.content-type") : override.toString();
        boolean http1 = "1.1".equals(consumer.getParameter("tri.http-version"));
        TripleMediaCapabilities media = new TripleMediaCapabilities(method, configured, http1);
        boolean merge = grouped && ConfigUtils.isNotEmpty(consumer.getMethodParameter(method, MERGER_KEY));
        List<Invoker<T>> matches = null;
        for (Invoker<T> candidate : routed) {
            boolean group = grouped
                    && candidate instanceof ClusterInvoker
                    && ((ClusterInvoker<T>) candidate).getDirectory() instanceof StaticDirectory;
            boolean compatible;
            if (group) {
                // The group's URL may belong to any one replica. Inspect its members
                // before dispatching a merge, then filter again after internal routing.
                compatible = false;
                for (Invoker<T> member :
                        ((ClusterInvoker<T>) candidate).getDirectory().getAllInvokers()) {
                    if (supportsMedia(member, media, configured != null)) {
                        compatible = true;
                        break;
                    }
                }
                if (!compatible && merge) throw incompatibleMedia(method);
            } else {
                compatible = supportsMedia(candidate, media, configured != null);
            }
            if (!compatible && matches == null) {
                matches = new ArrayList<>(routed.size());
                for (Invoker<T> accepted : routed) {
                    if (accepted == candidate) break;
                    matches.add(accepted);
                }
            }
            if (compatible && matches != null) matches.add(candidate);
        }
        if (matches != null && matches.isEmpty()) throw incompatibleMedia(method);
        // Freeze selection locally without changing the diagnostic source of the configuration.
        if (configured != null && override == null) invocation.put("tri.selected-content-type", configured);
        return matches == null ? routed : matches;
    }

    private static RpcException incompatibleMedia(String method) {
        return new RpcException(
                RpcException.FORBIDDEN_EXCEPTION,
                "No compatible Triple provider for " + method + " and the requested Content-Type");
    }

    private static boolean supportsMedia(Invoker<?> candidate, TripleMediaCapabilities media, boolean explicit) {
        // Calling InstanceWrappedInvoker.getUrl() switches the thread's consumer
        // context to that group. Checking a candidate must not change the next one.
        InstanceWrappedInvoker<?> wrapped =
                candidate instanceof InstanceWrappedInvoker ? (InstanceWrappedInvoker<?>) candidate : null;
        URL address = wrapped == null ? candidate.getUrl() : wrapped.originInvoker.getUrl();
        if (!(address instanceof InstanceAddressURL) || !"tri".equals(address.getProtocol())) return !explicit;
        MetadataInfo info = ((InstanceAddressURL) address).getMetadataInfo();
        String key = wrapped == null ? address.getProtocolServiceKey() : wrapped.protocolServiceKey.toString();
        MetadataInfo.ServiceInfo service = info == null || key == null ? null : info.getValidServiceInfo(key);
        return media.supports(service == null ? null : service.getParams());
    }

    @Override
    public void subscribe(URL url) {
        if (moduleModel
                .modelEnvironment()
                .getConfiguration()
                .convert(Boolean.class, Constants.ENABLE_CONFIGURATION_LISTEN, true)) {
            enableConfigurationListen = true;
            getConsumerConfigurationListener(moduleModel).addNotifyListener(this);
            referenceConfigurationListener = new ReferenceConfigurationListener(this.moduleModel, this, url);
        } else {
            enableConfigurationListen = false;
        }
        super.subscribe(url);
    }

    private ConsumerConfigurationListener getConsumerConfigurationListener(ModuleModel moduleModel) {
        return moduleModel
                .getBeanFactory()
                .getOrRegisterBean(
                        ConsumerConfigurationListener.class, type -> new ConsumerConfigurationListener(moduleModel));
    }

    @Override
    public void unSubscribe(URL url) {
        super.unSubscribe(url);
        this.originalUrls = null;
        if (moduleModel
                .modelEnvironment()
                .getConfiguration()
                .convert(Boolean.class, Constants.ENABLE_CONFIGURATION_LISTEN, true)) {
            getConsumerConfigurationListener(moduleModel).removeNotifyListener(this);
            referenceConfigurationListener.stop();
        }
    }

    @Override
    public void destroy() {
        super.destroy();
        if (moduleModel
                .modelEnvironment()
                .getConfiguration()
                .convert(Boolean.class, Constants.ENABLE_CONFIGURATION_LISTEN, true)) {
            getConsumerConfigurationListener(moduleModel).removeNotifyListener(this);
            referenceConfigurationListener.stop();
        }
    }

    @Override
    public void buildRouterChain(URL url) {
        this.setRouterChain(
                RouterChain.buildChain(getInterface(), url.addParameter(REGISTRY_TYPE_KEY, SERVICE_REGISTRY_TYPE)));
    }

    @Override
    public synchronized void notify(List<URL> instanceUrls) {
        if (isDestroyed()) {
            return;
        }
        diagnostics.received(instanceUrls, "application");
        // Set the context of the address notification thread.
        RpcServiceContext.getServiceContext().setConsumerUrl(getConsumerUrl());

        //  3.x added for extend URL address
        ExtensionLoader<AddressListener> addressListenerExtensionLoader =
                getUrl().getOrDefaultModuleModel().getExtensionLoader(AddressListener.class);
        List<AddressListener> supportedListeners =
                addressListenerExtensionLoader.getActivateExtension(getUrl(), (String[]) null);
        if (supportedListeners != null && !supportedListeners.isEmpty()) {
            for (AddressListener addressListener : supportedListeners) {
                instanceUrls = addressListener.notify(instanceUrls, getConsumerUrl(), this);
            }
        }

        refreshOverrideAndInvoker(instanceUrls);
    }

    // RefreshOverrideAndInvoker will be executed by registryCenter and configCenter, so it should be synchronized.
    @Override
    protected synchronized void refreshOverrideAndInvoker(List<URL> instanceUrls) {
        // mock zookeeper://xxx?mock=return null
        this.directoryUrl = overrideDirectoryWithConfigurator(getOriginalConsumerUrl());
        refreshInvoker(instanceUrls);
    }

    protected URL overrideDirectoryWithConfigurator(URL url) {
        // override url with configurator from "app-name.configurators"
        url = overrideWithConfigurators(
                getConsumerConfigurationListener(moduleModel).getConfigurators(), url);

        // override url with configurator from configurators from "service-name.configurators"
        if (referenceConfigurationListener != null) {
            url = overrideWithConfigurators(referenceConfigurationListener.getConfigurators(), url);
        }

        return url;
    }

    private URL overrideWithConfigurators(List<Configurator> configurators, URL url) {
        if (CollectionUtils.isNotEmpty(configurators)) {
            if (url instanceof DubboServiceAddressURL) {
                DubboServiceAddressURL interfaceAddressURL = (DubboServiceAddressURL) url;
                URL overriddenURL = interfaceAddressURL.getOverrideURL();
                if (overriddenURL == null) {
                    String appName = interfaceAddressURL.getApplication();
                    String side = interfaceAddressURL.getSide();
                    overriddenURL = URLBuilder.from(interfaceAddressURL)
                            .clearParameters()
                            .addParameter(APPLICATION_KEY, appName)
                            .addParameter(SIDE_KEY, side)
                            .build();
                }
                for (Configurator configurator : configurators) {
                    overriddenURL = configurator.configure(overriddenURL);
                }
                url = new DubboServiceAddressURL(
                        interfaceAddressURL.getUrlAddress(),
                        interfaceAddressURL.getUrlParam(),
                        interfaceAddressURL.getConsumerURL(),
                        (ServiceConfigURL) overriddenURL);
            } else {
                for (Configurator configurator : configurators) {
                    url = configurator.configure(url);
                }
            }
        }
        return url;
    }

    protected InstanceAddressURL overrideWithConfigurator(InstanceAddressURL providerUrl) {
        // override url with configurator from "app-name.configurators"
        providerUrl = overrideWithConfigurators(
                getConsumerConfigurationListener(moduleModel).getConfigurators(), providerUrl);

        // override url with configurator from configurators from "service-name.configurators"
        if (referenceConfigurationListener != null) {
            providerUrl = overrideWithConfigurators(referenceConfigurationListener.getConfigurators(), providerUrl);
        }

        return providerUrl;
    }

    private InstanceAddressURL overrideWithConfigurators(List<Configurator> configurators, InstanceAddressURL url) {
        if (CollectionUtils.isNotEmpty(configurators)) {
            // wrap url
            OverrideInstanceAddressURL overrideInstanceAddressURL = new OverrideInstanceAddressURL(url);
            if (overrideQueryMap != null) {
                // override app-level configs
                overrideInstanceAddressURL =
                        (OverrideInstanceAddressURL) overrideInstanceAddressURL.addParameters(overrideQueryMap);
            }
            for (Configurator configurator : configurators) {
                overrideInstanceAddressURL =
                        (OverrideInstanceAddressURL) configurator.configure(overrideInstanceAddressURL);
            }
            return overrideInstanceAddressURL;
        }
        return url;
    }

    @Override
    public boolean isServiceDiscovery() {
        return true;
    }

    /**
     * This implementation makes sure all application names related to serviceListener received address notification.
     * <p>
     * FIXME, make sure deprecated "interface-application" mapping item be cleared in time.
     */
    @Override
    public boolean isNotificationReceived() {
        return serviceListener == null
                || serviceListener.isDestroyed()
                || serviceListener.getAllInstances().size()
                        == serviceListener.getServiceNames().size();
    }

    private void refreshInvoker(List<URL> invokerUrls) {
        Assert.notNull(invokerUrls, "invokerUrls should not be null, use EMPTY url to clear current addresses.");
        this.originalUrls = invokerUrls;

        if (invokerUrls.size() == 1 && EMPTY_PROTOCOL.equals(invokerUrls.get(0).getProtocol())) {
            logger.warn(
                    PROTOCOL_UNSUPPORTED,
                    "",
                    "",
                    String.format(
                            "Received url with EMPTY protocol from registry %s, will clear all available addresses.",
                            this));
            clearAllInvokersAndForbid(false);
        } else {
            this.forbidden = false; // Allow accessing
            this.allMatchedInstancesDisabled = false;
            if (CollectionUtils.isEmpty(invokerUrls)) {
                diagnostics.rejected("EMPTY_PROTECTION", 0);
                logger.warn(
                        PROTOCOL_UNSUPPORTED,
                        "",
                        "",
                        String.format(
                                "Received empty url list from registry %s, will ignore for protection purpose.", this));
                return;
            }

            int originSize = invokerUrls.size();
            invokerUrls = invokerUrls.stream().distinct().collect(Collectors.toList());
            if (invokerUrls.size() != originSize) {
                logger.info("Received duplicated invoker urls changed event from registry. "
                        + "Registry type: instance. "
                        + "Service Key: "
                        + getConsumerUrl().getServiceKey() + ". "
                        + "Notify Urls Size : " + originSize + ". "
                        + "Distinct Urls Size: " + invokerUrls.size() + ".");
            }

            // use local reference to avoid NPE as this.urlInvokerMap will be set null concurrently at
            // destroyAllInvokers().
            Map<ProtocolServiceKeyWithAddress, Invoker<T>> localUrlInvokerMap = this.urlInvokerMap;
            // can't use local reference as oldUrlInvokerMap's mappings might be removed directly at toInvokers().
            Map<ProtocolServiceKeyWithAddress, Invoker<T>> oldUrlInvokerMap = null;
            if (localUrlInvokerMap != null) {
                // the initial capacity should be set greater than the maximum number of entries divided by the load
                // factor to avoid resizing.
                oldUrlInvokerMap =
                        new LinkedHashMap<>(Math.round(1 + localUrlInvokerMap.size() / DEFAULT_HASHMAP_LOAD_FACTOR));
                localUrlInvokerMap.forEach(oldUrlInvokerMap::put);
            }
            long conversionStarted = System.nanoTime();
            ConversionStats stats = new ConversionStats();
            Map<ProtocolServiceKeyWithAddress, Invoker<T>> newUrlInvokerMap =
                    toInvokers(oldUrlInvokerMap, invokerUrls, stats); // Translate url list to Invoker map
            diagnostics.converted(invokerUrls.size(), newUrlInvokerMap.size(), conversionStarted);
            logger.info(String.format("Refreshed invoker size %s from registry %s", newUrlInvokerMap.size(), this));

            if (CollectionUtils.isEmptyMap(newUrlInvokerMap)) {
                if (stats.disabledKeyCount > 0) {
                    // At least one matched instance is explicitly disabled (e.g. via a governance
                    // configurator). A disabled instance must not stay routable, so this is not an
                    // unsupported-protocol notification to be ignored for protection purposes.
                    boolean allMatchedDisabled = stats.allMatchedDisabled();
                    diagnostics.rejected(
                            allMatchedDisabled ? "ALL_INSTANCES_DISABLED" : "DISABLED_INSTANCES_REMOVED",
                            invokerUrls.size());
                    logger.warn(
                            REGISTRY_INSTANCES_DISABLED,
                            "",
                            "",
                            String.format(
                                    allMatchedDisabled
                                            ? "All matched instances are disabled from registry %s, will clear all available addresses."
                                            : "Disabled instances from registry %s will be removed, but %s enabled instance key(s) could not be referred and %s instance key(s) could not be checked whether enabled.",
                                    this,
                                    stats.referFailedKeyCount,
                                    stats.enabledCheckFailedKeyCount));
                    if (allMatchedDisabled) {
                        // Deliberate disable of every provider: forbid access, so callers see
                        // FORBIDDEN_EXCEPTION (as with an EMPTY-protocol notification) rather
                        // than a plain no-provider failure. See doList for the native xDS case.
                        clearAllInvokersAndForbid(true);
                    } else {
                        // Some enabled instance exists but could not be referred. Remove only the
                        // disabled invokers and keep any other stale invokers under the usual
                        // empty-notification protection; forbidden stays false, so an empty
                        // directory here is a no-provider failure, not a deliberate disable.
                        removeDisabledInvokers(stats.disabledKeys);
                    }
                } else {
                    diagnostics.rejected("NO_INVOKER_CREATED", invokerUrls.size());
                    logger.error(
                            PROTOCOL_UNSUPPORTED,
                            "",
                            "",
                            "Unsupported protocol.",
                            new IllegalStateException(String.format(
                                    "Cannot create invokers from url address list (total %s)", invokerUrls.size())));
                    return;
                }
            } else {
                List<Invoker<T>> newInvokers = Collections.unmodifiableList(new ArrayList<>(newUrlInvokerMap.values()));
                BitList<Invoker<T>> finalInvokers =
                        multiGroup ? new BitList<>(toMergeInvokerList(newInvokers)) : new BitList<>(newInvokers);
                // pre-route and build cache
                refreshRouter(finalInvokers.clone(), () -> this.setInvokers(finalInvokers));
                this.urlInvokerMap = newUrlInvokerMap;

                if (oldUrlInvokerMap != null) {
                    try {
                        destroyUnusedInvokers(oldUrlInvokerMap, newUrlInvokerMap); // Close the unused Invoker
                    } catch (Exception e) {
                        logger.warn(PROTOCOL_FAILED_DESTROY_INVOKER, "", "", "destroyUnusedInvokers error. ", e);
                    }
                }
            }
        }

        // notify invokers refreshed
        this.invokersChanged();

        logger.info("Received invokers changed event from registry. " + "Registry type: instance. "
                + "Service Key: "
                + getConsumerUrl().getServiceKey() + ". " + "Urls Size : "
                + invokerUrls.size() + ". " + "Invokers Size : "
                + getInvokers().size() + ". " + "Available Size: "
                + getValidInvokers().size() + ". " + "Available Invokers : "
                + joinValidInvokerAddresses());
    }

    /**
     * Turn urls into invokers, and if url has been refer, will not re-reference.
     * <p>
     * Invariant: an invoker carried into the returned map is removed from
     * {@code oldUrlInvokerMap}; anything left in {@code oldUrlInvokerMap} after this method
     * returns is unused and is destroyed by the caller (see {@code destroyUnusedInvokers}).
     * The one exception is a disabled instance in a notification that produced no new
     * invokers at all: the caller removes and destroys those invokers explicitly, using
     * {@link ConversionStats#disabledKeys}.
     *
     * @param oldUrlInvokerMap it might be modified during the process.
     * @param urls notified instance urls
     * @param stats conversion counters, updated in place; counts are per matched
     *              (protocol service key, instance address) pair, not per instance
     * @return invokers
     */
    private Map<ProtocolServiceKeyWithAddress, Invoker<T>> toInvokers(
            Map<ProtocolServiceKeyWithAddress, Invoker<T>> oldUrlInvokerMap, List<URL> urls, ConversionStats stats) {
        Map<ProtocolServiceKeyWithAddress, Invoker<T>> newUrlInvokerMap =
                new ConcurrentHashMap<>(urls == null ? 1 : (int) (urls.size() / 0.75f + 1));
        if (urls == null || urls.isEmpty()) {
            return newUrlInvokerMap;
        }

        for (URL url : urls) {
            InstanceAddressURL instanceAddressURL = (InstanceAddressURL) url;
            if (EMPTY_PROTOCOL.equals(instanceAddressURL.getProtocol())) {
                continue;
            }
            if (!getUrl().getOrDefaultFrameworkModel()
                    .getExtensionLoader(Protocol.class)
                    .hasExtension(instanceAddressURL.getProtocol())) {

                // 4-1 - Unsupported protocol

                logger.error(
                        PROTOCOL_UNSUPPORTED,
                        "protocol extension does not installed",
                        "",
                        "Unsupported protocol.",
                        new IllegalStateException("Unsupported protocol " + instanceAddressURL.getProtocol()
                                + " in notified url: "
                                + instanceAddressURL + " from registry " + getUrl().getAddress() + " to consumer "
                                + NetUtils.getLocalHost() + ", supported protocol: "
                                + getUrl().getOrDefaultFrameworkModel()
                                        .getExtensionLoader(Protocol.class)
                                        .getSupportedExtensions()));

                continue;
            }

            instanceAddressURL.setProviderFirstParams(providerFirstParams);

            // Override provider urls if needed
            if (enableConfigurationListen) {
                instanceAddressURL = overrideWithConfigurator(instanceAddressURL);
            }

            // filter all the service available (version wildcard, group wildcard, protocol wildcard)
            List<ProtocolServiceKey> matchedProtocolServiceKeys =
                    getMatchedProtocolServiceKeys(instanceAddressURL, true);
            if (CollectionUtils.isEmpty(matchedProtocolServiceKeys)) {
                // if preferred protocol is not specified, use the default main protocol
                matchedProtocolServiceKeys = getMatchedProtocolServiceKeys(instanceAddressURL, false);
            }

            // see org.apache.dubbo.common.ProtocolServiceKey.isSameWith
            // check if needed to override the consumer url
            boolean shouldWrap = matchedProtocolServiceKeys.size() != 1
                    || !consumerProtocolServiceKey.isSameWith(matchedProtocolServiceKeys.get(0));

            for (ProtocolServiceKey matchedProtocolServiceKey : matchedProtocolServiceKeys) {
                stats.matchedKeyCount++;
                ProtocolServiceKeyWithAddress protocolServiceKeyWithAddress = new ProtocolServiceKeyWithAddress(
                        matchedProtocolServiceKey,
                        instanceAddressURL.getInstance().getAddressIdentity());
                Invoker<T> invoker =
                        oldUrlInvokerMap == null ? null : oldUrlInvokerMap.get(protocolServiceKeyWithAddress);
                boolean enabled;
                try {
                    enabled = isEnabled(instanceAddressURL);
                } catch (Throwable t) {
                    // A broken parameter lookup on one instance must not abort the whole
                    // notification; skip only this (key, address) pair.
                    stats.enabledCheckFailedKeyCount++;
                    logger.error(
                            REGISTRY_FAILED_REFRESH_ADDRESS,
                            "",
                            "",
                            "Failed to check whether instance is enabled for interface:" + serviceType + ",url:("
                                    + instanceAddressURL + ")" + t.getMessage(),
                            t);
                    continue;
                }
                if (!enabled) {
                    stats.disabledKeyCount++;
                    stats.disabledKeys.add(protocolServiceKeyWithAddress);
                    // A disabled instance must not stay routable: do not carry the previous
                    // invoker into the new map. It stays in oldUrlInvokerMap, so
                    // destroyUnusedInvokers destroys it as unused.
                    continue;
                }
                if (invoker == null
                        || urlChanged(
                                invoker,
                                instanceAddressURL,
                                matchedProtocolServiceKey)) { // Not in the cache, refer again
                    try {
                        if (shouldWrap) {
                            URL newConsumerUrl = ConcurrentHashMapUtils.computeIfAbsent(
                                    customizedConsumerUrlMap, matchedProtocolServiceKey, k -> consumerUrl
                                            .setProtocol(k.getProtocol())
                                            .addParameter(CommonConstants.GROUP_KEY, k.getGroup())
                                            .addParameter(CommonConstants.VERSION_KEY, k.getVersion()));
                            RpcContext.getServiceContext().setConsumerUrl(newConsumerUrl);
                            invoker = new InstanceWrappedInvoker<>(
                                    protocol.refer(serviceType, instanceAddressURL),
                                    newConsumerUrl,
                                    matchedProtocolServiceKey);
                        } else {
                            invoker = protocol.refer(serviceType, instanceAddressURL);
                        }
                    } catch (Throwable t) {
                        logger.error(
                                PROTOCOL_FAILED_REFER_INVOKER,
                                "",
                                "",
                                "Failed to refer invoker for interface:" + serviceType + ",url:(" + instanceAddressURL
                                        + ")" + t.getMessage(),
                                t);
                        if (invoker == null) {
                            stats.referFailedKeyCount++;
                        }
                        if (invoker != null && oldUrlInvokerMap != null) {
                            // Re-refer failed: keep the previous invoker as a fallback. Remove it
                            // from oldUrlInvokerMap so destroyUnusedInvokers does not destroy the
                            // invoker that is about to be installed as the live one.
                            oldUrlInvokerMap.remove(protocolServiceKeyWithAddress, invoker);
                        }
                    }
                    if (invoker != null) { // Put new invoker in cache
                        newUrlInvokerMap.put(protocolServiceKeyWithAddress, invoker);
                    }
                } else {
                    newUrlInvokerMap.put(protocolServiceKeyWithAddress, invoker);
                    oldUrlInvokerMap.remove(protocolServiceKeyWithAddress, invoker);
                }
            }
        }
        return newUrlInvokerMap;
    }

    private static boolean isEnabled(InstanceAddressURL instanceAddressURL) {
        if (instanceAddressURL.hasParameter(DISABLED_KEY)) {
            return !instanceAddressURL.getParameter(DISABLED_KEY, false);
        }
        return instanceAddressURL.getParameter(ENABLED_KEY, true);
    }

    /**
     * Clear every invoker and forbid access, as for an EMPTY-protocol notification.
     *
     * @param allInstancesDisabled whether the clear is a deliberate disable of every matched
     *                             instance, which keeps {@code FORBIDDEN_EXCEPTION} semantics
     *                             instead of a no-provider failure (see {@link #doList})
     */
    private void clearAllInvokersAndForbid(boolean allInstancesDisabled) {
        refreshRouter(BitList.emptyList(), () -> {
            this.forbidden = true; // Forbid to access
            this.allMatchedInstancesDisabled = allInstancesDisabled;
        });
        destroyAllInvokers(); // Close all invokers
    }

    /**
     * Remove and destroy only the invokers of explicitly disabled instances, keeping every
     * other currently installed invoker. Used when a notification produced no new invokers
     * because its enabled instances could not be referred: the disabled instances must still
     * stop being routable, while the rest stays under empty-notification protection.
     */
    private void removeDisabledInvokers(Set<ProtocolServiceKeyWithAddress> disabledKeys) {
        Map<ProtocolServiceKeyWithAddress, Invoker<T>> localUrlInvokerMap = this.urlInvokerMap;
        Map<ProtocolServiceKeyWithAddress, Invoker<T>> remainingUrlInvokerMap = new LinkedHashMap<>();
        List<Invoker<T>> removedInvokers = new ArrayList<>();
        if (localUrlInvokerMap != null) {
            remainingUrlInvokerMap.putAll(localUrlInvokerMap);
            for (ProtocolServiceKeyWithAddress disabledKey : disabledKeys) {
                Invoker<T> removed = remainingUrlInvokerMap.remove(disabledKey);
                if (removed != null && !containsIdentity(removedInvokers, removed)) {
                    removedInvokers.add(removed);
                }
            }
            // Never destroy an invoker that is still installed under another key.
            removedInvokers.removeIf(removed -> containsIdentity(remainingUrlInvokerMap.values(), removed));
        }
        List<Invoker<T>> remainingInvokers =
                Collections.unmodifiableList(new ArrayList<>(remainingUrlInvokerMap.values()));
        BitList<Invoker<T>> finalInvokers =
                multiGroup ? new BitList<>(toMergeInvokerList(remainingInvokers)) : new BitList<>(remainingInvokers);
        refreshRouter(finalInvokers.clone(), () -> this.setInvokers(finalInvokers));
        this.urlInvokerMap = remainingUrlInvokerMap;
        for (Invoker<T> removed : removedInvokers) {
            try {
                removed.destroy();
            } catch (Throwable t) {
                logger.warn(
                        PROTOCOL_FAILED_DESTROY_INVOKER,
                        "",
                        "",
                        "Failed to destroy disabled invoker " + removed.getUrl(),
                        t);
            }
        }
    }

    private static boolean containsIdentity(Iterable<?> candidates, Object target) {
        for (Object candidate : candidates) {
            if (candidate == target) {
                return true;
            }
        }
        return false;
    }

    /**
     * Counters for one {@link #toInvokers} conversion. Counts are per matched
     * (protocol service key, instance address) pair: one instance can match several keys.
     */
    private static final class ConversionStats {
        private int matchedKeyCount;
        private int disabledKeyCount;
        private int referFailedKeyCount;
        private int enabledCheckFailedKeyCount;
        private final Set<ProtocolServiceKeyWithAddress> disabledKeys = new HashSet<>();

        private boolean allMatchedDisabled() {
            return matchedKeyCount > 0 && disabledKeyCount == matchedKeyCount;
        }
    }

    private List<ProtocolServiceKey> getMatchedProtocolServiceKeys(
            InstanceAddressURL instanceAddressURL, boolean needPreferred) {
        int port = instanceAddressURL.getPort();
        return instanceAddressURL.getMetadataInfo().getMatchedServiceInfos(consumerProtocolServiceKey).stream()
                .filter(serviceInfo -> serviceInfo.getPort() <= 0 || serviceInfo.getPort() == port)
                // special filter for extra protocols.
                .filter(serviceInfo -> {
                    if (StringUtils.isNotEmpty(
                            consumerProtocolServiceKey
                                    .getProtocol())) { // if consumer side protocol is specified, use all
                        // the protocols we got in hand now directly
                        return true;
                    } else {
                        // if consumer side protocol is not specified, choose the preferred or default main protocol
                        if (needPreferred) {
                            return serviceInfo.getProtocol().equals(serviceInfo.getParameter(PREFERRED_PROTOCOL));
                        } else {
                            return StringUtils.isEmpty(serviceInfo.getParameter(IS_EXTRA));
                        }
                    }
                })
                .map(MetadataInfo.ServiceInfo::getProtocolServiceKey)
                .collect(Collectors.toList());
    }

    private boolean urlChanged(Invoker<T> invoker, InstanceAddressURL newURL, ProtocolServiceKey protocolServiceKey) {
        InstanceAddressURL oldURL = (InstanceAddressURL) invoker.getUrl();

        if (!newURL.getInstance().equals(oldURL.getInstance())) {
            return true;
        }

        if (oldURL instanceof OverrideInstanceAddressURL || newURL instanceof OverrideInstanceAddressURL) {
            if (!(oldURL instanceof OverrideInstanceAddressURL && newURL instanceof OverrideInstanceAddressURL)) {
                // sub-class changed
                return true;
            } else {
                if (!((OverrideInstanceAddressURL) oldURL)
                        .getOverrideParams()
                        .equals(((OverrideInstanceAddressURL) newURL).getOverrideParams())) {
                    return true;
                }
            }
        }

        MetadataInfo.ServiceInfo oldServiceInfo =
                oldURL.getMetadataInfo().getValidServiceInfo(protocolServiceKey.toString());
        if (null == oldServiceInfo) {
            return false;
        }

        return !oldServiceInfo.equals(newURL.getMetadataInfo().getValidServiceInfo(protocolServiceKey.toString()));
    }

    private List<Invoker<T>> toMergeInvokerList(List<Invoker<T>> invokers) {
        List<Invoker<T>> mergedInvokers = new ArrayList<>();
        Map<String, List<Invoker<T>>> groupMap = new HashMap<>();
        for (Invoker<T> invoker : invokers) {
            String group = invoker.getUrl().getGroup("");
            groupMap.computeIfAbsent(group, k -> new ArrayList<>());
            groupMap.get(group).add(invoker);
        }

        if (groupMap.size() == 1) {
            mergedInvokers.addAll(groupMap.values().iterator().next());
        } else if (groupMap.size() > 1) {
            for (List<Invoker<T>> groupList : groupMap.values()) {
                StaticDirectory<T> staticDirectory = new StaticDirectory<T>(groupList) {
                    @Override
                    protected List<Invoker<T>> doList(
                            SingleRouterChain<T> chain, BitList<Invoker<T>> members, Invocation invocation) {
                        return filterMedia(super.doList(chain, members, invocation), invocation, false);
                    }
                };
                staticDirectory.buildRouterChain();
                mergedInvokers.add(cluster.join(staticDirectory, false));
            }
        } else {
            mergedInvokers = invokers;
        }
        return mergedInvokers;
    }

    /**
     * Close all invokers
     */
    @Override
    protected void destroyAllInvokers() {
        Map<ProtocolServiceKeyWithAddress, Invoker<T>> localUrlInvokerMap = this.urlInvokerMap; // local reference
        if (localUrlInvokerMap != null) {
            for (Invoker<T> invoker : new ArrayList<>(localUrlInvokerMap.values())) {
                try {
                    invoker.destroy();
                } catch (Throwable t) {
                    logger.warn(
                            PROTOCOL_FAILED_DESTROY_INVOKER,
                            "",
                            "",
                            "Failed to destroy service " + serviceKey + " to provider " + invoker.getUrl(),
                            t);
                }
            }
            localUrlInvokerMap.clear();
        }

        this.urlInvokerMap = null;
        this.destroyInvokers();
    }

    @Override
    protected Map<String, String> getDirectoryMeta() {
        String registryKey = Optional.ofNullable(getRegistry())
                .map(Registry::getUrl)
                .map(url -> url.getParameter(
                        RegistryConstants.REGISTRY_CLUSTER_KEY,
                        url.getParameter(RegistryConstants.REGISTRY_KEY, url.getProtocol())))
                .orElse("unknown");
        Map<String, String> metas = new HashMap<>();
        metas.put(REGISTRY_KEY, registryKey);
        metas.put(REGISTER_MODE_KEY, INSTANCE_REGISTER_MODE);
        return metas;
    }

    /**
     * Check whether the invoker in the cache needs to be destroyed
     * If set attribute of url: refer.autodestroy=false, the invokers will only increase without decreasing,there may be a refer leak
     *
     * @param oldUrlInvokerMap
     * @param newUrlInvokerMap
     */
    private void destroyUnusedInvokers(
            Map<ProtocolServiceKeyWithAddress, Invoker<T>> oldUrlInvokerMap,
            Map<ProtocolServiceKeyWithAddress, Invoker<T>> newUrlInvokerMap) {
        if (newUrlInvokerMap == null || newUrlInvokerMap.size() == 0) {
            destroyAllInvokers();
            return;
        }

        if (oldUrlInvokerMap == null || oldUrlInvokerMap.size() == 0) {
            return;
        }

        for (Map.Entry<ProtocolServiceKeyWithAddress, Invoker<T>> entry : oldUrlInvokerMap.entrySet()) {
            Invoker<T> invoker = entry.getValue();
            if (invoker != null) {
                try {
                    invoker.destroy();
                    if (logger.isDebugEnabled()) {
                        logger.debug("destroy invoker[" + invoker.getUrl() + "] success. ");
                    }
                } catch (Exception e) {
                    logger.warn(
                            PROTOCOL_FAILED_DESTROY_INVOKER,
                            "",
                            "",
                            "destroy invoker[" + invoker.getUrl() + "]failed." + e.getMessage(),
                            e);
                }
            }
        }
        logger.info(oldUrlInvokerMap.size() + " deprecated invokers deleted.");
    }

    private class ReferenceConfigurationListener extends AbstractConfiguratorListener {
        private final ServiceDiscoveryRegistryDirectory<?> directory;
        private final URL url;

        ReferenceConfigurationListener(
                ModuleModel moduleModel, ServiceDiscoveryRegistryDirectory<?> directory, URL url) {
            super(moduleModel);
            this.directory = directory;
            this.url = url;
            this.initWith(DynamicConfiguration.getRuleKey(url) + CONFIGURATORS_SUFFIX);
        }

        void stop() {
            this.stopListen(DynamicConfiguration.getRuleKey(url) + CONFIGURATORS_SUFFIX);
        }

        @Override
        protected void notifyOverrides() {
            // to notify configurator/router changes
            if (directory.originalUrls != null) {
                URL backup = RpcContext.getServiceContext().getConsumerUrl();
                RpcContext.getServiceContext().setConsumerUrl(directory.getConsumerUrl());
                directory.refreshOverrideAndInvoker(directory.originalUrls);
                RpcContext.getServiceContext().setConsumerUrl(backup);
            }
        }
    }

    private static class ConsumerConfigurationListener extends AbstractConfiguratorListener {
        private final List<ServiceDiscoveryRegistryDirectory<?>> listeners = new CopyOnWriteArrayList<>();

        ConsumerConfigurationListener(ModuleModel moduleModel) {
            super(moduleModel);
        }

        void addNotifyListener(ServiceDiscoveryRegistryDirectory<?> listener) {
            if (listeners.isEmpty()) {
                this.initWith(moduleModel.getApplicationModel().getApplicationName() + CONFIGURATORS_SUFFIX);
            }
            this.listeners.add(listener);
        }

        void removeNotifyListener(ServiceDiscoveryRegistryDirectory<?> listener) {
            this.listeners.remove(listener);
            if (listeners.isEmpty()) {
                this.stopListen(moduleModel.getApplicationModel().getApplicationName() + CONFIGURATORS_SUFFIX);
            }
        }

        @Override
        protected void notifyOverrides() {
            listeners.forEach(listener -> {
                if (listener.originalUrls != null) {
                    URL backup = RpcContext.getServiceContext().getConsumerUrl();
                    RpcContext.getServiceContext().setConsumerUrl(listener.getConsumerUrl());
                    listener.refreshOverrideAndInvoker(listener.originalUrls);
                    RpcContext.getServiceContext().setConsumerUrl(backup);
                }
            });
        }
    }

    public static final class ProtocolServiceKeyWithAddress extends ProtocolServiceKey {
        private final String address;

        public ProtocolServiceKeyWithAddress(ProtocolServiceKey protocolServiceKey, String address) {
            super(
                    protocolServiceKey.getInterfaceName(),
                    protocolServiceKey.getVersion(),
                    protocolServiceKey.getGroup(),
                    protocolServiceKey.getProtocol());
            this.address = address;
        }

        public String getAddress() {
            return address;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (o == null || getClass() != o.getClass()) {
                return false;
            }
            if (!super.equals(o)) {
                return false;
            }
            ProtocolServiceKeyWithAddress that = (ProtocolServiceKeyWithAddress) o;
            return Objects.equals(address, that.address);
        }

        @Override
        public int hashCode() {
            return Objects.hash(super.hashCode(), address);
        }
    }

    public static final class InstanceWrappedInvoker<T> implements Invoker<T> {
        private final Invoker<T> originInvoker;
        private final URL newConsumerUrl;
        private final ProtocolServiceKey protocolServiceKey;

        public InstanceWrappedInvoker(
                Invoker<T> originInvoker, URL newConsumerUrl, ProtocolServiceKey protocolServiceKey) {
            this.originInvoker = originInvoker;
            this.newConsumerUrl = newConsumerUrl;
            this.protocolServiceKey = protocolServiceKey;
        }

        @Override
        public Class<T> getInterface() {
            return originInvoker.getInterface();
        }

        @Override
        public Result invoke(Invocation invocation) throws RpcException {
            // override consumer url with real protocol service key
            RpcContext.getServiceContext().setConsumerUrl(newConsumerUrl);
            // recreate invocation due to the protocol service key changed
            RpcInvocation copiedInvocation = new RpcInvocation(
                    invocation.getTargetServiceUniqueName(),
                    invocation.getServiceModel(),
                    invocation.getMethodName(),
                    invocation.getServiceName(),
                    protocolServiceKey.toString(),
                    invocation.getParameterTypes(),
                    invocation.getArguments(),
                    invocation.getObjectAttachments(),
                    invocation.getInvoker(),
                    invocation.getAttributes(),
                    invocation instanceof RpcInvocation ? ((RpcInvocation) invocation).getInvokeMode() : null);
            copiedInvocation.setObjectAttachment(CommonConstants.GROUP_KEY, protocolServiceKey.getGroup());
            copiedInvocation.setObjectAttachment(CommonConstants.VERSION_KEY, protocolServiceKey.getVersion());
            // When there are multiple MethodDescriptors with the same method name, the return type will be wrong
            // same with org.apache.dubbo.rpc.stub.StubInvocationUtil.call
            // fix https://github.com/apache/dubbo/issues/13931
            if (invocation instanceof RpcInvocation) {
                copiedInvocation.setReturnType(((RpcInvocation) invocation).getReturnType());
            }
            return originInvoker.invoke(copiedInvocation);
        }

        @Override
        public URL getUrl() {
            RpcContext.getServiceContext().setConsumerUrl(newConsumerUrl);
            return originInvoker.getUrl();
        }

        @Override
        public boolean isAvailable() {
            RpcContext.getServiceContext().setConsumerUrl(newConsumerUrl);
            return originInvoker.isAvailable();
        }

        @Override
        public void destroy() {
            RpcContext.getServiceContext().setConsumerUrl(newConsumerUrl);
            originInvoker.destroy();
        }
    }

    @Override
    public String toString() {
        return "ServiceDiscoveryRegistryDirectory(" + "registry: "
                + getUrl().getAddress() + ", subscribed key: "
                + (serviceListener == null || CollectionUtils.isEmpty(serviceListener.getServiceNames())
                        ? getConsumerUrl().getServiceKey()
                        : serviceListener.getServiceNames().toString())
                + ")-"
                + super.toString();
    }
}

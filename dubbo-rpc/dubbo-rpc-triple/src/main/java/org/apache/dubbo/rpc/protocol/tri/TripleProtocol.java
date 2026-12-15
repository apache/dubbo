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
import org.apache.dubbo.common.threadpool.manager.ExecutorRepository;
import org.apache.dubbo.common.utils.ConcurrentHashMapUtils;
import org.apache.dubbo.common.utils.ExecutorUtil;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.remoting.Constants;
import org.apache.dubbo.remoting.RemotingServer;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.remoting.api.pu.DefaultPuHandler;
import org.apache.dubbo.remoting.exchange.PortUnificationExchanger;
import org.apache.dubbo.rpc.DefaultProtocolServer;
import org.apache.dubbo.rpc.Exporter;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.PathResolver;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.protocol.AbstractProtocol;
import org.apache.dubbo.rpc.protocol.tri.compressor.DeCompressor;
import org.apache.dubbo.rpc.protocol.tri.rest.mapping.DefaultRequestMappingRegistry;
import org.apache.dubbo.rpc.protocol.tri.rest.mapping.RequestMappingRegistry;
import org.apache.dubbo.rpc.protocol.tri.service.TriBuiltinService;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;

import io.grpc.health.v1.HealthCheckResponse.ServingStatus;

import static org.apache.dubbo.common.constants.CommonConstants.DEFAULT_CLIENT_THREADPOOL;
import static org.apache.dubbo.common.constants.CommonConstants.THREADPOOL_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.THREAD_NAME_KEY;
import static org.apache.dubbo.config.Constants.CLIENT_THREAD_POOL_NAME;
import static org.apache.dubbo.config.Constants.SERVER_THREAD_POOL_NAME;
import static org.apache.dubbo.rpc.Constants.H2_SETTINGS_IGNORE_1_0_0_KEY;
import static org.apache.dubbo.rpc.Constants.H2_SETTINGS_OPENAPI_ENABLED;
import static org.apache.dubbo.rpc.Constants.H2_SETTINGS_RESOLVE_FALLBACK_TO_DEFAULT_KEY;
import static org.apache.dubbo.rpc.Constants.H2_SETTINGS_REST_ENABLED;
import static org.apache.dubbo.rpc.Constants.H2_SETTINGS_SUPPORT_NO_LOWER_HEADER_KEY;
import static org.apache.dubbo.rpc.Constants.H2_SETTINGS_VERBOSE_ENABLED;

public class TripleProtocol extends AbstractProtocol {

    private final PathResolver pathResolver;
    private final RequestMappingRegistry mappingRegistry;
    private final TriBuiltinService triBuiltinService;
    private final String acceptEncodings;
    // Serialize route ownership changes and health publication, including unexport.
    private final Object exportLock = new Object();

    public static boolean CONVERT_NO_LOWER_HEADER = true;
    public static boolean IGNORE_1_0_0_VERSION = false;
    public static boolean RESOLVE_FALLBACK_TO_DEFAULT = true;
    public static boolean VERBOSE_ENABLED = false;
    public static boolean REST_ENABLED = true;
    public static boolean OPENAPI_ENABLED = false;

    public TripleProtocol(FrameworkModel frameworkModel) {
        this.frameworkModel = frameworkModel;
        triBuiltinService = new TriBuiltinService(frameworkModel);
        pathResolver = frameworkModel.getDefaultExtension(PathResolver.class);
        mappingRegistry = frameworkModel.getOrRegisterBean(DefaultRequestMappingRegistry.class);
        acceptEncodings = String.join(",", frameworkModel.getSupportedExtensions(DeCompressor.class));

        // init global settings
        Configuration globalConf = ConfigurationUtils.getGlobalConfiguration(frameworkModel.defaultApplication());
        CONVERT_NO_LOWER_HEADER = globalConf.getBoolean(H2_SETTINGS_SUPPORT_NO_LOWER_HEADER_KEY, true);
        IGNORE_1_0_0_VERSION = globalConf.getBoolean(H2_SETTINGS_IGNORE_1_0_0_KEY, false);
        RESOLVE_FALLBACK_TO_DEFAULT = globalConf.getBoolean(H2_SETTINGS_RESOLVE_FALLBACK_TO_DEFAULT_KEY, true);
        VERBOSE_ENABLED = globalConf.getBoolean(H2_SETTINGS_VERBOSE_ENABLED, false);
        REST_ENABLED = globalConf.getBoolean(H2_SETTINGS_REST_ENABLED, true);
        OPENAPI_ENABLED = globalConf.getBoolean(H2_SETTINGS_OPENAPI_ENABLED, false);

        ServletExchanger.init(globalConf);
        Http3Exchanger.init(globalConf);

        this.frameworkModel.getBeanFactory().registerBean(new TripleGracefulShutdown(this));
    }

    @Override
    public int getDefaultPort() {
        return 50051;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> Exporter<T> export(Invoker<T> invoker) throws RpcException {
        Objects.requireNonNull(invoker, "service invoker == null");
        Objects.requireNonNull(invoker.getInterface(), "service type == null");
        URL url = Objects.requireNonNull(invoker.getUrl(), "service url == null");
        synchronized (exportLock) {
            // Validation must not happen after a shared listener can dispatch this service.
            optimizeSerialization(url);
            String key = serviceKey(url);
            Exporter<?> existing = exporterMap.get(key);
            if (existing != null) {
                // Re-exporting the same service must not steal the existing exporter's routes.
                return (Exporter<T>) existing;
            }

            Map<String, String> capabilities = url.getServiceModel() == null
                    ? null
                    : TripleContentType.capabilities(url, url.getServiceModel().getServiceModel(), REST_ENABLED);
            TripleExporter<T> exporter = new TripleExporter<>(invoker, url, key);
            try {
                exporter.snapshotPaths();
                exporter.invokerAdded = invokers.add(invoker);
                // Registration may throw after adding only some of its mappings.
                exporter.pathRegistered = true;
                pathResolver.register(invoker);
                if (exporter.restEnabled) {
                    exporter.restRegistered = true;
                    mappingRegistry.register(invoker);
                }
                ExecutorRepository.getInstance(url.getOrDefaultApplicationModel())
                        .createExecutorIfAbsent(ExecutorUtil.setThreadName(url, SERVER_THREAD_POOL_NAME));
                bindServerPort(url);
                if (exporterMap.putIfAbsent(key, exporter) != null) {
                    throw new RpcException("A concurrent exporter already owns " + key);
                }
                exporter.healthPublished = true;
                setServiceStatus(url, true);
                // Publish only after the listener and all routes are ready.
                if (capabilities != null && url.getServiceModel().getServiceMetadata() != null) {
                    url.getServiceModel()
                            .getServiceMetadata()
                            .addAttribute("tri.capabilities." + url.getPort(), capabilities);
                }
                return exporter;
            } catch (Throwable failure) {
                exporter.unexported = true;
                clean(failure, () -> exporter.cleanup(failure, true));
                throw propagate(failure);
            }
        }
    }

    private final class TripleExporter<T> implements Exporter<T> {
        private final Invoker<T> invoker;
        private final URL url;
        private final String key;
        private final boolean restEnabled = REST_ENABLED;
        private final Map<String, Invoker<?>> previousPaths = new LinkedHashMap<>();
        private boolean invokerAdded;
        private boolean pathRegistered;
        private boolean restRegistered;
        private boolean healthPublished;
        private boolean unexported;

        private TripleExporter(Invoker<T> invoker, URL url, String key) {
            this.invoker = invoker;
            this.url = url;
            this.key = key;
        }

        private void snapshotPaths() {
            String serviceInterface = url.getServiceModel().getServiceModel().getInterfaceName();
            String path = url.getPath();
            int index = path.lastIndexOf('/');
            String fallbackPath = index == -1 ? serviceInterface : path.substring(0, index + 1) + serviceInterface;
            snapshotPath(url.getServiceKey());
            snapshotPath(URL.buildKey(path, url.getGroup(), url.getVersion()));
            snapshotPath(serviceInterface);
            snapshotPath(fallbackPath);
        }

        private void snapshotPath(String path) {
            previousPaths.put(path, pathResolver.resolve(path, null, null));
        }

        @Override
        public Invoker<T> getInvoker() {
            return invoker;
        }

        @Override
        public void unexport() {
            synchronized (exportLock) {
                if (unexported) {
                    return;
                }
                unexported = true;
                Throwable failure = cleanup(null, false);
                if (failure != null) {
                    throw propagate(failure);
                }
            }
        }

        private Throwable cleanup(Throwable failure, boolean rollback) {
            // Do not let invoker destruction or one registry's failure skip another cleanup.
            failure = clean(failure, () -> exporterMap.remove(key, this));
            if (invokerAdded) {
                failure = clean(failure, () -> invokers.remove(invoker));
            }
            if (pathRegistered) {
                failure = clean(failure, () -> pathResolver.unregister(invoker));
                for (Map.Entry<String, Invoker<?>> entry : previousPaths.entrySet()) {
                    Invoker<?> previous = entry.getValue();
                    if (previous != null && previous != invoker) {
                        failure = clean(failure, () -> {
                            if (invokers.contains(previous) || (rollback && previous.isAvailable())) {
                                // A later owner wins; never overwrite a replacement during cleanup.
                                pathResolver.addIfAbsent(entry.getKey(), previous);
                            }
                        });
                    }
                }
            }
            if (restRegistered) {
                failure = clean(failure, () -> mappingRegistry.unregister(invoker));
            }
            if (healthPublished) {
                failure = clean(failure, () -> clearServiceStatus(url.getServiceKey(), rollback));
                failure = clean(failure, () -> clearServiceStatus(url.getServiceInterface(), rollback));
            }
            if (invokerAdded) {
                failure = clean(failure, invoker::destroy);
            }
            // Listeners/executors are shared by protocols and services. Do not close them here,
            // even if binding succeeded before a later step failed. Protocol destruction owns them.
            return failure;
        }

        @Override
        public void register() {}

        @Override
        public void unregister() {}
    }

    private static Throwable clean(Throwable failure, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (Throwable secondary) {
            if (failure == null) {
                return secondary;
            }
            if (failure != secondary) {
                failure.addSuppressed(secondary);
            }
        }
        return failure;
    }

    private static RuntimeException propagate(Throwable failure) {
        if (failure instanceof Error) {
            throw (Error) failure;
        }
        return failure instanceof RuntimeException ? (RuntimeException) failure : new RpcException(failure);
    }

    private void clearServiceStatus(String service, boolean rollback) {
        if (!triBuiltinService.enable()) {
            return;
        }
        for (Exporter<?> exporter : exporterMap.values()) {
            URL other = exporter.getInvoker().getUrl();
            if (service.equals(other.getServiceKey()) || service.equals(other.getServiceInterface())) {
                triBuiltinService.getHealthStatusManager().setStatus(service, ServingStatus.SERVING);
                return;
            }
        }
        if (rollback) {
            triBuiltinService.getHealthStatusManager().clearStatus(service);
        } else {
            triBuiltinService.getHealthStatusManager().setStatus(service, ServingStatus.NOT_SERVING);
        }
    }

    private void setServiceStatus(URL url, boolean serving) {
        if (triBuiltinService.enable()) {
            ServingStatus status = serving ? ServingStatus.SERVING : ServingStatus.NOT_SERVING;
            triBuiltinService.getHealthStatusManager().setStatus(url.getServiceKey(), status);
            triBuiltinService.getHealthStatusManager().setStatus(url.getServiceInterface(), status);
        }
    }

    private void bindServerPort(URL url) {
        boolean bindPort = true;

        if (ServletExchanger.isEnabled()) {
            int port = url.getParameter(Constants.BIND_PORT_KEY, url.getPort());
            Integer serverPort = ServletExchanger.getServerPort();
            if (serverPort == null) {
                if (NetUtils.isPortInUsed(port)) {
                    bindPort = false;
                }
            } else if (serverPort == port) {
                bindPort = false;
            }
            ServletExchanger.bind(url);
        }

        if (bindPort) {
            String addr = url.getAddress();
            ConcurrentHashMapUtils.computeIfAbsent(serverMap, addr, k -> {
                RemotingServer remotingServer = PortUnificationExchanger.bind(url, new DefaultPuHandler());
                return new DefaultProtocolServer(remotingServer);
            });
        }

        Http3Exchanger.bind(url);
    }

    @Override
    public <T> Invoker<T> refer(Class<T> type, URL url) throws RpcException {
        optimizeSerialization(url);
        ExecutorService streamExecutor = getOrCreateStreamExecutor(url.getOrDefaultApplicationModel(), url);
        AbstractConnectionClient connectionClient = "1.1".equals(url.getParameter(TripleContentType.HTTP_VERSION))
                ? null
                : Http3Exchanger.isEnabled(url)
                        ? Http3Exchanger.connect(url)
                        : PortUnificationExchanger.connect(url, new DefaultPuHandler());
        TripleInvoker<T> invoker =
                new TripleInvoker<>(type, url, acceptEncodings, connectionClient, invokers, streamExecutor);
        invokers.add(invoker);
        return invoker;
    }

    private ExecutorService getOrCreateStreamExecutor(ApplicationModel applicationModel, URL url) {
        url = url.addParameter(THREAD_NAME_KEY, CLIENT_THREAD_POOL_NAME)
                .addParameterIfAbsent(THREADPOOL_KEY, DEFAULT_CLIENT_THREADPOOL);
        ExecutorService executor =
                ExecutorRepository.getInstance(applicationModel).createExecutorIfAbsent(url);
        Objects.requireNonNull(executor, String.format("No available executor found in %s", url));
        return executor;
    }

    @Override
    protected <T> Invoker<T> protocolBindingRefer(Class<T> type, URL url) throws RpcException {
        return null;
    }

    @Override
    public void destroy() {
        if (logger.isInfoEnabled()) {
            logger.info("Destroying protocol [{}] ...", getClass().getSimpleName());
        }
        PortUnificationExchanger.close(frameworkModel);
        Http3Exchanger.close(frameworkModel);
        pathResolver.destroy();
        if (REST_ENABLED) {
            mappingRegistry.destroy();
        }
        super.destroy();
    }
}

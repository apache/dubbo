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
package org.apache.dubbo.mcp.core;

import org.apache.dubbo.common.config.Configuration;
import org.apache.dubbo.common.config.ConfigurationUtils;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.common.constants.LoggerCodeConstants;
import org.apache.dubbo.common.deploy.ApplicationDeployListener;
import org.apache.dubbo.common.extension.Activate;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.resource.Disposable;
import org.apache.dubbo.common.threadpool.manager.FrameworkExecutorRepository;
import org.apache.dubbo.common.utils.CollectionUtils;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.bootstrap.builders.InternalServiceConfigBuilder;
import org.apache.dubbo.mcp.McpConstant;
import org.apache.dubbo.mcp.tool.DubboMcpGenericCaller;
import org.apache.dubbo.mcp.tool.DubboOpenApiToolConverter;
import org.apache.dubbo.mcp.tool.DubboServiceToolRegistry;
import org.apache.dubbo.mcp.transport.DubboMcpSseTransportProvider;
import org.apache.dubbo.mcp.transport.DubboMcpStreamableTransportProvider;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ProviderModel;
import org.apache.dubbo.rpc.protocol.tri.rest.openapi.DefaultOpenAPIService;

import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ExecutorService;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.spec.McpSchema;

import static org.apache.dubbo.metadata.util.MetadataServiceVersionUtils.V1;

// The MCP transport types this listener references are provided by the optional MCP SDK
// (io.modelcontextprotocol.sdk:mcp), which is not bundled into the shaded dubbo jar. Keep the
// extension deactivated on classpaths without the SDK so its registration does not fail with
// NoClassDefFoundError during instance injection (see ExtensionLoader.loadClassIfActive).
@Activate(onClass = "io.modelcontextprotocol.spec.McpServerTransportProvider")
public class McpApplicationDeployListener implements ApplicationDeployListener {

    private static final ErrorTypeAwareLogger logger =
            LoggerFactory.getErrorTypeAwareLogger(McpApplicationDeployListener.class);
    private DubboServiceToolRegistry toolRegistry;

    private boolean mcpEnable = true;

    private volatile ServiceConfig<McpSseService> sseServiceConfig;

    private volatile ServiceConfig<McpStreamableService> streamableServiceConfig;

    private static volatile DubboMcpSseTransportProvider dubboMcpSseTransportProvider;

    private static volatile DubboMcpStreamableTransportProvider dubboMcpStreamableTransportProvider;

    private McpAsyncServer mcpAsyncServer;

    private SharedMcpServerHolder sharedServerHolder;

    private String mcpProtocol;

    @Override
    public void onInitialize(ApplicationModel scopeModel) {}

    @Override
    public void onStarting(ApplicationModel applicationModel) {}

    public static DubboMcpSseTransportProvider getDubboMcpSseTransportProvider() {
        return dubboMcpSseTransportProvider;
    }

    public static DubboMcpStreamableTransportProvider getDubboMcpStreamableTransportProvider() {
        return dubboMcpStreamableTransportProvider;
    }

    @Override
    public void onStarted(ApplicationModel applicationModel) {
        Configuration globalConf = ConfigurationUtils.getGlobalConfiguration(applicationModel);
        mcpEnable = globalConf.getBoolean(McpConstant.SETTINGS_MCP_ENABLE, false);
        if (!mcpEnable) {
            logger.info("MCP service is disabled, skipping initialization");
            return;
        }
        try {
            logger.info("Initializing MCP server and dynamic service registration");

            String protocol = globalConf.getString(McpConstant.SETTINGS_MCP_PROTOCOL, "streamable");
            if (!"streamable".equals(protocol) && !"sse".equals(protocol)) {
                logger.error(
                        LoggerCodeConstants.COMMON_UNEXPECTED_EXCEPTION, "", "", "not support protocol " + protocol);
                return;
            }

            // Initialize service filter
            McpServiceFilter mcpServiceFilter = new McpServiceFilter(applicationModel);

            McpSchema.ServerCapabilities.ToolCapabilities toolCapabilities =
                    new McpSchema.ServerCapabilities.ToolCapabilities(true);
            McpSchema.ServerCapabilities serverCapabilities =
                    new McpSchema.ServerCapabilities(null, null, null, null, null, toolCapabilities);

            Integer sessionTimeout =
                    globalConf.getInt(McpConstant.SETTINGS_MCP_SESSION_TIMEOUT, McpConstant.DEFAULT_SESSION_TIMEOUT);

            FrameworkModel frameworkModel = applicationModel.getFrameworkModel();
            DefaultOpenAPIService defaultOpenAPIService = new DefaultOpenAPIService(frameworkModel);

            DubboOpenApiToolConverter toolConverter = new DubboOpenApiToolConverter(defaultOpenAPIService);

            DubboMcpGenericCaller genericCaller = new DubboMcpGenericCaller(applicationModel);

            SharedMcpServerHolder holder = frameworkModel
                    .getBeanFactory()
                    .getOrRegisterBean(SharedMcpServerHolder.class, type -> new SharedMcpServerHolder());
            DubboMcpStreamableTransportProvider streamableTransportProvider = null;
            DubboMcpSseTransportProvider sseTransportProvider = null;
            if ("streamable".equals(protocol)) {
                SharedServerEntry<DubboMcpStreamableTransportProvider> entry =
                        holder.acquireStreamable(applicationModel, sessionTimeout, serverCapabilities);
                streamableTransportProvider = entry.transportProvider;
                mcpAsyncServer = entry.server;
            } else {
                SharedServerEntry<DubboMcpSseTransportProvider> entry =
                        holder.acquireSse(applicationModel, sessionTimeout, serverCapabilities);
                sseTransportProvider = entry.transportProvider;
                mcpAsyncServer = entry.server;
            }
            this.sharedServerHolder = holder;
            this.mcpProtocol = protocol;

            toolRegistry = new DubboServiceToolRegistry(mcpAsyncServer, toolConverter, genericCaller, mcpServiceFilter);

            applicationModel.getBeanFactory().registerBean(toolRegistry);

            Collection<ProviderModel> providerModels =
                    applicationModel.getApplicationServiceRepository().allProviderModels();

            int registeredCount = 0;
            for (ProviderModel pm : providerModels) {
                int serviceRegisteredCount = toolRegistry.registerService(pm);
                registeredCount += serviceRegisteredCount;
            }

            if ("streamable".equals(protocol)) {
                exportMcpStreamableService(applicationModel, streamableTransportProvider);
            } else {
                exportMcpSSEService(applicationModel, sseTransportProvider);
            }
            logger.info(
                    "MCP server initialized successfully, {} existing tools registered, dynamic registration enabled",
                    registeredCount);
        } catch (Exception e) {
            if (toolRegistry != null) {
                toolRegistry.clearRegistry();
                toolRegistry = null;
            }
            if (sharedServerHolder != null && mcpProtocol != null) {
                sharedServerHolder.release(mcpProtocol, applicationModel);
                sharedServerHolder = null;
                mcpProtocol = null;
                mcpAsyncServer = null;
            }
            logger.error(
                    LoggerCodeConstants.COMMON_UNEXPECTED_EXCEPTION,
                    "",
                    "",
                    "MCP service initialization failed: " + e.getMessage(),
                    e);
        }
    }

    @Override
    public void onStopping(ApplicationModel applicationModel) {
        if (toolRegistry != null) {
            logger.info("MCP server stopping, clearing tool registry");
            toolRegistry.clearRegistry();
        }
    }

    @Override
    public void onStopped(ApplicationModel applicationModel) {
        if (mcpEnable && sharedServerHolder != null && mcpProtocol != null) {
            sharedServerHolder.release(mcpProtocol, applicationModel);
            sharedServerHolder = null;
            mcpProtocol = null;
            mcpAsyncServer = null;
        } else if (mcpEnable && mcpAsyncServer != null) {
            mcpAsyncServer.close();
            mcpAsyncServer = null;
        }
    }

    @Override
    public void onFailure(ApplicationModel applicationModel, Throwable cause) {}

    private void exportMcpSSEService(
            ApplicationModel applicationModel, DubboMcpSseTransportProvider transportProvider) {
        McpSseServiceImpl mcpSseServiceImpl =
                applicationModel.getBeanFactory().getOrRegisterBean(McpSseServiceImpl.class);
        mcpSseServiceImpl.setTransportProvider(transportProvider);

        ExecutorService internalServiceExecutor = applicationModel
                .getFrameworkModel()
                .getBeanFactory()
                .getBean(FrameworkExecutorRepository.class)
                .getInternalServiceExecutor();

        this.sseServiceConfig = InternalServiceConfigBuilder.<McpSseService>newBuilder(applicationModel)
                .interfaceClass(McpSseService.class)
                .protocol(CommonConstants.TRIPLE, McpConstant.MCP_SERVICE_PROTOCOL)
                .port(getRegisterPort(), String.valueOf(McpConstant.MCP_SERVICE_PORT))
                .registryId("internal-mcp-registry")
                .executor(internalServiceExecutor)
                .ref(mcpSseServiceImpl)
                .version(V1)
                .build();
        sseServiceConfig.export();
        logger.info("MCP service exported on: {}", sseServiceConfig.getExportedUrls());
    }

    private void exportMcpStreamableService(
            ApplicationModel applicationModel, DubboMcpStreamableTransportProvider transportProvider) {
        McpStreamableServiceImpl mcpStreamableServiceImpl =
                applicationModel.getBeanFactory().getOrRegisterBean(McpStreamableServiceImpl.class);
        mcpStreamableServiceImpl.setTransportProvider(transportProvider);

        ExecutorService internalServiceExecutor = applicationModel
                .getFrameworkModel()
                .getBeanFactory()
                .getBean(FrameworkExecutorRepository.class)
                .getInternalServiceExecutor();

        this.streamableServiceConfig = InternalServiceConfigBuilder.<McpStreamableService>newBuilder(applicationModel)
                .interfaceClass(McpStreamableService.class)
                .protocol(CommonConstants.TRIPLE, McpConstant.MCP_SERVICE_PROTOCOL)
                .port(getRegisterPort(), String.valueOf(McpConstant.MCP_SERVICE_PORT))
                .registryId("internal-mcp-registry")
                .executor(internalServiceExecutor)
                .ref(mcpStreamableServiceImpl)
                .version(V1)
                .build();
        streamableServiceConfig.export();
        logger.info("MCP service exported on: {}", streamableServiceConfig.getExportedUrls());
    }

    static final class SharedMcpServerHolder implements Disposable {

        private SharedServerEntry<DubboMcpStreamableTransportProvider> streamableEntry;
        private SharedServerEntry<DubboMcpSseTransportProvider> sseEntry;

        synchronized SharedServerEntry<DubboMcpStreamableTransportProvider> acquireStreamable(
                ApplicationModel applicationModel,
                Integer sessionTimeout,
                McpSchema.ServerCapabilities serverCapabilities) {
            if (streamableEntry == null) {
                DubboMcpStreamableTransportProvider transportProvider =
                        new DubboMcpStreamableTransportProvider(new ObjectMapper(), sessionTimeout);
                McpAsyncServer server = McpServer.async(transportProvider)
                        .capabilities(serverCapabilities)
                        .build();
                streamableEntry = new SharedServerEntry<>(transportProvider, server);
                dubboMcpStreamableTransportProvider = transportProvider;
            }
            streamableEntry.activeApplications.add(applicationModel);
            return streamableEntry;
        }

        synchronized SharedServerEntry<DubboMcpSseTransportProvider> acquireSse(
                ApplicationModel applicationModel,
                Integer sessionTimeout,
                McpSchema.ServerCapabilities serverCapabilities) {
            if (sseEntry == null) {
                DubboMcpSseTransportProvider transportProvider =
                        new DubboMcpSseTransportProvider(new ObjectMapper(), sessionTimeout);
                McpAsyncServer server = McpServer.async(transportProvider)
                        .capabilities(serverCapabilities)
                        .build();
                sseEntry = new SharedServerEntry<>(transportProvider, server);
                dubboMcpSseTransportProvider = transportProvider;
            }
            sseEntry.activeApplications.add(applicationModel);
            return sseEntry;
        }

        void release(String protocol, ApplicationModel applicationModel) {
            McpAsyncServer serverToClose = null;
            synchronized (this) {
                if ("streamable".equals(protocol) && streamableEntry != null) {
                    streamableEntry.activeApplications.remove(applicationModel);
                    if (streamableEntry.activeApplications.isEmpty()) {
                        SharedServerEntry<DubboMcpStreamableTransportProvider> entry = streamableEntry;
                        streamableEntry = null;
                        if (dubboMcpStreamableTransportProvider == entry.transportProvider) {
                            dubboMcpStreamableTransportProvider = null;
                        }
                        serverToClose = entry.server;
                    }
                } else if ("sse".equals(protocol) && sseEntry != null) {
                    sseEntry.activeApplications.remove(applicationModel);
                    if (sseEntry.activeApplications.isEmpty()) {
                        SharedServerEntry<DubboMcpSseTransportProvider> entry = sseEntry;
                        sseEntry = null;
                        if (dubboMcpSseTransportProvider == entry.transportProvider) {
                            dubboMcpSseTransportProvider = null;
                        }
                        serverToClose = entry.server;
                    }
                }
            }
            if (serverToClose != null) {
                serverToClose.close();
            }
        }

        @Override
        public void destroy() {
            McpAsyncServer streamableToClose = null;
            McpAsyncServer sseToClose = null;
            synchronized (this) {
                if (streamableEntry != null) {
                    SharedServerEntry<DubboMcpStreamableTransportProvider> entry = streamableEntry;
                    streamableEntry = null;
                    if (dubboMcpStreamableTransportProvider == entry.transportProvider) {
                        dubboMcpStreamableTransportProvider = null;
                    }
                    streamableToClose = entry.server;
                }
                if (sseEntry != null) {
                    SharedServerEntry<DubboMcpSseTransportProvider> entry = sseEntry;
                    sseEntry = null;
                    if (dubboMcpSseTransportProvider == entry.transportProvider) {
                        dubboMcpSseTransportProvider = null;
                    }
                    sseToClose = entry.server;
                }
            }
            if (streamableToClose != null) {
                streamableToClose.close();
            }
            if (sseToClose != null) {
                sseToClose.close();
            }
        }
    }

    static final class SharedServerEntry<T> {
        final T transportProvider;
        final McpAsyncServer server;
        final Set<ApplicationModel> activeApplications = Collections.newSetFromMap(new IdentityHashMap<>());

        SharedServerEntry(T transportProvider, McpAsyncServer server) {
            this.transportProvider = transportProvider;
            this.server = server;
        }
    }

    /**
     * Get the Mcp service register port.
     * First, try to get config from user configuration, if not found, get from protocol config.
     * Second, try to get config from protocol config, if not found, get a random available port.
     */
    private int getRegisterPort() {
        Configuration globalConf = ConfigurationUtils.getGlobalConfiguration(ApplicationModel.defaultModel());
        int mcpPort = globalConf.getInt(McpConstant.SETTINGS_MCP_PORT, -1);
        if (mcpPort != -1) {
            return mcpPort;
        }
        ApplicationModel applicationModel = ApplicationModel.defaultModel();
        Collection<ProtocolConfig> protocolConfigs =
                applicationModel.getApplicationConfigManager().getProtocols();
        if (CollectionUtils.isNotEmpty(protocolConfigs)) {
            for (ProtocolConfig protocolConfig : protocolConfigs) {
                if (CommonConstants.TRIPLE.equals(protocolConfig.getName())) {
                    return protocolConfig.getPort();
                }
            }
        }
        return NetUtils.getAvailablePort();
    }
}

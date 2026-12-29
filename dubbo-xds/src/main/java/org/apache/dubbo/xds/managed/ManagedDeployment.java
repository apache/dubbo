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
package org.apache.dubbo.xds.managed;

import org.apache.dubbo.common.config.Configuration;
import org.apache.dubbo.common.config.ConfigurationUtils;
import org.apache.dubbo.common.config.Environment;
import org.apache.dubbo.common.deploy.ApplicationDeployListener;
import org.apache.dubbo.common.deploy.DeployListenerAdapter;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.MetadataReportConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.context.ConfigManager;
import org.apache.dubbo.metadata.report.MetadataReportFactory;
import org.apache.dubbo.rpc.model.ApplicationModel;

import java.util.HashMap;
import java.util.Map;

import static org.apache.dubbo.common.constants.CommonConstants.SERVICE_NAME_MAPPING_KEY;

/** Application-scoped defaults. Explicit registries and unmanaged processes retain their normal lifecycle. */
public final class ManagedDeployment extends DeployListenerAdapter<ApplicationModel>
        implements ApplicationDeployListener {
    static final String SOCKET = "dubbo.xds.managed.socket";

    @Override
    public void onInitialize(ApplicationModel model) {
        Environment environment = model.modelEnvironment();
        Configuration config = environment.getConfiguration();
        String socket = config.getString(SOCKET);
        if (socket == null || socket.isEmpty() || !config.getBoolean("dubbo.xds.managed.enabled", true)) return;
        ConfigManager manager = model.getApplicationConfigManager();
        manager.loadConfigsOfTypeFromProps(RegistryConfig.class);
        if (!manager.getRegistries().isEmpty() || config.getString("dubbo.registry.address") != null) return;
        // A port-only config is refreshed as the default binary protocol during
        // property loading. Supply the managed default before that happens,
        // without changing programmatic, explicit or named protocols.
        if (manager.getProtocols().isEmpty()
                && config.getString("dubbo.protocol.name") == null
                && ConfigurationUtils.getSubIds(environment.getConfigurationMaps(), "dubbo.protocols.")
                        .isEmpty()) {
            environment.getAppConfiguration().addProperty("dubbo.protocol.name", "tri");
        }
        manager.loadConfigsOfTypeFromProps(ProtocolConfig.class);
        if (manager.getProtocols().isEmpty()) {
            manager.addProtocol(new ProtocolConfig(model, "tri", config.getInt("dubbo.protocol.port", 50051)));
        }
        if (manager.getProtocols().size() != 1) return;
        ProtocolConfig protocol = manager.getProtocols().iterator().next();
        if (!"tri".equals(protocol.getName())) return;
        int port = protocol.getPort() == null ? 50051 : protocol.getPort();
        if (port <= 0 || port > 65535) return;
        if (protocol.getPort() == null) protocol.setPort(port);
        // The workload name is only a fallback. A global DUBBO_APPLICATION_NAME
        // would override files, programmatic configuration and unrelated models.
        String defaultName = config.getString("dubbo.xds.managed.application");
        if (defaultName != null && !defaultName.isEmpty()) {
            ApplicationConfig current = manager.getApplication().orElse(null);
            if (current == null && config.getString("dubbo.application.name") == null) {
                // Apply before refresh() supplies Dubbo's generic default for a partial config.
                environment.getAppConfiguration().addProperty("dubbo.application.name", defaultName);
            } else if (current != null
                    && (current.getName() == null || current.getName().isEmpty())) {
                current.setName(config.getString("dubbo.application.name", defaultName));
            }
        }
        manager.loadConfigsOfTypeFromProps(ApplicationConfig.class);
        ApplicationConfig application = manager.getApplicationOrElseThrow();
        if (Boolean.TRUE.equals(application.getOnlyUseMetadataV2())
                || (application.getMetadataServiceProtocol() != null
                        && !"tri".equals(application.getMetadataServiceProtocol()))
                || (application.getMetadataServicePort() != null && application.getMetadataServicePort() != port)) {
            throw new IllegalStateException("Managed Triple requires MetadataService V1 on the workload port");
        }
        boolean useMetadataCenter = configureReport(model, config, manager);
        Map<String, String> parameters = new HashMap<>();
        if (protocol.getParameters() != null) parameters.putAll(protocol.getParameters());
        parameters.putIfAbsent(SERVICE_NAME_MAPPING_KEY, Boolean.toString(useMetadataCenter));
        protocol.setParameters(parameters);
        if (application.getEnableFileCache() == null) application.setEnableFileCache(false);
        application.setOnlyUseMetadataV2(false);
        application.setMetadataServiceProtocol("tri");
        application.setMetadataServicePort(port);
        if (config.getString("dubbo.consumer.check") == null) {
            environment.getAppConfiguration().addProperty("dubbo.consumer.check", "false");
        }
        if (config.getString("dubbo.consumer.protocol") == null) {
            environment.getAppConfiguration().addProperty("dubbo.consumer.protocol", "tri");
        }

        RegistryConfig registry = new RegistryConfig(model, "xds://localhost");
        registry.setRegisterMode("instance");
        registry.setUseAsConfigCenter(false);
        registry.setUseAsMetadataCenter(false);
        Map<String, String> params = new HashMap<>();
        params.put("registry-type", "service");
        params.put("file-cache", "false");
        String bootstrap = config.getString("dubbo.xds.managed.bootstrap");
        if (bootstrap != null) params.put("xds.bootstrap.file", bootstrap);
        registry.setParameters(params);
        manager.addRegistry(registry);
        ManagedWorkload.enable(model, socket, port, useMetadataCenter);
    }

    // Only the managed path reads these variables. Never combine injected credentials with
    // an address from application configuration, or implicitly enable an explicit report.
    static boolean configureReport(ApplicationModel model, Configuration config, ConfigManager manager) {
        Boolean enabled = config.getBoolean("dubbo.xds.managed.metadata-center", (Boolean) null);
        if (Boolean.FALSE.equals(enabled)) return false;
        String prefix = "dubbo.xds.managed.report.";
        String address = config.getString(prefix + "address");
        if (enabled == null && address == null) return false;
        manager.loadConfigsOfTypeFromProps(MetadataReportConfig.class);
        MetadataReportConfig report;
        if (manager.getMetadataConfigs().isEmpty() && address != null) {
            if (!address.matches("(nacos|zookeeper)://[a-zA-Z0-9.-]+:[0-9]{1,5}")) {
                throw new IllegalStateException("Invalid managed metadata address");
            }
            String backend = address.substring(0, address.indexOf(':'));
            if (!model.getExtensionLoader(MetadataReportFactory.class).hasExtension(backend)) {
                if (enabled == null) return false;
                throw missingAdapter(backend);
            }
            String username = config.getString(prefix + "username");
            String password = config.getString(prefix + "password");
            if ((username == null) != (password == null)) {
                throw new IllegalStateException("Incomplete managed metadata credentials");
            }
            report = new MetadataReportConfig(model, address);
            report.setCheck(false);
            report.setUsername(username);
            report.setPassword(password);
            String namespace = config.getString(prefix + "namespace");
            if ("nacos".equals(backend)) {
                Map<String, String> params = new HashMap<>();
                params.put("nacos.check", "false");
                if (namespace != null && !namespace.isEmpty()) params.put("namespace", namespace);
                report.setParameters(params);
            }
            report.refresh();
            if (!address.equals(report.getAddress()) || !backend.equals(report.getProtocol())) {
                throw new IllegalStateException("Conflicting managed metadata address");
            }
            manager.addMetadataReport(report);
        } else {
            if (enabled == null) return false;
            if (manager.getMetadataConfigs().size() != 1) {
                throw new IllegalStateException("Managed mapping requires exactly one explicit metadata center");
            }
            report = manager.getMetadataConfigs().iterator().next();
            report.refresh();
            if (!"nacos".equals(report.getProtocol()) && !"zookeeper".equals(report.getProtocol())) {
                throw new IllegalStateException("Managed mapping requires Nacos or ZooKeeper");
            }
            if (!model.getExtensionLoader(MetadataReportFactory.class).hasExtension(report.getProtocol())) {
                throw missingAdapter(report.getProtocol());
            }
        }
        if (report.getReportMetadata() == null) report.setReportMetadata(true);
        return true;
    }

    private static IllegalStateException missingAdapter(String backend) {
        return new IllegalStateException("Managed metadata requires org.apache.dubbo:dubbo-metadata-report-" + backend
                + " and its runtime client dependencies");
    }

    @Override
    public void onCompletion(ApplicationModel model) {
        ManagedWorkload workload = ManagedWorkload.get(model);
        if (workload != null) workload.started();
    }

    @Override
    public void onStopping(ApplicationModel model) {
        ManagedWorkload workload = ManagedWorkload.get(model);
        if (workload != null) workload.drain(ConfigurationUtils.getServerShutdownTimeout(model));
    }

    @Override
    public void onFailure(ApplicationModel model, Throwable cause) {
        onStopping(model);
    }
}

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
package org.apache.dubbo.xds.registry;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.metadata.MetadataInfo;
import org.apache.dubbo.metadata.MetadataService;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.ProxyFactory;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ConsumerModel;
import org.apache.dubbo.xds.security.NativeTlsAdapter;
import org.apache.dubbo.xds.traffic.XdsAdmissionInvoker;
import org.apache.dubbo.xds.traffic.XdsMetadataFaultInvoker;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** All probes and full metadata lookups use the selected endpoint directly. */
final class PointToPointMetadataFetcher implements MetadataFetcher {
    private final ApplicationModel application;

    PointToPointMetadataFetcher(ApplicationModel application) {
        this.application = application;
    }

    @Override
    public MetadataInfo fetch(XdsEndpoint business, XdsEndpoint endpoint, MetadataEntryOptions options)
            throws Exception {
        return fetch(business, endpoint, options, null);
    }

    @Override
    public MetadataInfo fetch(
            XdsEndpoint business, XdsEndpoint endpoint, MetadataEntryOptions options, RevisionCache revisions)
            throws Exception {
        int workloadPort = GatewayRoute.workloadPort(business);
        Map<String, String> parameters = new HashMap<>();
        parameters.put("interface", MetadataService.class.getName());
        parameters.put("group", options.group);
        parameters.put("version", MetadataService.VERSION);
        parameters.put("timeout", Integer.toString(options.timeoutMillis));
        parameters.put("retries", "0");
        parameters.put("check", "false");
        parameters.put("side", "consumer");
        parameters.put("reference.filter", "-default");
        parameters.put("application", application.getApplicationName());
        URL url = new URL(
                        options.protocol,
                        endpoint.getHost(),
                        endpoint.getPort(),
                        MetadataService.class.getName(),
                        parameters)
                .setScopeModel(application.getInternalModule());
        url = url.putAttribute(XdsEndpoint.ATTRIBUTE, endpoint);
        url = NativeTlsAdapter.decorate(url);
        ConsumerModel model = application
                .getInternalModule()
                .registerInternalConsumer(
                        MetadataService.class,
                        url,
                        application.getInternalModule().getServiceRepository().registerService(MetadataService.class));
        url = url.setServiceModel(model);
        Protocol protocol = application.getExtensionLoader(Protocol.class).getExtension(options.protocol, false);
        Invoker<MetadataService> invoker = null;
        try {
            invoker = protocol.refer(MetadataService.class, url);
            if ("tri".equals(options.protocol)) {
                invoker = new XdsMetadataFaultInvoker<>(new XdsAdmissionInvoker<>(invoker, endpoint), endpoint);
            }
            MetadataService service = application
                    .getExtensionLoader(ProxyFactory.class)
                    .getAdaptiveExtension()
                    .getProxy(invoker);
            MetadataInfo result = new MetadataInfo(options.application);
            MetadataInfo shared = revisions == null ? null : revisions.lookup(service, options, endpoint);
            List<MetadataInfo> infos = shared == null ? service.getMetadataInfos() : Collections.singletonList(shared);
            if (shared != null) result.setRevision(shared.getRevision());
            if (infos == null) {
                throw new IllegalStateException("MetadataService V1 returned no metadata response");
            }
            for (MetadataInfo info : infos) {
                if (info == null) {
                    continue;
                }
                for (MetadataInfo.ServiceInfo exported : info.getServices().values()) {
                    if (business.getTarget().getProtocol().equals(exported.getProtocol())
                            && workloadPort == exported.getPort()) {
                        // The directory matches ServiceInfo against the dial address, not the remote port.
                        MetadataInfo.ServiceInfo routed = exported;
                        if (shared != null || workloadPort != business.getPort()) {
                            routed = new MetadataInfo.ServiceInfo(
                                    exported.getName(),
                                    exported.getGroup(),
                                    exported.getVersion(),
                                    exported.getProtocol(),
                                    business.getPort(),
                                    exported.getPath(),
                                    new HashMap<>(exported.getParams()));
                        }
                        result.getServices().put(exported.getMatchKey(), routed);
                    }
                }
            }
            if (infos.isEmpty()) {
                for (String exported : service.getExportedURLs()) {
                    URL provider = URL.valueOf(exported).setScopeModel(application);
                    if (business.getTarget().getProtocol().equals(provider.getProtocol())
                            && workloadPort == provider.getPort()) {
                        result.addService(provider.setPort(business.getPort()));
                    }
                }
            }
            result.init();
            return result;
        } finally {
            if (invoker != null) {
                invoker.destroy();
            }
            application.getInternalModule().getServiceRepository().unregisterConsumer(model);
        }
    }
}

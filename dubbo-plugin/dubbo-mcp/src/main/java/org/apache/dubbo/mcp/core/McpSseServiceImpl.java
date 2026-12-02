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

import org.apache.dubbo.common.resource.Disposable;
import org.apache.dubbo.common.stream.StreamObserver;
import org.apache.dubbo.mcp.transport.DubboMcpSseTransportProvider;
import org.apache.dubbo.remoting.http12.message.ServerSentEvent;

public class McpSseServiceImpl implements McpSseService, Disposable {

    private volatile DubboMcpSseTransportProvider transportProvider = null;

    @Override
    public void get(StreamObserver<ServerSentEvent<String>> responseObserver) {
        resolveTransportProvider().handleRequest(responseObserver);
    }

    @Override
    public void post() {
        resolveTransportProvider().handleRequest(null);
    }

    private DubboMcpSseTransportProvider resolveTransportProvider() {
        DubboMcpSseTransportProvider provider = transportProvider;
        if (provider == null) {
            synchronized (this) {
                provider = transportProvider;
                if (provider == null) {
                    provider = getTransportProvider();
                    transportProvider = provider;
                }
            }
        }
        return provider;
    }

    void setTransportProvider(DubboMcpSseTransportProvider transportProvider) {
        this.transportProvider = transportProvider;
    }

    DubboMcpSseTransportProvider getTransportProvider() {
        DubboMcpSseTransportProvider provider = transportProvider;
        return provider != null ? provider : McpApplicationDeployListener.getDubboMcpSseTransportProvider();
    }

    @Override
    public void destroy() {}
}

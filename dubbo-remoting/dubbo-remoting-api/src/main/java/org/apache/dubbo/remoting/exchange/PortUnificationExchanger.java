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
package org.apache.dubbo.remoting.exchange;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.remoting.ChannelHandler;
import org.apache.dubbo.remoting.RemotingException;
import org.apache.dubbo.remoting.RemotingServer;
import org.apache.dubbo.remoting.api.connection.AbstractConnectionClient;
import org.apache.dubbo.remoting.api.pu.AbstractPortUnificationServer;
import org.apache.dubbo.remoting.api.pu.PortUnificationTransporter;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import static org.apache.dubbo.common.constants.LoggerCodeConstants.PROTOCOL_ERROR_CLOSE_SERVER;

public class PortUnificationExchanger {

    private static final ErrorTypeAwareLogger log =
            LoggerFactory.getErrorTypeAwareLogger(PortUnificationExchanger.class);
    private static final ConcurrentMap<String, RemotingServer> servers = new ConcurrentHashMap<>();

    public static RemotingServer bind(URL url, ChannelHandler handler) {
        // Publish ownership before registering protocols, including when registration fails.
        // The same lock protects binding, protocol registration and closing.
        synchronized (servers) {
            String addr = url.getAddress();
            RemotingServer server = servers.get(addr);
            if (server != null && server.isClosed()) {
                // A close that outlived its caller's budget is confirmed later; drop the stale ownership then.
                servers.remove(addr, server);
                server = null;
            }
            if (server == null) {
                try {
                    server = getTransporter(url).bind(url, handler);
                } catch (RemotingException e) {
                    throw new RuntimeException(e);
                }
                servers.put(addr, server);
            } else {
                if (server.getUrl().getOrDefaultFrameworkModel() != url.getOrDefaultFrameworkModel()) {
                    throw new IllegalStateException(
                            "Port unification address " + addr + " belongs to another framework");
                }
                if (((AbstractPortUnificationServer) server).isClosing()) {
                    throw new IllegalStateException("Port unification server at " + addr + " is closing");
                }
            }
            ((AbstractPortUnificationServer) server).addSupportedProtocol(url, handler);
            return server;
        }
    }

    public static AbstractConnectionClient connect(URL url, ChannelHandler handler) {
        final AbstractConnectionClient connectionClient;
        try {
            connectionClient = getTransporter(url).connect(url, handler);
        } catch (RemotingException e) {
            throw new RuntimeException(e);
        }
        return connectionClient;
    }

    public static void close() {
        closeServers(null);
    }

    public static void close(FrameworkModel frameworkModel) {
        closeServers(Objects.requireNonNull(frameworkModel, "frameworkModel"));
    }

    private static void closeServers(FrameworkModel frameworkModel) {
        for (Map.Entry<String, RemotingServer> entry : new ArrayList<>(servers.entrySet())) {
            synchronized (servers) {
                RemotingServer server = servers.get(entry.getKey());
                try {
                    // Do not close a replacement bound after the snapshot, or a different owner's server.
                    if (server != entry.getValue()
                            || frameworkModel != null
                                    && server.getUrl().getOrDefaultFrameworkModel() != frameworkModel) {
                        continue;
                    }
                    server.startClose();
                    server.close();
                    if (server.isClosed()) {
                        servers.remove(entry.getKey(), server);
                    } else {
                        throw new IllegalStateException(
                                "Port unification server at " + entry.getKey() + " is not closed");
                    }
                } catch (Throwable throwable) {
                    // Retain ownership until a retry completes and the server reports closed.
                    log.error(PROTOCOL_ERROR_CLOSE_SERVER, "", "", "Close port unification server failed", throwable);
                }
            }
        }
    }

    // for test
    public static ConcurrentMap<String, RemotingServer> getServers() {
        return servers;
    }

    public static PortUnificationTransporter getTransporter(URL url) {
        return url.getOrDefaultFrameworkModel()
                .getExtensionLoader(PortUnificationTransporter.class)
                .getAdaptiveExtension();
    }
}

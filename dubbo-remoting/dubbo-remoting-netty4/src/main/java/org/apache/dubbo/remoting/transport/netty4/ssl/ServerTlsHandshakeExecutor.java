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
package org.apache.dubbo.remoting.transport.netty4.ssl;

import org.apache.dubbo.common.config.Configuration;
import org.apache.dubbo.common.config.ConfigurationUtils;
import org.apache.dubbo.common.resource.Disposable;
import org.apache.dubbo.common.utils.NamedThreadFactory;
import org.apache.dubbo.rpc.model.ApplicationModel;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Application-owned executor for server TLS delegated tasks.
 *
 * @date 2026/11/29
 */
public final class ServerTlsHandshakeExecutor implements Disposable {

    static final String PREFIX = "dubbo.ssl.server-handshake.";
    private final ThreadPoolExecutor executor;

    public ServerTlsHandshakeExecutor(ApplicationModel applicationModel) {
        Configuration configuration = ConfigurationUtils.getGlobalConfiguration(applicationModel);
        if (!configuration.getBoolean(PREFIX + "enabled", true)) {
            executor = null;
            return;
        }

        int defaultThreads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() / 2));
        int threads = configuration.getInt(PREFIX + "threads", defaultThreads);
        int queueCapacity = configuration.getInt(PREFIX + "queue-capacity", 1024);
        if (threads <= 0 || queueCapacity <= 0) {
            throw new IllegalArgumentException(PREFIX + "threads and queue-capacity must be positive");
        }
        executor = new ThreadPoolExecutor(
                threads,
                threads,
                30,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                new NamedThreadFactory("DubboTlsHandshake", true),
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
    }

    Executor executor() {
        return executor;
    }

    @Override
    public void destroy() {
        if (executor != null) {
            // Let accepted Netty tasks finish and release their engine references.
            executor.shutdown();
        }
    }
}

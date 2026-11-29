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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandler;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies the executor passed to Netty for TLS delegated tasks.
 *
 * @date 2026/11/29
 */
class ServerTlsHandshakeExecutorTest {

    @Test
    void runsTasksOffThreadAndRejectsWhenQueueIsFull() throws Exception {
        FrameworkModel framework = new FrameworkModel();
        CountDownLatch release = new CountDownLatch(1);
        try {
            ApplicationModel application = framework.newApplication();
            Map<String, String> config = new HashMap<>();
            config.put(ServerTlsHandshakeExecutor.PREFIX + "threads", "1");
            config.put(ServerTlsHandshakeExecutor.PREFIX + "queue-capacity", "1");
            application.modelEnvironment().setAppExternalConfigMap(config);
            URL url = URL.valueOf("dubbo://127.0.0.1:20880").setScopeModel(application);
            SslContext sslContext = mock(SslContext.class);
            ByteBufAllocator allocator = ByteBufAllocator.DEFAULT;
            SslHandler handler = mock(SslHandler.class);
            when(sslContext.newHandler(same(allocator), any(Executor.class))).thenReturn(handler);
            assertSame(handler, SslContexts.newServerSslHandler(url, sslContext, allocator));
            verify(handler).setHandshakeTimeoutMillis(10000);

            ArgumentCaptor<Executor> captured = ArgumentCaptor.forClass(Executor.class);
            verify(sslContext).newHandler(same(allocator), captured.capture());
            Executor executor = captured.getValue();
            CompletableFuture<Thread> worker = new CompletableFuture<>();
            CompletableFuture<Void> queued = new CompletableFuture<>();
            executor.execute(() -> {
                worker.complete(Thread.currentThread());
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            Thread workerThread = worker.get(5, TimeUnit.SECONDS);
            assertNotEquals(Thread.currentThread(), workerThread);
            assertTrue(workerThread.getName().startsWith("DubboTlsHandshake"));
            executor.execute(() -> queued.complete(null));
            assertThrows(RejectedExecutionException.class, () -> executor.execute(() -> {}));

            application.destroy();
            assertThrows(RejectedExecutionException.class, () -> executor.execute(() -> {}));
            release.countDown();
            queued.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            framework.destroy();
        }
    }

    @Test
    void usesInlineNettyHandlerWhenOffloadIsDisabled() {
        FrameworkModel framework = new FrameworkModel();
        try {
            ApplicationModel application = framework.newApplication();
            application
                    .modelEnvironment()
                    .setAppExternalConfigMap(
                            Collections.singletonMap(ServerTlsHandshakeExecutor.PREFIX + "enabled", "false"));
            URL url = URL.valueOf("dubbo://127.0.0.1:20880?ssl.handshake.timeout=1250")
                    .setScopeModel(application);
            SslContext sslContext = mock(SslContext.class);
            ByteBufAllocator allocator = ByteBufAllocator.DEFAULT;
            SslHandler handler = mock(SslHandler.class);
            when(sslContext.newHandler(allocator)).thenReturn(handler);
            assertSame(handler, SslContexts.newServerSslHandler(url, sslContext, allocator));
            verify(sslContext).newHandler(allocator);
            verify(handler).setHandshakeTimeoutMillis(1250);
        } finally {
            framework.destroy();
        }
    }
}

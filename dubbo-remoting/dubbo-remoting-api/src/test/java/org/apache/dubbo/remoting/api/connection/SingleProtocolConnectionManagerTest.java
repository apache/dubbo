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
package org.apache.dubbo.remoting.api.connection;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.extension.ExtensionLoader;
import org.apache.dubbo.remoting.ChannelHandler;
import org.apache.dubbo.rpc.model.FrameworkModel;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Exercises connection reuse independently of transport callback timing.
 *
 * @date 2026-12-24
 */
class SingleProtocolConnectionManagerTest {

    @Test
    @SuppressWarnings("unchecked")
    void lateCloseDoesNotEvictReplacement() {
        FrameworkModel framework = mock(FrameworkModel.class);
        ExtensionLoader<ConnectionManager> loader = mock(ExtensionLoader.class);
        ConnectionManager transport = mock(ConnectionManager.class);
        when(framework.getExtensionLoader(ConnectionManager.class)).thenReturn(loader);
        when(loader.getExtension("netty4")).thenReturn(transport);

        URL url = URL.valueOf("tri://127.0.0.1:20880");
        ChannelHandler handler = mock(ChannelHandler.class);
        AbstractConnectionClient first = newClient();
        AbstractConnectionClient replacement = newClient();
        when(transport.connect(url, handler)).thenReturn(first, replacement);

        SingleProtocolConnectionManager manager = new SingleProtocolConnectionManager(framework);
        assertSame(first, manager.connect(url, handler));
        ArgumentCaptor<Runnable> close = ArgumentCaptor.forClass(Runnable.class);
        verify(first).addCloseListener(close.capture());

        // The last reference is gone, but the transport has not yet reported the close.
        assertTrue(first.release());
        assertSame(replacement, manager.connect(url, handler));

        close.getValue().run();
        assertSame(replacement, manager.connect(url, handler));
        verify(transport, times(2)).connect(url, handler);
    }

    private static AbstractConnectionClient newClient() {
        AbstractConnectionClient client = mock(
                AbstractConnectionClient.class, withSettings().useConstructor().defaultAnswer(CALLS_REAL_METHODS));
        client.increase();
        return client;
    }
}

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
package org.apache.dubbo.remoting.zookeeper.curator5;

import org.apache.dubbo.common.URL;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.apache.curator.framework.CuratorFramework;
import org.apache.curator.framework.CuratorFrameworkFactory;
import org.apache.curator.framework.listen.StandardListenerManager;
import org.apache.curator.framework.recipes.cache.ChildData;
import org.apache.curator.framework.recipes.cache.NodeCache;
import org.apache.curator.framework.recipes.cache.NodeCacheListener;
import org.apache.zookeeper.data.Stat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class Curator5ZookeeperClientNodeCacheTest {

    private static final String ZOOKEEPER_ADDRESS =
            "zookeeper://localhost:2181/org.apache.dubbo.configcenter.DemoConfigCenter";
    private static final String PATH = "/dubbo/config/demo";

    private static CuratorFrameworkFactory.Builder builder;
    private static MockedStatic<CuratorFrameworkFactory> curatorFrameworkFactoryMockedStatic;

    private final Queue<CuratorFramework> frameworkQueue = new ConcurrentLinkedQueue<>();
    private final List<Curator5ZookeeperClient> clients = new ArrayList<>();
    private final Map<Curator5ZookeeperClient, CuratorFramework> clientFrameworks = new IdentityHashMap<>();
    private final List<CuratorFramework> cacheFrameworks = new ArrayList<>();
    private final List<StandardListenerManager<NodeCacheListener>> listenerManagers = new ArrayList<>();

    private MockedConstruction<NodeCache> nodeCacheConstruction;
    private boolean failFirstNodeCacheStart;

    @BeforeAll
    static void beforeAll() {
        CuratorFrameworkFactory.Builder realBuilder = CuratorFrameworkFactory.builder();
        builder = spy(realBuilder);
        curatorFrameworkFactoryMockedStatic = mockStatic(CuratorFrameworkFactory.class);
        curatorFrameworkFactoryMockedStatic
                .when(CuratorFrameworkFactory::builder)
                .thenReturn(builder);
    }

    @BeforeEach
    void setUp() throws Exception {
        doAnswer(invocation -> frameworkQueue.poll()).when(builder).build();
        nodeCacheConstruction = mockConstruction(NodeCache.class, (mock, context) -> {
            int index = listenerManagers.size();
            cacheFrameworks.add((CuratorFramework) context.arguments().get(0));
            StandardListenerManager<NodeCacheListener> listenerManager = StandardListenerManager.standard();
            listenerManagers.add(listenerManager);
            when(mock.getListenable()).thenReturn(listenerManager);
            if (failFirstNodeCacheStart && index == 0) {
                doThrow(new Exception("start failed")).when(mock).start();
            }
        });
    }

    @AfterEach
    void tearDown() {
        for (Curator5ZookeeperClient client : clients) {
            client.close();
        }
        if (nodeCacheConstruction != null) {
            nodeCacheConstruction.close();
        }
    }

    @AfterAll
    static void afterAll() {
        curatorFrameworkFactoryMockedStatic.close();
    }

    @Test
    void testTwoClientsSamePathHaveIndependentNodeCaches() throws Exception {
        Curator5ZookeeperClient clientA = newClient();
        Curator5ZookeeperClient clientB = newClient();
        DataListener listenerA = mock(DataListener.class);
        DataListener listenerB = mock(DataListener.class);

        clientA.addDataListener(PATH, listenerA);
        clientB.addDataListener(PATH, listenerB);

        assertEquals(2, nodeCacheConstruction.constructed().size());
        CuratorFramework frameworkA = clientFrameworks.get(clientA);
        CuratorFramework frameworkB = clientFrameworks.get(clientB);
        assertNotSame(frameworkA, frameworkB);
        assertSame(frameworkA, cacheFrameworks.get(0));
        assertSame(frameworkB, cacheFrameworks.get(1));

        NodeCache nodeCacheA = nodeCache(0);
        NodeCache nodeCacheB = nodeCache(1);
        verify(nodeCacheA).start();
        verify(nodeCacheB).start();
        assertEquals(1, listenerManagers.get(0).size());
        assertEquals(1, listenerManagers.get(1).size());

        when(nodeCacheA.getCurrentData()).thenReturn(childData("value-a"));
        when(nodeCacheB.getCurrentData()).thenReturn(childData("value-b"));
        fireNodeChanged(listenerManagers.get(0));
        fireNodeChanged(listenerManagers.get(1));

        verify(listenerA).dataChanged(PATH, "value-a", EventType.NodeDataChanged);
        verify(listenerB).dataChanged(PATH, "value-b", EventType.NodeDataChanged);
    }

    @Test
    void testCloseOnlyClosesOwnNodeCache() throws Exception {
        Curator5ZookeeperClient clientA = newClient();
        Curator5ZookeeperClient clientB = newClient();
        DataListener listenerA = mock(DataListener.class);
        DataListener listenerB = mock(DataListener.class);

        clientA.addDataListener(PATH, listenerA);
        clientB.addDataListener(PATH, listenerB);

        NodeCache nodeCacheA = nodeCache(0);
        NodeCache nodeCacheB = nodeCache(1);
        verify(nodeCacheA).start();
        verify(nodeCacheB).start();
        assertEquals(1, listenerManagers.get(1).size());

        CuratorFramework frameworkA = clientFrameworks.get(clientA);
        CuratorFramework frameworkB = clientFrameworks.get(clientB);

        clientA.close();

        verify(nodeCacheA).close();
        verify(nodeCacheB, never()).close();
        verify(frameworkA).close();
        verify(frameworkB, never()).close();
        assertEquals(1, listenerManagers.get(1).size());

        when(nodeCacheB.getCurrentData()).thenReturn(childData("value-b"));
        fireNodeChanged(listenerManagers.get(1));

        verify(listenerB).dataChanged(PATH, "value-b", EventType.NodeDataChanged);
        verifyNoInteractions(listenerA);
    }

    @Test
    void testRemoveListenerDoesNotAffectOtherClient() throws Exception {
        Curator5ZookeeperClient clientA = newClient();
        Curator5ZookeeperClient clientB = newClient();
        DataListener listenerA = mock(DataListener.class);
        DataListener listenerB = mock(DataListener.class);

        clientA.addDataListener(PATH, listenerA);
        clientB.addDataListener(PATH, listenerB);

        NodeCache nodeCacheB = nodeCache(1);
        verify(nodeCacheB).start();
        assertEquals(1, listenerManagers.get(0).size());
        assertEquals(1, listenerManagers.get(1).size());

        clientA.removeDataListener(PATH, listenerA);

        assertEquals(0, listenerManagers.get(0).size());
        assertEquals(1, listenerManagers.get(1).size());

        when(nodeCacheB.getCurrentData()).thenReturn(childData("value-b"));
        fireNodeChanged(listenerManagers.get(1));

        verify(listenerB).dataChanged(PATH, "value-b", EventType.NodeDataChanged);
        verifyNoInteractions(listenerA);
    }

    @Test
    void testSameClientMultipleListenersShareOneNodeCache() throws Exception {
        Curator5ZookeeperClient client = newClient();
        DataListener listener1 = mock(DataListener.class);
        DataListener listener2 = mock(DataListener.class);

        client.addDataListener(PATH, listener1);
        client.addDataListener(PATH, listener2);

        assertEquals(1, nodeCacheConstruction.constructed().size());
        NodeCache nodeCache = nodeCache(0);
        verify(nodeCache, times(1)).start();
        assertEquals(2, listenerManagers.get(0).size());

        when(nodeCache.getCurrentData()).thenReturn(childData("shared-value"));
        fireNodeChanged(listenerManagers.get(0));

        verify(listener1).dataChanged(PATH, "shared-value", EventType.NodeDataChanged);
        verify(listener2).dataChanged(PATH, "shared-value", EventType.NodeDataChanged);

        client.removeDataListener(PATH, listener1);

        assertEquals(1, listenerManagers.get(0).size());
        when(nodeCache.getCurrentData()).thenReturn(childData("updated-value"));
        fireNodeChanged(listenerManagers.get(0));

        verify(listener2).dataChanged(PATH, "updated-value", EventType.NodeDataChanged);
        verify(listener1, times(1)).dataChanged(PATH, "shared-value", EventType.NodeDataChanged);
    }

    @Test
    void testNodeCacheStartFailureCleansUpEntry() throws Exception {
        failFirstNodeCacheStart = true;
        Curator5ZookeeperClient client = newClient();
        DataListener listener = mock(DataListener.class);

        Assertions.assertThrows(IllegalStateException.class, () -> client.addDataListener(PATH, listener));

        assertEquals(1, nodeCacheConstruction.constructed().size());
        NodeCache failedNodeCache = nodeCache(0);
        verify(failedNodeCache).start();
        verify(failedNodeCache).close();

        client.addDataListener(PATH, listener);

        assertEquals(2, nodeCacheConstruction.constructed().size());
        NodeCache retriedNodeCache = nodeCache(1);
        verify(retriedNodeCache).start();
        assertEquals(1, listenerManagers.get(1).size());

        when(retriedNodeCache.getCurrentData()).thenReturn(childData("recovered-value"));
        fireNodeChanged(listenerManagers.get(1));

        verify(listener).dataChanged(PATH, "recovered-value", EventType.NodeDataChanged);
    }

    private Curator5ZookeeperClient newClient() throws Exception {
        CuratorFramework framework = mock(CuratorFramework.class);
        when(framework.blockUntilConnected(anyInt(), any())).thenReturn(true);
        when(framework.getConnectionStateListenable()).thenReturn(StandardListenerManager.standard());
        frameworkQueue.add(framework);

        Curator5ZookeeperClient client = new Curator5ZookeeperClient(URL.valueOf(ZOOKEEPER_ADDRESS));
        clients.add(client);
        clientFrameworks.put(client, framework);
        return client;
    }

    private NodeCache nodeCache(int index) {
        return nodeCacheConstruction.constructed().get(index);
    }

    private static ChildData childData(String value) {
        Stat stat = new Stat();
        stat.setVersion(1);
        return new ChildData(PATH, stat, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void fireNodeChanged(StandardListenerManager<NodeCacheListener> listenerManager) {
        listenerManager.forEach(listener -> {
            try {
                listener.nodeChanged();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }
}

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
package org.apache.dubbo.common.config.configcenter;

import org.apache.dubbo.common.URL;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.common.config.configcenter.AbstractDynamicConfiguration.DEFAULT_THREAD_POOL_KEEP_ALIVE_TIME;
import static org.apache.dubbo.common.config.configcenter.AbstractDynamicConfiguration.DEFAULT_THREAD_POOL_PREFIX;
import static org.apache.dubbo.common.config.configcenter.AbstractDynamicConfiguration.DEFAULT_THREAD_POOL_SIZE;
import static org.apache.dubbo.common.config.configcenter.AbstractDynamicConfiguration.GROUP_PARAM_NAME;
import static org.apache.dubbo.common.config.configcenter.AbstractDynamicConfiguration.PARAM_NAME_PREFIX;
import static org.apache.dubbo.common.config.configcenter.AbstractDynamicConfiguration.THREAD_POOL_KEEP_ALIVE_TIME_PARAM_NAME;
import static org.apache.dubbo.common.config.configcenter.AbstractDynamicConfiguration.THREAD_POOL_PREFIX_PARAM_NAME;
import static org.apache.dubbo.common.config.configcenter.AbstractDynamicConfiguration.THREAD_POOL_SIZE_PARAM_NAME;
import static org.apache.dubbo.common.config.configcenter.AbstractDynamicConfiguration.TIMEOUT_PARAM_NAME;
import static org.apache.dubbo.common.config.configcenter.DynamicConfiguration.DEFAULT_GROUP;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AbstractDynamicConfiguration} Test
 *
 * @since 2.7.5
 */
class AbstractDynamicConfigurationTest {

    private AbstractDynamicConfiguration configuration;

    @BeforeEach
    public void init() {
        configuration = new AbstractDynamicConfiguration(null) {
            @Override
            protected String doGetConfig(String key, String group) {
                return null;
            }

            @Override
            protected void doClose() {}

            @Override
            protected boolean doRemoveConfig(String key, String group) {
                return false;
            }
        };
    }

    @Test
    void testConstants() {
        assertEquals("dubbo.config-center.", PARAM_NAME_PREFIX);
        assertEquals("dubbo.config-center.workers", DEFAULT_THREAD_POOL_PREFIX);
        assertEquals("dubbo.config-center.thread-pool.prefix", THREAD_POOL_PREFIX_PARAM_NAME);
        assertEquals("dubbo.config-center.thread-pool.size", THREAD_POOL_SIZE_PARAM_NAME);
        assertEquals("dubbo.config-center.thread-pool.keep-alive-time", THREAD_POOL_KEEP_ALIVE_TIME_PARAM_NAME);
        assertEquals(1, DEFAULT_THREAD_POOL_SIZE);
        assertEquals(60 * 1000, DEFAULT_THREAD_POOL_KEEP_ALIVE_TIME);

        // @since 2.7.8
        assertEquals("dubbo.config-center.group", GROUP_PARAM_NAME);
        assertEquals("dubbo.config-center.timeout", TIMEOUT_PARAM_NAME);
    }

    @Test
    void testConstructor() {
        URL url = URL.valueOf("default://")
                .addParameter(THREAD_POOL_PREFIX_PARAM_NAME, "test")
                .addParameter(THREAD_POOL_SIZE_PARAM_NAME, 10)
                .addParameter(THREAD_POOL_KEEP_ALIVE_TIME_PARAM_NAME, 100);

        AbstractDynamicConfiguration configuration = new AbstractDynamicConfiguration(url) {

            @Override
            protected String doGetConfig(String key, String group) {
                return null;
            }

            @Override
            protected void doClose() {}

            @Override
            protected boolean doRemoveConfig(String key, String group) {
                return false;
            }
        };

        ThreadPoolExecutor threadPoolExecutor = configuration.getWorkersThreadPool();
        ThreadFactory threadFactory = threadPoolExecutor.getThreadFactory();

        Thread thread = threadFactory.newThread(() -> {});

        assertEquals(10, threadPoolExecutor.getCorePoolSize());
        assertEquals(10, threadPoolExecutor.getMaximumPoolSize());
        assertEquals(100, threadPoolExecutor.getKeepAliveTime(TimeUnit.MILLISECONDS));
        assertEquals("test-thread-1", thread.getName());
    }

    @Test
    void testPublishConfig() {
        assertFalse(configuration.publishConfig(null, null));
        assertFalse(configuration.publishConfig(null, null, null));
    }
    //
    //    @Test
    //    public void testGetConfigKeys() {
    //        assertTrue(configuration.getConfigKeys(null).isEmpty());
    //    }

    @Test
    void testGetConfig() {
        assertNull(configuration.getConfig(null, null));
        assertNull(configuration.getConfig(null, null, 200));
    }

    @Test
    void testGetInternalProperty() {
        assertNull(configuration.getInternalProperty(null));
    }

    @Test
    void testGetProperties() {
        assertNull(configuration.getProperties(null, null));
        assertNull(configuration.getProperties(null, null, 100L));
    }

    @Test
    void testAddListener() {
        configuration.addListener(null, null);
        configuration.addListener(null, null, null);
    }

    @Test
    void testRemoveListener() {
        configuration.removeListener(null, null);
        configuration.removeListener(null, null, null);
    }

    @Test
    void testClose() throws Exception {
        configuration.close();
    }

    /**
     * Test {@link AbstractDynamicConfiguration#getGroup()} and
     * {@link AbstractDynamicConfiguration#getDefaultGroup()} methods
     *
     * @since 2.7.8
     */
    @Test
    void testGetGroupAndGetDefaultGroup() {
        assertEquals(configuration.getGroup(), configuration.getDefaultGroup());
        assertEquals(DEFAULT_GROUP, configuration.getDefaultGroup());
    }

    /**
     * Test {@link AbstractDynamicConfiguration#getTimeout()} and
     * {@link AbstractDynamicConfiguration#getDefaultTimeout()} methods
     *
     * @since 2.7.8
     */
    @Test
    void testGetTimeoutAndGetDefaultTimeout() {
        assertEquals(configuration.getTimeout(), configuration.getDefaultTimeout());
        assertEquals(-1L, configuration.getDefaultTimeout());
    }

    /**
     * Test {@link AbstractDynamicConfiguration#removeConfig(String, String)} and
     * {@link AbstractDynamicConfiguration#doRemoveConfig(String, String)} methods
     *
     * @since 2.7.8
     */
    @Test
    void testRemoveConfigAndDoRemoveConfig() throws Exception {
        String key = null;
        String group = null;
        assertEquals(configuration.removeConfig(key, group), configuration.doRemoveConfig(key, group));
        assertFalse(configuration.removeConfig(key, group));
    }

    /**
     * A {@code getConfig} call that times out must not leave its task running on the
     * (by default single-threaded) workers pool, otherwise every following config-center
     * operation queues behind the timed-out one and times out as well.
     */
    @Test
    void testGetConfigTimeoutCancelsRunningTask() throws Exception {
        BlockingDynamicConfiguration blocking = new BlockingDynamicConfiguration();
        try {
            assertNull(blocking.getConfig(BlockingDynamicConfiguration.SLEEP_KEY, DEFAULT_GROUP, 200));
            // The timed-out task must have been cancelled, so the worker is free again.
            assertEquals("value-fast", blocking.getConfig("fast", DEFAULT_GROUP, 3000));
        } finally {
            blocking.close();
        }
    }

    /**
     * A task that is still queued when its caller times out must never run afterwards:
     * the caller has already been told the operation failed, so executing it later
     * (for example a queued publish) would be a surprise side effect.
     */
    @Test
    void testGetConfigTimeoutCancelsQueuedTask() throws Exception {
        BlockingDynamicConfiguration blocking = new BlockingDynamicConfiguration();
        try {
            AtomicReference<String> firstResult = new AtomicReference<>();
            Thread first = new Thread(() ->
                    firstResult.set(blocking.getConfig(BlockingDynamicConfiguration.LATCH_KEY, DEFAULT_GROUP, 30000)));
            first.start();
            assertTrue(blocking.started.await(5, TimeUnit.SECONDS));

            // The single worker is busy, so this call stays queued and times out.
            assertNull(blocking.getConfig("queued", DEFAULT_GROUP, 200));

            blocking.release.countDown();
            first.join(5000);
            assertEquals("value-" + BlockingDynamicConfiguration.LATCH_KEY, firstResult.get());

            // Flush the worker queue, then check the timed-out task never executed.
            assertEquals("value-fast", blocking.getConfig("fast", DEFAULT_GROUP, 3000));
            assertFalse(blocking.executedKeys.contains("queued"));
        } finally {
            blocking.release.countDown();
            blocking.close();
        }
    }

    /**
     * Interrupting the calling thread must cancel the submitted task and restore the
     * interrupt flag instead of silently swallowing it.
     */
    @Test
    void testGetConfigInterruptCancelsTaskAndRestoresFlag() throws Exception {
        BlockingDynamicConfiguration blocking = new BlockingDynamicConfiguration();
        try {
            AtomicBoolean interruptedAfterReturn = new AtomicBoolean();
            AtomicReference<String> result = new AtomicReference<>();
            Thread caller = new Thread(() -> {
                result.set(blocking.getConfig(BlockingDynamicConfiguration.LATCH_KEY, DEFAULT_GROUP, 30000));
                interruptedAfterReturn.set(Thread.currentThread().isInterrupted());
            });
            caller.start();
            assertTrue(blocking.started.await(5, TimeUnit.SECONDS));

            caller.interrupt();
            caller.join(5000);

            assertFalse(caller.isAlive());
            assertNull(result.get());
            assertTrue(interruptedAfterReturn.get());
            // The interrupted call's task must have been cancelled, freeing the worker.
            assertEquals("value-fast", blocking.getConfig("fast", DEFAULT_GROUP, 3000));
        } finally {
            blocking.release.countDown();
            blocking.close();
        }
    }

    private static class BlockingDynamicConfiguration extends AbstractDynamicConfiguration {

        static final String SLEEP_KEY = "sleep";
        static final String LATCH_KEY = "latch";

        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final List<String> executedKeys = new CopyOnWriteArrayList<>();

        BlockingDynamicConfiguration() {
            super(null);
        }

        @Override
        protected String doGetConfig(String key, String group) throws Exception {
            executedKeys.add(key);
            if (SLEEP_KEY.equals(key)) {
                started.countDown();
                Thread.sleep(6000);
            } else if (LATCH_KEY.equals(key)) {
                started.countDown();
                release.await(30, TimeUnit.SECONDS);
            }
            return "value-" + key;
        }

        @Override
        protected void doClose() {}

        @Override
        protected boolean doRemoveConfig(String key, String group) {
            return false;
        }
    }
}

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
package org.apache.dubbo.common.utils;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class TimeUtilsTest {

    @Test
    void testCurrentTimeMillis() {
        assertTrue(0 < TimeUtils.currentTimeMillis());
    }

    @Test
    void testTickerKeepsAdvancingAcrossFreshClassLoads() throws Exception {
        URL location = TimeUtils.class.getProtectionDomain().getCodeSource().getLocation();
        for (int i = 0; i < 20; i++) {
            try (URLClassLoader loader = new URLClassLoader(new URL[] {location}, null)) {
                Class<?> timeUtils = loader.loadClass(TimeUtils.class.getName());
                Method currentTimeMillis = timeUtils.getMethod("currentTimeMillis");
                long first = (long) currentTimeMillis.invoke(null);
                Thread.sleep(50);
                long second = (long) currentTimeMillis.invoke(null);
                try {
                    assertTrue(second > first, "ticker stopped after the first call, cached value stayed at " + first);
                } finally {
                    stopTicker(timeUtils);
                }
            }
        }
    }

    private static void stopTicker(Class<?> timeUtils) throws Exception {
        Field alive = timeUtils.getDeclaredField("isTickerAlive");
        alive.setAccessible(true);
        alive.setBoolean(null, false);
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if ("time-millis-ticker-thread".equals(thread.getName())) {
                thread.interrupt();
            }
        }
    }
}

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
package org.apache.dubbo.qos.command.impl;

import org.apache.dubbo.qos.api.BaseCommand;

import java.net.URL;
import java.net.URLClassLoader;

import com.alibaba.fastjson2.JSON;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LogLevelTest {
    @Test
    void helpCanConstructCommandWithoutDubboCommonOrAnyLoggingBackend() throws Exception {
        URL[] urls = {
            LogLevel.class.getProtectionDomain().getCodeSource().getLocation(),
            BaseCommand.class.getProtectionDomain().getCodeSource().getLocation()
        };
        try (URLClassLoader loader =
                new URLClassLoader(urls, ClassLoader.getSystemClassLoader().getParent())) {
            assertThrows(ClassNotFoundException.class, () -> loader.loadClass("org.slf4j.LoggerFactory"));
            assertThrows(
                    ClassNotFoundException.class,
                    () -> loader.loadClass("org.apache.dubbo.common.logger.LoggerFactory"));
            Object command = Class.forName(LogLevel.class.getName(), true, loader)
                    .getConstructor()
                    .newInstance();
            assertNotNull(command);
        }
    }

    @Test
    void validatesOptionsWithoutChangingAnyLogger() {
        LogLevel command = new LogLevel();
        assertTrue(command.execute(null, new String[0]).startsWith("loglevel"));
        for (String[] args : new String[][] {
            {"set", "--logger", "org.apache.dubbo"},
            {"set", "--logger", "org.apache.dubbo", "--level", "debug", "--duration", "abc"},
            {"get", "--logger", "org.apache.dubbo", "--level", "debug"},
            {"get", "--logger", "org.apache.dubbo", "--logger", "org.apache.dubbo.rpc"},
            {"status", "--logger", "org.apache.dubbo"}
        }) {
            assertTrue(command.execute(null, args).startsWith("Invalid arguments"));
        }
        assertEquals(
                "INVALID_ARGUMENT",
                JSON.parseObject(command.execute(null, new String[] {"set", "--logger", "ROOT", "--level", "debug"}))
                        .getString("status"));
        assertEquals(
                "OK",
                JSON.parseObject(command.execute(null, new String[] {"status"})).getString("status"));
    }
}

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
package org.apache.dubbo.qos.logging;

import org.apache.dubbo.common.logger.Logger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.qos.command.impl.LogLevel;

import java.util.concurrent.TimeUnit;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

/** Invoked in a fresh JVM with exactly one chosen logging implementation (or none). */
public final class LoggerLevelCompatibilityProbe {
    private static final String NAME = "org.apache.dubbo.loglevelprobe.Client";
    private static final LogLevel COMMAND = new LogLevel();

    public static void main(String[] args) throws Exception {
        Logger logger = LoggerFactory.getLogger(NAME);
        if (args[0].equals("jdk") || args[0].equals("unsupported-slf4j")) {
            boolean before = logger.isInfoEnabled();
            require("UNSUPPORTED"
                    .equals(command("set", "--logger", NAME, "--level", "debug").getString("status")));
            require(before == logger.isInfoEnabled());
            logger.info("normal logging after unsupported control operation");
        } else {
            LoggerLevelAccess baseline = ReflectiveLoggerLevelAccess.resolve(NAME);
            try {
                baseline.setLevel("INFO");
                require(!logger.isDebugEnabled());
                require("OK"
                        .equals(command("set", "--logger", NAME, "--level", "debug", "--duration", "1")
                                .getString("status")));
                require(logger.isDebugEnabled());
                logger.debug("LOGLEVEL_PROBE_DEBUG");
                require("DEBUG".equals(command("get", "--logger", NAME).getString("effectiveLevel")));
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                while (logger.isDebugEnabled() && System.nanoTime() < until) {
                    Thread.sleep(25);
                }
                require(!logger.isDebugEnabled());
                require("INFO".equals(command("get", "--logger", NAME).getString("configuredLevel")));
                require("OK"
                        .equals(command("set", "--logger", NAME, "--level", "debug")
                                .getString("status")));
                require("RESTORED".equals(command("restore", "--logger", NAME).getString("status")));
                require(!logger.isDebugEnabled());
            } finally {
                baseline.restore();
            }
        }
        System.out.println("LOGLEVEL_COMPATIBILITY_OK");
    }

    private static JSONObject command(String... args) {
        String result = COMMAND.execute(null, args);
        System.out.println(result);
        return JSON.parseObject(result);
    }

    private static void require(boolean condition) {
        if (!condition) {
            throw new AssertionError("Logger level compatibility check failed");
        }
    }
}

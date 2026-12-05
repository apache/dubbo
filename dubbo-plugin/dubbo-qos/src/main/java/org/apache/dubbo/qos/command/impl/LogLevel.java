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
import org.apache.dubbo.qos.api.Cmd;
import org.apache.dubbo.qos.api.CommandContext;
import org.apache.dubbo.qos.logging.LoggerLevelManager;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import com.alibaba.fastjson2.JSON;

@Cmd(
        name = "loglevel",
        summary = "Inspect or temporarily change a named Dubbo logger (Logback/Log4j2)",
        example = {
            "loglevel get --logger org.apache.dubbo.remoting",
            "loglevel set --logger org.apache.dubbo.remoting --level debug --duration 60",
            "loglevel restore --logger org.apache.dubbo.remoting",
            "loglevel status"
        })
public class LogLevel implements BaseCommand {
    private static final String HELP = "loglevel get|set|restore --logger org.apache.dubbo.<package-or-class>"
            + " [--level TRACE|DEBUG|INFO|WARN|ERROR|OFF] [--duration 1..600] | loglevel status";

    // Intentionally no constructor/static backend probing: help instantiates every QoS command.
    @Override
    public String execute(CommandContext context, String[] args) {
        if (args == null || args.length == 0) {
            return HELP;
        }
        String action = args[0];
        if (!("get".equals(action) || "set".equals(action) || "restore".equals(action) || "status".equals(action))) {
            return HELP;
        }
        try {
            Map<String, String> options = new HashMap<>();
            for (int i = 1; i < args.length; i += 2) {
                if (i + 1 == args.length || !args[i].startsWith("--") || options.put(args[i], args[i + 1]) != null) {
                    throw new IllegalArgumentException("Options must be unique name/value pairs");
                }
            }
            for (String option : options.keySet()) {
                if ("status".equals(action)
                        || !("--logger".equals(option)
                                || ("set".equals(action)
                                        && ("--level".equals(option) || "--duration".equals(option))))) {
                    throw new IllegalArgumentException("Unexpected option: " + option);
                }
            }
            String level = options.get("--level");
            if ("set".equals(action) && level == null) {
                throw new IllegalArgumentException("--level is required");
            }
            int duration = Integer.parseInt(options.getOrDefault("--duration", "60"));
            return JSON.toJSONString(LoggerLevelManager.getInstance()
                    .execute(
                            action,
                            options.get("--logger"),
                            level == null ? null : level.toUpperCase(Locale.ROOT),
                            duration));
        } catch (IllegalArgumentException failure) {
            return "Invalid arguments: " + failure.getMessage() + "\n" + HELP;
        }
    }
}

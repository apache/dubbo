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

import org.apache.dubbo.common.diagnostics.DiagnosticPaths;
import org.apache.dubbo.common.diagnostics.DiagnosticRecorder;
import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.qos.api.BaseCommand;
import org.apache.dubbo.qos.api.Cmd;
import org.apache.dubbo.qos.api.CommandContext;
import org.apache.dubbo.qos.api.PermissionLevel;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Cmd(
        name = "getDiagnostics",
        summary = "Query application diagnostics with event and state cursors.",
        example = {
            "getDiagnostics",
            "getDiagnostics com.example.DemoService",
            "getDiagnostics --app 1.1 com.example.DemoService - 0 0 16",
            "getDiagnostics --all"
        },
        requiredPermissionLevel = PermissionLevel.PRIVATE)
public class GetDiagnostics implements BaseCommand {
    static final int MAX_RESPONSE_BYTES = 512 * 1024;
    private final FrameworkModel framework;

    public GetDiagnostics(FrameworkModel framework) {
        this.framework = framework;
    }

    @Override
    public String execute(CommandContext context, String[] args) {
        try {
            Map<String, Object> result = collect(framework, args);
            String json = JsonUtils.toJson(result);
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_RESPONSE_BYTES) {
                context.setHttpCode(413);
                return "Diagnostic page exceeds 512 KiB. Select a service and use a smaller page limit.";
            }
            return json;
        } catch (IllegalArgumentException exception) {
            context.setHttpCode(400);
            return exception.getMessage();
        }
    }

    static Map<String, Object> collect(FrameworkModel framework, String[] args) {
        if (args == null) {
            args = new String[0];
        }
        boolean all = args.length == 1 && args[0].equals("--all");
        DiagnosticCommandArguments selection = DiagnosticCommandArguments.parse(all ? new String[0] : args);
        args = selection.values();
        if (args.length > 5) {
            throw new IllegalArgumentException(
                    "Usage: getDiagnostics [--app applicationId] [service|- [objectId|- [eventCursor [stateCursor [limit]]]]] | getDiagnostics --all");
        }
        String service = argument(args, 0);
        String objectId = argument(args, 1);
        long eventCursor = number(args, 2, 0);
        long stateCursor = number(args, 3, 0);
        long limit = number(args, 4, 16);
        if (limit < 1 || limit > 64) {
            throw new IllegalArgumentException("Page limit must be from 1 to 64");
        }
        List<Map<String, Object>> applications = new ArrayList<>();
        boolean hasMoreApplications = false;
        ApplicationModel selected = all ? null : selection.select(framework);
        if (!all && selected == null) {
            throw new IllegalArgumentException(selection.notFoundMessage());
        }
        for (ApplicationModel application : framework.getApplicationModels()) {
            if (application.isInternal() || application.isDestroyed()) {
                continue;
            }
            if (!all && application != selected) {
                continue;
            }
            if (applications.size() >= 16) {
                hasMoreApplications = true;
                break;
            }
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("applicationId", application.getInternalId());
            info.put("application", application.getDesc());
            Map<String, Object> snapshot = DiagnosticRecorder.get(application)
                    .snapshot(
                            service,
                            objectId,
                            all ? Long.MAX_VALUE : eventCursor,
                            all ? Long.MAX_VALUE : stateCursor,
                            (int) limit);
            info.put("diagnostics", snapshot);
            applications.add(info);
        }
        if (!all && applications.isEmpty()) {
            throw new IllegalArgumentException(selection.notFoundMessage());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schemaVersion", 1);
        result.put("processId", DiagnosticPaths.processId());
        result.put("snapshotTime", System.currentTimeMillis());
        result.put("applications", applications);
        result.put("hasMoreApplications", hasMoreApplications);
        return result;
    }

    private static String argument(String[] args, int index) {
        return args.length > index && !args[index].equals("-") ? args[index] : "";
    }

    private static long number(String[] args, int index, long fallback) {
        if (args.length <= index) {
            return fallback;
        }
        try {
            long value = Long.parseLong(args[index]);
            if (value >= 0) {
                return value;
            }
        } catch (NumberFormatException ignored) {
            /* Invalid command argument. */
        }
        throw new IllegalArgumentException("Cursors and page limits must be nonnegative integers");
    }
}

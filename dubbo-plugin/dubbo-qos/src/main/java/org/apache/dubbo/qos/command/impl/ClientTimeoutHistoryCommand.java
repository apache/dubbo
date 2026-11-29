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

import org.apache.dubbo.common.profiler.ClientTimeoutHistory;
import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.qos.api.BaseCommand;
import org.apache.dubbo.qos.api.Cmd;
import org.apache.dubbo.qos.api.CommandContext;
import org.apache.dubbo.rpc.model.FrameworkModel;

/**
 * Controls and displays the client timeout history for this framework.
 *
 * @date 2026/11/29
 */
@Cmd(
        name = "clientTimeoutHistory",
        summary = "Capture or display recent client timeouts",
        example = {"clientTimeoutHistory enable", "clientTimeoutHistory show"})
public class ClientTimeoutHistoryCommand implements BaseCommand {

    private final FrameworkModel frameworkModel;

    public ClientTimeoutHistoryCommand(FrameworkModel frameworkModel) {
        this.frameworkModel = frameworkModel;
    }

    @Override
    public String execute(CommandContext context, String[] args) {
        String action = args.length == 0 ? "show" : args[0];
        if (args.length > 1) {
            return "Usage: clientTimeoutHistory [enable|disable|show|clear]";
        }

        ClientTimeoutHistory history = frameworkModel.getOrRegisterBean(ClientTimeoutHistory.class);
        switch (action) {
            case "enable":
                history.setEnabled(true);
                return "OK";
            case "disable":
                history.setEnabled(false);
                return "OK";
            case "clear":
                history.clear();
                return "OK";
            case "show":
                return JsonUtils.toJson(history.snapshot());
            default:
                return "Usage: clientTimeoutHistory [enable|disable|show|clear]";
        }
    }
}

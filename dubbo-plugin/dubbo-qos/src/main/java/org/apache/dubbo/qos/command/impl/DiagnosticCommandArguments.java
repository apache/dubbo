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

import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.Arrays;

/** Shared application selection for diagnostics; an omitted selector uses this framework's default application. */
final class DiagnosticCommandArguments {
    private final String applicationId;
    private final String[] values;

    private DiagnosticCommandArguments(String applicationId, String[] values) {
        this.applicationId = applicationId;
        this.values = values;
    }

    static DiagnosticCommandArguments parse(String[] args) {
        if (args == null) {
            args = new String[0];
        }
        String applicationId = null;
        int offset = 0;
        if (args.length > 0 && args[0].equals("--app")) {
            if (args.length < 2 || args[1].isEmpty() || args[1].startsWith("--")) {
                throw new IllegalArgumentException("--app requires an application ID or default");
            }
            applicationId = args[1].equals("default") ? null : args[1];
            offset = 2;
        } else if (args.length > 0 && args[0].matches("[0-9]+\\.[0-9]+")) {
            // Preserve the original positional application ID syntax. Java service names cannot start with a digit.
            applicationId = args[0];
            offset = 1;
        } else if (args.length > 0 && args[0].startsWith("--")) {
            throw new IllegalArgumentException("Unknown diagnostic option: " + args[0]);
        }
        return new DiagnosticCommandArguments(applicationId, Arrays.copyOfRange(args, offset, args.length));
    }

    String[] values() {
        return values;
    }

    ApplicationModel select(FrameworkModel framework) {
        for (ApplicationModel application : framework.getApplicationModels()) {
            if (application.isInternal() || application.isDestroyed()) {
                continue;
            }
            if (applicationId == null) {
                // Guard the creating defaultApplication() API: diagnostics must not create an empty application.
                ApplicationModel selected = framework.defaultApplication();
                return selected.isInternal() || selected.isDestroyed() ? null : selected;
            }
            if (applicationId.equals(application.getInternalId())) {
                return application;
            }
        }
        return null;
    }

    String notFoundMessage() {
        return applicationId == null ? "Default application not found" : "Application not found: " + applicationId;
    }
}

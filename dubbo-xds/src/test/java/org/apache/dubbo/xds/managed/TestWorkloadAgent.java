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
package org.apache.dubbo.xds.managed;

import org.apache.dubbo.rpc.model.ApplicationModel;

import java.util.function.Function;

import com.google.protobuf.Struct;

public final class TestWorkloadAgent {
    private TestWorkloadAgent() {}

    public static void install(ApplicationModel model, String bootstrap, Function<Struct, Struct> exchange) {
        model.modelEnvironment().getAppConfiguration().addProperty(ManagedDeployment.SOCKET, "/run/dubbo/agent.sock");
        model.modelEnvironment().getAppConfiguration().addProperty("dubbo.xds.managed.bootstrap", bootstrap);
        model.setAttribute(ManagedWorkload.Agent.class.getName(), (ManagedWorkload.Agent)
                request -> LegacyWorkload.response(exchange.apply(LegacyWorkload.request(request))));
    }
}

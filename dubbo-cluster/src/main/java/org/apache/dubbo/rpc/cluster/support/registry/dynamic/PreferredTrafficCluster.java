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
package org.apache.dubbo.rpc.cluster.support.registry.dynamic;

import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.support.AbstractClusterInvoker;
import org.apache.dubbo.rpc.cluster.support.wrapper.AbstractCluster;

/**
 * See also: {@link org.apache.dubbo.rpc.cluster.support.registry.ZoneAwareCluster}.
 * Cluster SPI ({@code preferred-traffic}) for {@link PreferredTrafficClusterInvoker}.
 *
 * <p>
 * dubbo:
 *   application:
 *     name: ${spring.application.name}
 *
 *   registries:
 *     c3:                                   # primary room
 *       address: zookeeper://127.0.0.1:2181
 *       timeout: 30000
 *       cluster: preferred-traffic          # multi-registry routing uses this implementation
 *       preferred: true                     # primary room: absorbs the remaining traffic;
 *                                           # if no backup room is configured, the primary room gets all traffic
 *       use-as-config-center: true          # let this ZK double as the config center; traffic-split rules live here
 *     ak:                                   # backup room
 *       address: zookeeper://127.0.0.1:2182
 *       timeout: 30000
 *       cluster: preferred-traffic
 *       # neither preferred nor weight needs to be set; weights come only from the ZK config
 *
 *   consumer:
 *     registry: c3,ak                       # comma-separated = subscribe to both rooms
 *   provider:
 *     registry: c3                          # provider registers only to the primary room
 * </p>
 */
public class PreferredTrafficCluster extends AbstractCluster {

    // see ReferenceConfig for how the cluster is selected for a multi-registry reference
    public static final String NAME = "preferred-traffic";

    @Override
    protected <T> AbstractClusterInvoker<T> doJoin(Directory<T> directory) throws RpcException {
        return new PreferredTrafficClusterInvoker<>(directory);
    }
}

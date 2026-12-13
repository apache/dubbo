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

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.apache.dubbo.xds.bootstrap.Bootstrapper;
import org.apache.dubbo.xds.client.XdsClient;
import org.apache.dubbo.xds.client.XdsResourceType;

import io.grpc.xds.shaded.io.envoyproxy.envoy.config.cluster.v3.Cluster;

/** Negative control for an unmodified Istio grpc-agent and Istiod. */
public final class StockLrsCds {
    public static void main(String[] args) throws Exception {
        String name = args[0];
        CompletableFuture<Cluster> received = new CompletableFuture<>();
        try (XdsClient client = new XdsClient(Bootstrapper.load());
                AutoCloseable watch = client.watch(XdsResourceType.CDS, name, new XdsClient.ResourceWatcher<Cluster>() {
                    public void onChanged(Cluster value) { received.complete(value); }
                    public void onAbsent() { received.completeExceptionally(new IllegalStateException("CDS absent")); }
                    public void onError(Throwable error) { received.completeExceptionally(error); }
                })) {
            Cluster cds = received.get(60, TimeUnit.SECONDS);
            if (!name.equals(cds.getName()) || cds.hasLrsServer() || cds.getType() != Cluster.DiscoveryType.EDS
                    || !client.getLoadReportingStates().isEmpty()) throw new AssertionError("Unexpected stock CDS");
            System.out.println("stock CDS=" + cds.getName() + " type=" + cds.getType()
                    + " lrs_server=ABSENT reporters=0");
        }
    }
}

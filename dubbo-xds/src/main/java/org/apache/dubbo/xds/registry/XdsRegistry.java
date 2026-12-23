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
package org.apache.dubbo.xds.registry;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.registry.NotifyListener;
import org.apache.dubbo.registry.client.ServiceDiscoveryRegistry;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.xds.managed.ManagedWorkload;
import org.apache.dubbo.xds.workload.v2.Binding;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Consumer;

import static org.apache.dubbo.common.constants.RegistryConstants.PROVIDED_BY;

/** Explicit targets take precedence over automatic, application-scoped workload bindings. */
public final class XdsRegistry extends ServiceDiscoveryRegistry {
    private final Map<NotifyListener, Subscription> subscriptions = new IdentityHashMap<>();
    private final ManagedWorkload managed;
    private boolean stopped;

    public XdsRegistry(URL url, ApplicationModel applicationModel) {
        super(url, applicationModel);
        managed = ManagedWorkload.get(applicationModel);
    }

    @Override
    public void doSubscribe(URL url, NotifyListener listener) {
        if (managed != null && url.getParameter(PROVIDED_BY, "").trim().isEmpty()) {
            synchronized (subscriptions) {
                if (stopped) return;
                Subscription previous = subscriptions.remove(listener);
                if (previous != null) previous.close();
                Subscription subscription = new Subscription(url, listener);
                managed.watch(url, subscription);
                subscriptions.put(listener, subscription);
            }
            return;
        }
        super.doSubscribe(discovery().bindReference(url, listener), listener);
    }

    @Override
    public void doUnsubscribe(URL url, NotifyListener listener) {
        if (managed != null && url.getParameter(PROVIDED_BY, "").trim().isEmpty()) {
            synchronized (subscriptions) {
                Subscription subscription = subscriptions.remove(listener);
                if (subscription != null) subscription.close();
            }
            return;
        }
        URL targets = discovery().referenceTargets(url);
        try {
            super.doUnsubscribe(targets, listener);
        } finally {
            discovery().releaseReference(targets, listener);
        }
    }

    @Override
    public void destroy() {
        synchronized (subscriptions) {
            stopped = true;
            subscriptions.values().forEach(Subscription::close);
            subscriptions.clear();
        }
        super.destroy();
    }

    private final class Subscription implements Consumer<Binding> {
        private final URL reference;
        private final NotifyListener listener;
        private URL subscribed;

        Subscription(URL reference, NotifyListener listener) {
            this.reference = reference;
            this.listener = listener;
        }

        @Override
        public void accept(Binding binding) {
            synchronized (subscriptions) {
                if (subscriptions.get(listener) != this) return;
                URL next = null;
                if (binding != null) {
                    String target = binding.getTarget();
                    String application = binding.getApplication();
                    next = reference
                            .removeParameter(GatewayRoute.ADDRESS)
                            .removeParameter(GatewayRoute.IDENTITY)
                            .addParameter(PROVIDED_BY, target)
                            .addParameter("protocol", "tri")
                            .addParameter("xds.metadata.application", application);
                    if (binding.hasGatewayAddress() || binding.hasGatewayIdentity()) {
                        next = next.addParameter(GatewayRoute.ADDRESS, binding.getGatewayAddress())
                                .addParameter(GatewayRoute.IDENTITY, binding.getGatewayIdentity());
                    }
                }
                if (next == null ? subscribed == null : next.equals(subscribed)) return;
                if (subscribed != null) {
                    detach();
                    listener.notify(Collections.singletonList(getUrl().setProtocol("empty")));
                }
                if (next != null) {
                    URL targets = discovery().bindReference(next, listener);
                    try {
                        XdsRegistry.super.doSubscribe(targets, listener);
                        subscribed = targets;
                    } catch (RuntimeException e) {
                        discovery().releaseReference(targets, listener);
                        throw e;
                    }
                }
            }
        }

        private void detach() {
            if (subscribed == null) return;
            try {
                XdsRegistry.super.doUnsubscribe(subscribed, listener);
            } finally {
                discovery().releaseReference(subscribed, listener);
                subscribed = null;
            }
        }

        void close() {
            managed.unwatch(this);
            detach();
        }
    }

    private XdsServiceDiscovery discovery() {
        return (XdsServiceDiscovery) getServiceDiscovery();
    }
}

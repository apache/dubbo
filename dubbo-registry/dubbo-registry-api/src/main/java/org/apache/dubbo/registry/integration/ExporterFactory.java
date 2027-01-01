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
package org.apache.dubbo.registry.integration;

import org.apache.dubbo.common.utils.ConcurrentHashMapUtils;
import org.apache.dubbo.common.utils.Holder;
import org.apache.dubbo.rpc.Exporter;

import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

public class ExporterFactory {
    private final ConcurrentHashMap<String, Holder<ReferenceCountExporter<?>>> exporters = new ConcurrentHashMap<>();

    protected ReferenceCountExporter<?> createExporter(String providerKey, Callable<Exporter<?>> exporterProducer) {
        // The Java 8 helper may create multiple candidates. Only allocate an empty
        // holder there and run the protocol once, outside the map's bin lock.
        for (; ; ) {
            Holder<ReferenceCountExporter<?>> holder =
                    ConcurrentHashMapUtils.computeIfAbsent(exporters, providerKey, key -> new Holder<>());
            synchronized (holder) {
                if (exporters.get(providerKey) != holder) {
                    continue;
                }
                if (holder.get() == null) {
                    try {
                        holder.set(new ReferenceCountExporter<>(exporterProducer.call(), providerKey, this));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    } finally {
                        if (holder.get() == null) {
                            exporters.remove(providerKey, holder);
                        }
                    }
                }
                return holder.get();
            }
        }
    }

    // A last release can evict the entry between lookup and increment.
    ReferenceCountExporter<?> acquire(String providerKey, Callable<Exporter<?>> producer) {
        for (; ; ) {
            ReferenceCountExporter<?> exporter = createExporter(providerKey, producer);
            synchronized (exporter) {
                Holder<ReferenceCountExporter<?>> current = exporters.get(providerKey);
                if (current != null && current.get() == exporter) {
                    exporter.increaseCount();
                    return exporter;
                }
            }
        }
    }

    protected void remove(String key, ReferenceCountExporter<?> exporter) {
        exporters.computeIfPresent(key, (k, holder) -> holder.get() == exporter ? null : holder);
    }
}

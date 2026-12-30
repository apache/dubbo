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
package org.apache.dubbo.rpc.protocol.tri;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.extension.ExtensionLoader;
import org.apache.dubbo.common.utils.ClassUtils;
import org.apache.dubbo.common.utils.NetUtils;
import org.apache.dubbo.rpc.Exporter;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Protocol;
import org.apache.dubbo.rpc.ProxyFactory;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.ConsumerModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.ModuleServiceRepository;
import org.apache.dubbo.rpc.model.ProviderModel;
import org.apache.dubbo.rpc.model.ServiceDescriptor;
import org.apache.dubbo.rpc.model.ServiceMetadata;
import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;
import org.apache.dubbo.rpc.protocol.tri.support.IGreeter;
import org.apache.dubbo.rpc.protocol.tri.support.IGreeterImpl;

import java.lang.reflect.Field;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * A client request that is framed on the calling thread, written straight into the outbound buffer, must decode on
 * a real server. Identity covers the direct wrapper encoding, the others the compressed one. This crosses the whole
 * path: serialization into the frame, write queue, HTTP/2 encoder, server decompression.
 */
class TripleCompressedCallTest {

    @ParameterizedTest
    @ValueSource(strings = {"identity", "gzip", "snappy", "bzip2"})
    void compressedRequestsRoundTrip(String encoding) throws Exception {
        Field configured = TripleInvoker.class.getDeclaredField("compressor");
        configured.setAccessible(true);
        Object previous = configured.get(null);
        Compressor compressor = spy(Compressor.getCompressor(FrameworkModel.defaultModel(), encoding));
        configured.set(null, compressor);
        try {
            int port = NetUtils.getAvailablePort();
            ApplicationModel applicationModel = ApplicationModel.defaultModel();
            URL providerUrl = URL.valueOf("tri://127.0.0.1:" + port + "/" + IGreeter.class.getName());
            ModuleServiceRepository repository =
                    applicationModel.getDefaultModule().getServiceRepository();
            ServiceDescriptor descriptor = repository.registerService(IGreeter.class);
            IGreeterImpl impl = new IGreeterImpl();
            ProviderModel providerModel = new ProviderModel(
                    providerUrl.getServiceKey(),
                    impl,
                    descriptor,
                    new ServiceMetadata(),
                    ClassUtils.getClassLoader(IGreeter.class));
            repository.registerProvider(providerModel);
            providerUrl = providerUrl.setServiceModel(providerModel);

            Protocol protocol =
                    ExtensionLoader.getExtensionLoader(Protocol.class).getExtension("tri");
            ProxyFactory proxy =
                    applicationModel.getExtensionLoader(ProxyFactory.class).getAdaptiveExtension();
            Exporter<IGreeter> export = protocol.export(proxy.getInvoker(impl, IGreeter.class, providerUrl));
            try {
                URL consumerUrl = URL.valueOf("tri://127.0.0.1:" + port + "/" + IGreeter.class.getName());
                consumerUrl = consumerUrl.setServiceModel(
                        new ConsumerModel(consumerUrl.getServiceKey(), null, descriptor, null, null, null));
                Invoker<IGreeter> invoker = protocol.refer(IGreeter.class, consumerUrl);
                IGreeter greeter = proxy.getProxy(invoker);
                Thread.sleep(1000);

                assertEquals("", greeter.echo(""));
                assertEquals("hello world", greeter.echo("hello world"));
                StringBuilder large = new StringBuilder();
                for (int i = 0; i < 200_000; i++) {
                    large.append((char) ('a' + i % 26));
                }
                assertEquals(large.toString(), greeter.echo(large.toString()));
                // guards against a silent fallback to identity, which would pass the round trips above
                if (!"identity".equals(encoding)) {
                    verify(compressor, atLeastOnce()).compressInto(any());
                }
            } finally {
                export.unexport();
                protocol.destroy();
                repository.destroy();
            }
        } finally {
            configured.set(null, previous);
        }
    }
}

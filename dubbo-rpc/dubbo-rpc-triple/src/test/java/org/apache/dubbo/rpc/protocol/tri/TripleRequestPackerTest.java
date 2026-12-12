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
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.PackableMethodFactory;
import org.apache.dubbo.rpc.model.StubMethodDescriptor;

import java.util.Collections;

import com.google.protobuf.BytesValue;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.common.constants.CommonConstants.DUBBO_PACKABLE_METHOD_FACTORY;
import static org.apache.dubbo.remoting.http12.message.MediaType.APPLICATION_GRPC_PROTO;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TripleRequestPackerTest {
    @Test
    void configuredFactoryAndContentTypeAreUsedWhileIdlKeepsItsOwnCodecAcrossFrameworkLifecycles() {
        for (int i = 0; i < 2; i++) {
            FrameworkModel framework = new FrameworkModel();
            try {
                ApplicationModel application = framework.newApplication();
                framework
                        .getExtensionLoader(PackableMethodFactory.class)
                        .addExtension("deferred-test", TestFactory.class);
                application
                        .modelEnvironment()
                        .setAppExternalConfigMap(
                                Collections.singletonMap(DUBBO_PACKABLE_METHOD_FACTORY, "deferred-test"));
                URL url = URL.valueOf("tri://localhost/test");
                url.setScopeModel(application);
                MethodDescriptor method = mock(MethodDescriptor.class);
                PackableMethod codec = TripleRequestPacker.create(url, method);
                assertSame(TestFactory.CODEC, codec);
                assertSame(method, TestFactory.method);
                assertSame(url, TestFactory.url);
                assertEquals(APPLICATION_GRPC_PROTO.getName(), TestFactory.contentType);
                StubMethodDescriptor idl = new StubMethodDescriptor(
                        "chat",
                        BytesValue.class,
                        BytesValue.class,
                        MethodDescriptor.RpcType.BI_STREAM,
                        value -> ((BytesValue) value).toByteArray(),
                        value -> ((BytesValue) value).toByteArray(),
                        BytesValue::parseFrom,
                        BytesValue::parseFrom);
                assertSame(idl, TripleRequestPacker.create(url, idl));
                assertSame(method, TestFactory.method, "IDL bypasses the configured POJO factory");
            } finally {
                framework.destroy();
                TestFactory.method = null;
                TestFactory.url = null;
            }
        }
    }

    public static final class TestFactory implements PackableMethodFactory {
        static final PackableMethod CODEC = mock(PackableMethod.class);
        static MethodDescriptor method;
        static URL url;
        static String contentType;

        public PackableMethod create(MethodDescriptor descriptor, URL target, String type) {
            method = descriptor;
            url = target;
            contentType = type;
            return CODEC;
        }
    }
}

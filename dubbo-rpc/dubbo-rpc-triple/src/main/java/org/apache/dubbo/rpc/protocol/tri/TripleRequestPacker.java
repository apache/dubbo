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
import org.apache.dubbo.common.config.ConfigurationUtils;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.MethodDescriptor;
import org.apache.dubbo.rpc.model.Pack;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.model.PackableMethodFactory;
import org.apache.dubbo.rpc.model.StubMethodDescriptor;
import org.apache.dubbo.rpc.protocol.tri.call.SerializedRequest;

import java.io.OutputStream;

import com.google.protobuf.Message;

import static org.apache.dubbo.common.constants.CommonConstants.DEFAULT_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.DUBBO_PACKABLE_METHOD_FACTORY;
import static org.apache.dubbo.remoting.http12.message.MediaType.APPLICATION_GRPC_PROTO;

/** The same request codec selection for Triple invocation and pre-encoded delayed writes. */
public final class TripleRequestPacker {
    private TripleRequestPacker() {}

    public static void writeBounded(PackableMethod method, Object message, SerializedRequest.Buffer output)
            throws Exception {
        if (method.getClass()
                        .getMethod("packRequest", Object.class, OutputStream.class)
                        .getDeclaringClass()
                != PackableMethod.class) {
            method.packRequest(message, output);
            return;
        }
        Pack pack = method.getRequestPack();
        if (pack == null) {
            method.packRequest(message, output);
            return;
        }
        if (method instanceof ReflectionPackableMethod && pack.getClass() == PbArrayPacker.class) {
            Object protobuf = message instanceof Object[] ? ((Object[]) message)[0] : message;
            output.writeProtobuf((Message) protobuf);
            return;
        }
        if (pack.getClass().getMethod("pack", Object.class, OutputStream.class).getDeclaringClass() != Pack.class) {
            method.packRequest(message, output);
            return;
        }
        // Generated IDL descriptors use the legacy Message::toByteArray lambda. Keep the same wire format.
        if (method instanceof StubMethodDescriptor && message instanceof Message) {
            output.writeProtobuf((Message) message);
            return;
        }
        // An opaque byte[]-only codec cannot enforce an allocation bound. Do not invoke it first and check later.
        throw TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                .withDescription("Deferred Triple codec must support bounded OutputStream encoding")
                .asException();
    }

    public static PackableMethodFactory factory(URL url) {
        return url.getOrDefaultFrameworkModel()
                .getExtensionLoader(PackableMethodFactory.class)
                .getExtension(ConfigurationUtils.getGlobalConfiguration(url.getApplicationModel())
                        .getString(DUBBO_PACKABLE_METHOD_FACTORY, DEFAULT_KEY));
    }

    public static PackableMethod create(URL url, MethodDescriptor method) {
        if (method instanceof PackableMethod) return (PackableMethod) method;
        return create(url, method, factory(url));
    }

    public static PackableMethod create(URL url, MethodDescriptor method, PackableMethodFactory factory) {
        if (method instanceof PackableMethod) return (PackableMethod) method;
        return factory.create(method, url, APPLICATION_GRPC_PROTO.getName());
    }
}

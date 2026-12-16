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

import org.apache.dubbo.rpc.model.Pack;

import java.io.IOException;
import java.io.OutputStream;

import com.google.protobuf.Message;
import io.netty.buffer.ByteBuf;

public class PbArrayPacker implements DirectPack {

    private static final Pack PB_PACK = o -> ((Message) o).toByteArray();

    private final boolean singleArgument;

    public PbArrayPacker(boolean singleArgument) {
        this.singleArgument = singleArgument;
    }

    @Override
    public byte[] pack(Object obj) throws Exception {
        if (!singleArgument) {
            obj = ((Object[]) obj)[0];
        }
        return PB_PACK.pack(obj);
    }

    @Override
    public void pack(Object obj, OutputStream out) throws Exception {
        if (!singleArgument) {
            obj = ((Object[]) obj)[0];
        }
        ((Message) obj).writeTo(out);
    }

    @Override
    public int sizeHint(Object obj) {
        return message(obj).getSerializedSize();
    }

    @Override
    public void packTo(Object obj, ByteBuf out) throws IOException {
        ProtobufWriter.write(message(obj), out);
    }

    private Message message(Object obj) {
        return (Message) (singleArgument ? obj : ((Object[]) obj)[0]);
    }
}

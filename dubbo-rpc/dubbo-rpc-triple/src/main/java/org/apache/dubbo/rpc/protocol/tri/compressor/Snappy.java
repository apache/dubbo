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
package org.apache.dubbo.rpc.protocol.tri.compressor;

import org.apache.dubbo.rpc.RpcException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * snappy compressor, Provide high-speed compression speed and reasonable compression ratio
 *
 * @link https://github.com/google/snappy
 */
public class Snappy implements Compressor, DeCompressor {

    public static final String SNAPPY = "snappy";

    @Override
    public String getMessageEncoding() {
        return SNAPPY;
    }

    @Override
    public byte[] compress(byte[] payloadByteArr) throws RpcException {
        if (null == payloadByteArr || 0 == payloadByteArr.length) {
            return new byte[0];
        }
        try {
            return org.xerial.snappy.Snappy.compress(payloadByteArr);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public OutputStream decorate(OutputStream outputStream) {
        return outputStream;
    }

    @Override
    public OutputStream compressInto(OutputStream sink) {
        return new BlockOutputStream(sink);
    }

    @Override
    public byte[] decompress(byte[] payloadByteArr) {
        if (null == payloadByteArr || 0 == payloadByteArr.length) {
            return new byte[0];
        }

        try {
            return org.xerial.snappy.Snappy.uncompress(payloadByteArr);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Snappy has no cheap streaming form that matches {@link #decompress(byte[])}: the peer expects one raw block.
     * Buffer the payload and write the compressed block on close, so the wire format stays the same as
     * {@link #compress(byte[])}.
     */
    private static final class BlockOutputStream extends ByteArrayOutputStream {

        private final OutputStream delegate;
        // close() must be idempotent: a second call would write the block again
        private boolean closed;

        private BlockOutputStream(OutputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try {
                if (count > 0) { // empty input stays empty, as in compress(byte[])
                    byte[] block = new byte[org.xerial.snappy.Snappy.maxCompressedLength(count)];
                    int length = org.xerial.snappy.Snappy.compress(buf, 0, count, block, 0);
                    delegate.write(block, 0, length);
                }
            } finally {
                delegate.close();
            }
        }
    }
}

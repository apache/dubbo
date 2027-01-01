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
package org.apache.dubbo.remoting.http12.message;

import org.apache.dubbo.common.config.Configuration;
import org.apache.dubbo.common.config.ConfigurationUtils;
import org.apache.dubbo.remoting.http12.CompositeInputStream;
import org.apache.dubbo.remoting.http12.exception.DecodeException;
import org.apache.dubbo.rpc.Constants;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

public class LengthFieldStreamingDecoder implements StreamingDecoder {

    private long pendingDeliveries;

    private boolean inDelivery = false;

    private boolean closing;

    private boolean closed;

    private DecodeState state = DecodeState.HEADER;

    private final CompositeInputStream accumulate = new CompositeInputStream();

    private FragmentListener listener;

    private final int lengthFieldOffset;

    private final int lengthFieldLength;

    private final int maxMessageSize;

    private int requiredLength;

    private int creditedBytes;

    public LengthFieldStreamingDecoder() {
        this(4);
    }

    public LengthFieldStreamingDecoder(int lengthFieldLength) {
        this(0, lengthFieldLength);
    }

    public LengthFieldStreamingDecoder(int lengthFieldOffset, int lengthFieldLength) {
        this.lengthFieldOffset = lengthFieldOffset;
        this.lengthFieldLength = lengthFieldLength;
        this.requiredLength = lengthFieldOffset + lengthFieldLength;
        Configuration conf = ConfigurationUtils.getGlobalConfiguration(ApplicationModel.defaultModel());
        this.maxMessageSize = conf.getInt(Constants.H2_SETTINGS_MAX_MESSAGE_SIZE, 50 * 1024 * 1024);
    }

    @Override
    public final void decode(InputStream inputStream) throws DecodeException {
        if (closing || closed) {
            try {
                inputStream.close();
            } catch (IOException e) {
                throw new DecodeException(e);
            }
            return;
        }
        accumulate.addInputStream(inputStream);
        deliver();
    }

    @Override
    public final void request(int numMessages) {
        if (isClosed()) {
            return;
        }
        pendingDeliveries += numMessages;
        deliver();
    }

    /**
     * Marks the decoder for closing. The decoder will actually close when all
     * requested messages have been delivered and no more data is available (stalled).
     */
    @Override
    public final void close() {
        if (isClosed()) {
            return;
        }
        closing = true;
        if (!inDelivery) {
            closeIfStalled();
        }
    }

    private void closeIfStalled() {
        if (closed) {
            return;
        }
        checkEndOfInput();
        if (!isStalled()) {
            return;
        }
        closed = true;
        try {
            accumulate.close();
        } catch (IOException e) {
            // ignore
        }
        if (listener != null) {
            listener.onClose();
        }
    }

    /**
     * Returns true if the decoder has been closed.
     */
    private boolean isClosed() {
        return closed;
    }

    @Override
    public final void onStreamClosed() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            accumulate.close();
        } catch (IOException e) {
            throw new DecodeException(e);
        }
    }

    @Override
    public final void setFragmentListener(FragmentListener listener) {
        this.listener = listener;
        if (pendingDeliveries > 0) {
            deliver();
        }
    }

    private void deliver() {
        if (inDelivery || closed) {
            return;
        }
        inDelivery = true;
        try {
            while (pendingDeliveries > 0 && !closed) {
                if (state == DecodeState.HEADER && accumulate.available() >= requiredLength) {
                    processHeader();
                }
                if (listener == null) {
                    break;
                }
                int available = Math.min(requiredLength, accumulate.available());
                int frameBytes =
                        state == DecodeState.HEADER ? available : lengthFieldOffset + lengthFieldLength + available;
                if (frameBytes > creditedBytes) {
                    int bytesRead = frameBytes - creditedBytes;
                    creditedBytes = frameBytes;
                    listener.bytesRead(bytesRead);
                    continue;
                }
                if (available < requiredLength) {
                    break;
                }
                processBody();
            }
            if (closing) {
                closeIfStalled();
            }
        } catch (IOException e) {
            throw new DecodeException(e);
        } finally {
            inDelivery = false;
        }
    }

    /**
     * Returns true if there's no more data available to process.
     */
    private boolean isStalled() {
        return requiredLength != 0 && accumulate.available() == 0;
    }

    private void checkEndOfInput() {
        int remaining = accumulate.available();
        boolean truncated = remaining < requiredLength && (state == DecodeState.PAYLOAD || remaining > 0);
        try {
            validateEndOfInput(truncated, remaining);
        } catch (RuntimeException e) {
            onStreamClosed();
            throw e;
        }
    }

    /** Protocols may reject incomplete frames without discarding complete frames awaiting demand. */
    protected void validateEndOfInput(boolean truncated, int bufferedBytes) {}

    private void processHeader() throws IOException {
        byte[] offsetData = new byte[lengthFieldOffset];
        int ignore = accumulate.read(offsetData);
        processOffset(new ByteArrayInputStream(offsetData), lengthFieldOffset);
        byte[] lengthBytes = new byte[lengthFieldLength];
        ignore = accumulate.read(lengthBytes);
        requiredLength = bytesToInt(lengthBytes);

        // Validate bounds
        if (requiredLength < 0) {
            throw new RpcException("Invalid message length: " + requiredLength);
        }
        if (requiredLength > maxMessageSize) {
            throw new RpcException(String.format("Message size %d exceeds limit %d", requiredLength, maxMessageSize));
        }

        // Continue reading the frame body.
        state = DecodeState.PAYLOAD;
    }

    protected void processOffset(InputStream inputStream, int lengthFieldOffset) throws IOException {
        // default skip offset
        skipOffset(inputStream, lengthFieldOffset);
    }

    private void skipOffset(InputStream inputStream, int lengthFieldOffset) throws IOException {
        if (lengthFieldOffset != 0) {
            return;
        }
        int ignore = inputStream.read(new byte[lengthFieldOffset]);
    }

    private void processBody() throws IOException {
        MessageStream messageStream = readMessageStream(accumulate, requiredLength);
        state = DecodeState.HEADER;
        requiredLength = lengthFieldOffset + lengthFieldLength;
        creditedBytes = 0;
        pendingDeliveries--;
        invokeListener(messageStream.inputStream, messageStream.length);
    }

    public void invokeListener(InputStream inputStream, int messageLength) {
        this.listener.onFragmentMessage(inputStream, messageLength);
    }

    /**
     * Read message from the input stream and return it as a MessageStream.
     */
    protected MessageStream readMessageStream(InputStream inputStream, int length) throws IOException {
        InputStream boundedStream = new BoundedInputStream(inputStream, length);
        return new MessageStream(boundedStream, length);
    }

    protected byte[] readRawMessage(InputStream inputStream, int length) throws IOException {
        byte[] data = new byte[length];
        inputStream.read(data, 0, length);
        return data;
    }

    protected static class MessageStream {

        public final InputStream inputStream;
        public final int length;

        public MessageStream(InputStream inputStream, int length) {
            this.inputStream = inputStream;
            this.length = length;
        }
    }

    /**
     * A bounded InputStream that reads at most 'limit' bytes from the source stream.
     * Extends BufferedInputStream to support mark/reset, which is required by
     * deserializers like Hessian2.
     */
    private static class BoundedInputStream extends BufferedInputStream {

        private final int limit;
        private int remaining;
        private int markedRemaining;

        public BoundedInputStream(InputStream source, int limit) {
            super(source, Math.max(1, limit));
            this.limit = limit;
            this.remaining = limit;
            this.markedRemaining = limit;
        }

        @Override
        public synchronized int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int result = super.read();
            if (result != -1) {
                remaining--;
            }
            return result;
        }

        @Override
        public synchronized int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int toRead = Math.min(len, remaining);
            int result = super.read(b, off, toRead);
            if (result > 0) {
                remaining -= result;
            }
            return result;
        }

        @Override
        public synchronized int available() throws IOException {
            return Math.min(super.available(), remaining);
        }

        @Override
        public synchronized void mark(int readlimit) {
            // Force readlimit to be at least the remaining message length.
            // This ensures mark is always valid within the bounded stream,
            // regardless of what readlimit is passed by the deserializer (e.g., Hessian2).
            super.mark(Math.max(readlimit, limit));
            markedRemaining = remaining;
        }

        @Override
        public synchronized void reset() throws IOException {
            super.reset();
            // Restore the remaining count to the value at mark time
            remaining = markedRemaining;
        }
    }

    protected static int bytesToInt(byte[] bytes) {
        return ((bytes[0] & 0xFF) << 24) | ((bytes[1] & 0xFF) << 16) | ((bytes[2] & 0xFF) << 8) | (bytes[3]) & 0xFF;
    }

    private enum DecodeState {
        HEADER,
        PAYLOAD
    }
}

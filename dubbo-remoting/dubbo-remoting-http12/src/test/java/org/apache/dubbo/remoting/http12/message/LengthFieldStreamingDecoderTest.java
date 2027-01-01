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

import org.apache.dubbo.rpc.Constants;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.model.ApplicationModel;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import com.google.protobuf.StringValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class LengthFieldStreamingDecoderTest {

    @Test
    void closesInputReceivedAfterStreamClosed() {
        LengthFieldStreamingDecoder decoder = new LengthFieldStreamingDecoder();
        decoder.onStreamClosed();
        CloseTrackingInputStream inputStream = new CloseTrackingInputStream(new byte[] {0});

        decoder.decode(inputStream);

        assertTrue(inputStream.closed);
    }

    @Test
    void closesInputReceivedWhileDecoderClosing() {
        LengthFieldStreamingDecoder decoder = new LengthFieldStreamingDecoder();
        decoder.decode(new ByteArrayInputStream(new byte[] {0}));
        decoder.close();
        CloseTrackingInputStream inputStream = new CloseTrackingInputStream(new byte[] {0});

        decoder.decode(inputStream);

        assertTrue(inputStream.closed);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 5, 7})
    void creditsBufferedBytesWhenListenerIsRegistered(int split) {
        LengthFieldStreamingDecoder decoder = new LengthFieldStreamingDecoder(1, 4);
        byte[] frame = {0, 0, 0, 0, 3, 10, 1, 'a'};
        decoder.request(1);
        decoder.decode(new ByteArrayInputStream(frame, 0, split));

        ProtobufFragmentListener listener = new ProtobufFragmentListener();
        decoder.setFragmentListener(listener);
        assertEquals(Arrays.asList(split), listener.bytesRead);
        assertTrue(listener.values.isEmpty());

        decoder.decode(new ByteArrayInputStream(frame, split, frame.length - split));
        assertEquals(Arrays.asList(split, frame.length - split), listener.bytesRead);
        assertEquals(Arrays.asList("a"), listener.values);
    }

    @Test
    void deliversBufferedEmptyMessageBeforeClosingWhenListenerArrives() {
        LengthFieldStreamingDecoder decoder = new LengthFieldStreamingDecoder(1, 4);
        decoder.request(1);
        decoder.decode(new ByteArrayInputStream(new byte[5]));
        decoder.close();

        ProtobufFragmentListener listener = new ProtobufFragmentListener();
        decoder.setFragmentListener(listener);

        assertEquals(Arrays.asList(5), listener.bytesRead);
        assertEquals(Arrays.asList(""), listener.values);
        assertEquals(1, listener.messagesAtClose);
    }

    @Test
    void closeDoesNotRetryAnEmptyMessageRejectedByTheListener() {
        LengthFieldStreamingDecoder decoder = new LengthFieldStreamingDecoder(1, 4);
        ProtobufFragmentListener listener = new ProtobufFragmentListener();
        listener.afterMessage = () -> {
            throw new IllegalStateException();
        };
        decoder.setFragmentListener(listener);
        decoder.request(1);

        assertThrows(IllegalStateException.class, () -> decoder.decode(new ByteArrayInputStream(new byte[5])));
        decoder.close();

        assertEquals(Arrays.asList(""), listener.values);
        assertEquals(Arrays.asList(5), listener.bytesRead);
        assertEquals(1, listener.messagesAtClose);
    }

    @Test
    void deliversDataReceivedDuringCreditCallbackWithoutAnotherRequest() {
        LengthFieldStreamingDecoder decoder = new LengthFieldStreamingDecoder(1, 4);
        ProtobufFragmentListener listener = new ProtobufFragmentListener();
        listener.onCredit = () -> {
            if (listener.bytesRead.size() == 1) {
                decoder.decode(new ByteArrayInputStream(new byte[] {0, 0, 3, 10, 1, 'a'}));
            }
        };
        decoder.setFragmentListener(listener);
        decoder.request(1);
        decoder.decode(new ByteArrayInputStream(new byte[2]));

        assertEquals(Arrays.asList(2, 6), listener.bytesRead);
        assertEquals(Arrays.asList("a"), listener.values);
    }

    @Test
    void stopsCreditingBufferedDataWhenListenerClosesStream() {
        LengthFieldStreamingDecoder decoder = new LengthFieldStreamingDecoder(1, 4);
        ProtobufFragmentListener listener = new ProtobufFragmentListener();
        listener.afterMessage = decoder::onStreamClosed;
        decoder.setFragmentListener(listener);
        decoder.request(2);
        decoder.decode(new ByteArrayInputStream(new byte[] {0, 0, 0, 0, 3, 10, 1, 'a', 0, 0}));

        assertEquals(Arrays.asList("a"), listener.values);
        assertEquals(Arrays.asList(8), listener.bytesRead);

        ProtobufFragmentListener replacement = new ProtobufFragmentListener();
        decoder.setFragmentListener(replacement);
        assertTrue(replacement.bytesRead.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyForcedCloseDuringCreditCallbackDiscardsAnEmptyMessage(boolean forced) {
        LengthFieldStreamingDecoder decoder = new LengthFieldStreamingDecoder(1, 4);
        ProtobufFragmentListener listener = new ProtobufFragmentListener();
        listener.onCredit = forced ? decoder::onStreamClosed : decoder::close;
        decoder.setFragmentListener(listener);
        decoder.request(1);
        decoder.decode(new ByteArrayInputStream(new byte[5]));

        assertEquals(Arrays.asList(5), listener.bytesRead);
        assertEquals(forced ? 0 : 1, listener.values.size());
        assertEquals(forced ? -1 : 1, listener.messagesAtClose);
    }

    @Test
    void deliversEmptyProtobufPayload() {
        LengthFieldStreamingDecoder decoder = new LengthFieldStreamingDecoder(1, 4);
        ProtobufFragmentListener listener = new ProtobufFragmentListener();
        decoder.setFragmentListener(listener);
        decoder.request(1);

        decoder.decode(new ByteArrayInputStream(new byte[] {0, 0, 0, 0, 0}));

        assertEquals(Arrays.asList(""), listener.values);
        assertEquals(Arrays.asList(0), listener.lengths);
        assertEquals(Arrays.asList(5), listener.bytesRead);
    }

    @Test
    void emptyPayloadsConsumeOneRequestWithoutReadingAdjacentFrames() {
        LengthFieldStreamingDecoder decoder = new LengthFieldStreamingDecoder(1, 4);
        ProtobufFragmentListener listener = new ProtobufFragmentListener();
        decoder.setFragmentListener(listener);
        decoder.decode(new ByteArrayInputStream(new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 3, 10, 1, 'a', 0, 0, 0, 0, 0}));
        assertTrue(listener.values.isEmpty());
        assertTrue(listener.bytesRead.isEmpty());

        decoder.request(1);
        assertEquals(Arrays.asList(""), listener.values);
        assertEquals(Arrays.asList(5), listener.bytesRead);

        decoder.request(1);
        assertEquals(Arrays.asList("", "a"), listener.values);
        assertEquals(Arrays.asList(5, 8), listener.bytesRead);

        decoder.request(1);
        assertEquals(Arrays.asList("", "a", ""), listener.values);
        assertEquals(Arrays.asList(0, 3, 0), listener.lengths);
        assertEquals(Arrays.asList(5, 8, 5), listener.bytesRead);
        decoder.request(1);
        assertEquals(3, listener.values.size());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5})
    void deliversEmptyPayloadAcrossInputBoundaries(int split) {
        LengthFieldStreamingDecoder decoder = new LengthFieldStreamingDecoder(1, 4);
        ProtobufFragmentListener listener = new ProtobufFragmentListener();
        decoder.setFragmentListener(listener);
        decoder.request(2);
        byte[] frames = {0, 0, 0, 0, 0, 0, 0, 0, 0, 3, 10, 1, 'a'};

        decoder.decode(new ByteArrayInputStream(Arrays.copyOfRange(frames, 0, split)));
        assertEquals(split == 5 ? 1 : 0, listener.values.size());
        assertEquals(Arrays.asList(split), listener.bytesRead);
        decoder.decode(new ByteArrayInputStream(Arrays.copyOfRange(frames, split, frames.length)));

        assertEquals(Arrays.asList("", "a"), listener.values);
        assertEquals(Arrays.asList(0, 3), listener.lengths);
        List<Integer> expectedCredits = split == 5 ? Arrays.asList(5, 8) : Arrays.asList(split, 5 - split, 8);
        assertEquals(expectedCredits, listener.bytesRead);
    }

    @Test
    void honorsMaxMessageSizeFromSystemProperty() {
        System.setProperty(Constants.H2_SETTINGS_MAX_MESSAGE_SIZE, "16");
        try {
            assertRejectsMessageLargerThan16Bytes();
        } finally {
            System.clearProperty(Constants.H2_SETTINGS_MAX_MESSAGE_SIZE);
        }
    }

    @Test
    void honorsMaxMessageSizeFromApplicationProperties() {
        // Spring Boot properties are copied into the application configuration by DubboContextPostProcessor
        Map<String, String> appConfig =
                ApplicationModel.defaultModel().modelEnvironment().getAppConfigMap();
        appConfig.put(Constants.H2_SETTINGS_MAX_MESSAGE_SIZE, "16");
        try {
            assertRejectsMessageLargerThan16Bytes();
        } finally {
            appConfig.remove(Constants.H2_SETTINGS_MAX_MESSAGE_SIZE);
        }
    }

    private static void assertRejectsMessageLargerThan16Bytes() {
        LengthFieldStreamingDecoder decoder = new LengthFieldStreamingDecoder();
        decoder.request(1);

        RpcException exception = assertThrows(
                RpcException.class, () -> decoder.decode(new ByteArrayInputStream(new byte[] {0, 0, 0, 32})));
        assertEquals("Message size 32 exceeds limit 16", exception.getMessage());
    }

    private static final class ProtobufFragmentListener implements StreamingDecoder.FragmentListener {

        private final List<String> values = new ArrayList<>();
        private final List<Integer> lengths = new ArrayList<>();
        private final List<Integer> bytesRead = new ArrayList<>();
        private Runnable onCredit = () -> {};
        private Runnable afterMessage = () -> {};
        private int messagesAtClose = -1;

        @Override
        public void bytesRead(int numBytes) {
            bytesRead.add(numBytes);
            onCredit.run();
        }

        @Override
        public void onClose() {
            messagesAtClose = values.size();
        }

        @Override
        public void onFragmentMessage(InputStream rawMessage, int messageLength) {
            try {
                values.add(StringValue.parseFrom(rawMessage).getValue());
                lengths.add(messageLength);
                assertEquals(0, rawMessage.available());
                assertEquals(-1, rawMessage.read());
                assertEquals(-1, rawMessage.read(new byte[1]));
                afterMessage.run();
            } catch (IOException e) {
                fail(e);
            }
        }
    }

    private static final class CloseTrackingInputStream extends ByteArrayInputStream {

        private boolean closed;

        private CloseTrackingInputStream(byte[] buf) {
            super(buf);
        }

        @Override
        public void close() throws IOException {
            this.closed = true;
            super.close();
        }
    }
}

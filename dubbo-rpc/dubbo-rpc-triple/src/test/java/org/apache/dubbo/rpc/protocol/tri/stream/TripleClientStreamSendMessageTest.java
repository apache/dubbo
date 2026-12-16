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
package org.apache.dubbo.rpc.protocol.tri.stream;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.protocol.tri.command.DataQueueCommand;
import org.apache.dubbo.rpc.protocol.tri.command.QueuedCommand;
import org.apache.dubbo.rpc.protocol.tri.compressor.Compressor;
import org.apache.dubbo.rpc.protocol.tri.compressor.Gzip;
import org.apache.dubbo.rpc.protocol.tri.compressor.Identity;
import org.apache.dubbo.rpc.protocol.tri.h12.http2.Http2TripleClientStream;
import org.apache.dubbo.rpc.protocol.tri.transport.TripleWriteQueue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.channel.ChannelFuture;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Compression runs on the calling thread and flow control counts wire bytes, the same split grpc-java uses.
 */
class TripleClientStreamSendMessageTest {

    private static final byte[] PAYLOAD = new byte[2048];

    private TripleWriteQueue writeQueue;
    private EmbeddedChannel channel;
    private AbstractTripleClientStream stream;

    @BeforeEach
    void setUp() {
        writeQueue = mock(TripleWriteQueue.class);
        channel = new EmbeddedChannel();
        when(writeQueue.enqueueFuture(any(QueuedCommand.class), any(Executor.class)))
                .thenReturn(channel.newPromise());
        Http2StreamChannel http2StreamChannel = mock(Http2StreamChannel.class);
        when(http2StreamChannel.isActive()).thenReturn(true);
        when(http2StreamChannel.newSucceededFuture()).thenReturn(channel.newSucceededFuture());
        when(http2StreamChannel.eventLoop()).thenReturn(channel.eventLoop());
        when(http2StreamChannel.newPromise()).thenReturn(channel.newPromise());
        when(http2StreamChannel.parent()).thenReturn(channel);
        URL url = URL.valueOf("tri://127.0.0.1:8080/foo.bar.service");
        stream = new Http2TripleClientStream(
                url.getOrDefaultFrameworkModel(),
                ImmediateEventExecutor.INSTANCE,
                writeQueue,
                new MockClientStreamListener(),
                http2StreamChannel);
        stream.initStream();
    }

    @AfterEach
    void release() {
        // frames that stayed in the mocked queue are never written, so the test owns them
        ArgumentCaptor<QueuedCommand> captor = ArgumentCaptor.forClass(QueuedCommand.class);
        verify(writeQueue, atLeast(0)).enqueueFuture(captor.capture(), any(Executor.class));
        captor.getAllValues().stream()
                .filter(DataQueueCommand.class::isInstance)
                .forEach(command -> ((DataQueueCommand) command).cancel());
        channel.finishAndReleaseAll();
    }

    private DataQueueCommand sentCommand() {
        ArgumentCaptor<QueuedCommand> captor = ArgumentCaptor.forClass(QueuedCommand.class);
        verify(writeQueue, atLeastOnce()).enqueueFuture(captor.capture(), any(Executor.class));
        QueuedCommand last = captor.getAllValues().get(captor.getAllValues().size() - 1);
        return (DataQueueCommand) last;
    }

    @Test
    void compressesOnTheCallingThread() {
        AtomicReference<Thread> compressedOn = new AtomicReference<>();
        Gzip gzip = new Gzip();
        Compressor spy = new Gzip() {
            @Override
            public OutputStream decorate(OutputStream outputStream) {
                compressedOn.set(Thread.currentThread());
                return gzip.decorate(outputStream);
            }
        };
        stream.sendMessage(new ByteArrayInputStream(PAYLOAD), PAYLOAD.length, spy);
        assertSame(Thread.currentThread(), compressedOn.get());
    }

    @Test
    void flowControlCountsTheWireBytes() {
        stream.sendMessage(new ByteArrayInputStream(PAYLOAD), PAYLOAD.length, new Gzip());
        int wire = sentCommand().getData().readableBytes();
        // zeros compress to far less than the raw size
        assertFalse(wire >= PAYLOAD.length);
        assertEquals(wire, stream.getNumSentBytesQueued());
    }

    @Test
    void identityCountsThePayloadPlusTheFrameHeader() {
        stream.sendMessage(new ByteArrayInputStream(PAYLOAD), PAYLOAD.length, Identity.IDENTITY);
        assertEquals(PAYLOAD.length + MessageFramer.HEADER_LENGTH, stream.getNumSentBytesQueued());
    }

    @Test
    void failedEnqueueReleasesTheFrameAndRollsBackTheCount() {
        AtomicReference<DataQueueCommand> seen = new AtomicReference<>();
        when(writeQueue.enqueueFuture(any(QueuedCommand.class), any(Executor.class)))
                .thenAnswer(invocation -> {
                    seen.set((DataQueueCommand) invocation.getArgument(0));
                    throw new RejectedExecutionException("queue closed");
                });
        ChannelFuture result = stream.sendMessage(new ByteArrayInputStream(PAYLOAD), PAYLOAD.length, Identity.IDENTITY);
        assertFalse(result.isSuccess());
        assertNull(seen.get().getData());
        assertEquals(0, stream.getNumSentBytesQueued());
    }

    @Test
    void failedCompressionThrowsWithoutQueuingAnything() {
        Compressor failing = new Identity() {
            @Override
            public String getMessageEncoding() {
                return "failing";
            }

            @Override
            public OutputStream decorate(OutputStream outputStream) {
                return new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        throw new IOException("boom");
                    }
                };
            }
        };
        assertThrows(
                UncheckedIOException.class,
                () -> stream.sendMessage(new ByteArrayInputStream(PAYLOAD), PAYLOAD.length, failing));
        assertEquals(0, stream.getNumSentBytesQueued());
        verify(writeQueue, never()).enqueueFuture(any(DataQueueCommand.class), any(Executor.class));
    }
}

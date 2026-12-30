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
package org.apache.dubbo.remoting.transport.netty4.ssl;

import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;

import javax.net.ssl.SSLHandshakeException;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests TLS handshake log size, cause details and admission.
 *
 * @date 2026/11/29
 */
class TlsHandshakeFailureLoggerTest {

    @Test
    void reportsBoundedCauseAndSummarizesSuppressedFailures() {
        ErrorTypeAwareLogger logger = mock(ErrorTypeAwareLogger.class);
        when(logger.isErrorEnabled()).thenReturn(true);
        AtomicLong clock = new AtomicLong();
        TlsHandshakeFailureLogger failures = new TlsHandshakeFailureLogger(logger, clock::get);

        SSLHandshakeException error = new SSLHandshakeException("sensitive certificate detail");
        error.initCause(new IllegalArgumentException("sensitive provider detail"));
        for (int i = 0; i < 8; i++) {
            failures.log("code", "TLS server handshake failed", error);
        }
        clock.set(TimeUnit.SECONDS.toNanos(10));
        failures.log("code", "TLS server handshake failed", error);

        ArgumentCaptor<String> captured = ArgumentCaptor.forClass(String.class);
        verify(logger, times(6)).error(eq("code"), eq(""), eq(""), captured.capture());
        assertTrue(captured.getAllValues().get(5).contains("suppressed 3 TLS failures"));
        for (String message : captured.getAllValues()) {
            assertTrue(message.contains("SSLHandshakeException"));
            assertTrue(message.contains("IllegalArgumentException"));
            assertTrue(message.contains(" at "));
            assertTrue(message.length() <= 2048);
            assertFalse(message.contains("sensitive"));
        }
    }
}

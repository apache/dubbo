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
package org.apache.dubbo.remoting.exchange.support.header;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.remoting.Client;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

public class HeaderExchangeClientTest {
    @Test
    void testReconnect() {
        HeaderExchangeClient headerExchangeClient = new HeaderExchangeClient(Mockito.mock(Client.class), false);

        Assertions.assertTrue(headerExchangeClient.shouldReconnect(URL.valueOf("localhost")));
        Assertions.assertTrue(headerExchangeClient.shouldReconnect(URL.valueOf("localhost?reconnect=true")));
        Assertions.assertTrue(headerExchangeClient.shouldReconnect(URL.valueOf("localhost?reconnect=tRue")));
        Assertions.assertTrue(headerExchangeClient.shouldReconnect(URL.valueOf("localhost?reconnect=30000")));
        Assertions.assertTrue(headerExchangeClient.shouldReconnect(URL.valueOf("localhost?reconnect=0")));
        Assertions.assertTrue(headerExchangeClient.shouldReconnect(URL.valueOf("localhost?reconnect=-1")));
        Assertions.assertFalse(headerExchangeClient.shouldReconnect(URL.valueOf("localhost?reconnect=false")));
        Assertions.assertFalse(headerExchangeClient.shouldReconnect(URL.valueOf("localhost?reconnect=FALSE")));
    }

    @Test
    void testCloseDoesNotDeadlockWithReconnectTimerTask() throws Exception {
        Client client = Mockito.mock(Client.class);
        URL url = URL.valueOf("dubbo://127.0.0.1:20880?heartbeat=1000&heartbeat.timeout=2000"
                + "&dubbo.application.least-reconnect-duration=100");
        Mockito.when(client.getUrl()).thenReturn(url);

        // Hold the reconnect timer thread inside doTask(), just before it calls
        // the synchronized reconnect() on the HeaderExchangeClient.
        CountDownLatch reconnectCheckEntered = new CountDownLatch(1);
        CountDownLatch releaseReconnectCheck = new CountDownLatch(1);
        AtomicBoolean firstConnectedCheck = new AtomicBoolean(true);
        Mockito.when(client.isConnected()).thenAnswer(invocation -> {
            if (firstConnectedCheck.compareAndSet(true, false)) {
                reconnectCheckEntered.countDown();
                releaseReconnectCheck.await(10, TimeUnit.SECONDS);
            }
            return false;
        });

        HeaderExchangeClient headerExchangeClient = new HeaderExchangeClient(client, true);
        Assertions.assertTrue(reconnectCheckEntered.await(10, TimeUnit.SECONDS), "reconnect timer task did not run");

        // close() is synchronized on the client and cancels the timer tasks.
        Thread closeThread = new Thread(headerExchangeClient::close, "header-exchange-close-test");
        closeThread.setDaemon(true);
        closeThread.start();

        // Give close() a chance to reach the timer-task cancellation, then let
        // the timer thread proceed towards reconnect().
        Thread.sleep(300);
        releaseReconnectCheck.countDown();

        closeThread.join(TimeUnit.SECONDS.toMillis(10));
        Assertions.assertFalse(
                closeThread.isAlive(), "close() deadlocked with the reconnect timer task calling reconnect()");
    }
}

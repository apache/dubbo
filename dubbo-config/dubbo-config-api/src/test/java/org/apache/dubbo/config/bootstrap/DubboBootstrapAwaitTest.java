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
package org.apache.dubbo.config.bootstrap;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class DubboBootstrapAwaitTest {

    @Test
    void awaitReturnsWhenInterruptedInsteadOfBusyLooping() throws Exception {
        DubboBootstrap bootstrap = DubboBootstrap.newInstance();
        AtomicBoolean interruptFlagPreserved = new AtomicBoolean(false);
        Thread awaitThread = new Thread(
                () -> {
                    bootstrap.await();
                    interruptFlagPreserved.set(Thread.currentThread().isInterrupted());
                },
                "dubbo-bootstrap-await-test");
        awaitThread.setDaemon(true);
        awaitThread.start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (awaitThread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            Assertions.assertEquals(Thread.State.WAITING, awaitThread.getState());

            awaitThread.interrupt();
            awaitThread.join(TimeUnit.SECONDS.toMillis(5));

            Assertions.assertFalse(
                    awaitThread.isAlive(), "await() should return after interrupt instead of busy-looping");
            Assertions.assertTrue(interruptFlagPreserved.get(), "interrupt status should be preserved");
        } finally {
            if (!awaitThread.isAlive()) {
                bootstrap.destroy();
            }
        }
    }
}

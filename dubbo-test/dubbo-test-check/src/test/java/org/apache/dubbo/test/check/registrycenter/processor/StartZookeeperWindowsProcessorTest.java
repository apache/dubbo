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
package org.apache.dubbo.test.check.registrycenter.processor;

import org.apache.dubbo.test.check.exception.DubboTestException;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StartZookeeperWindowsProcessorTest {

    private final StartZookeeperWindowsProcessor processor = new StartZookeeperWindowsProcessor();

    @Test
    void testAwaitZookeeperReadyWhenPortAlreadyListening() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int port = serverSocket.getLocalPort();
            CompletableFuture<Integer> future = new CompletableFuture<>();
            assertDoesNotThrow(() -> processor.awaitZookeeperReady(port, future, 2000));
        }
    }

    @Test
    void testAwaitZookeeperReadyWhenPortBecomesAvailable() throws IOException {
        int port;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = probe.getLocalPort();
        }
        CompletableFuture<Integer> future = new CompletableFuture<>();
        CompletableFuture<ServerSocket> serverFuture = CompletableFuture.supplyAsync(() -> {
            try {
                TimeUnit.MILLISECONDS.sleep(200);
                return new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        try {
            assertDoesNotThrow(() -> processor.awaitZookeeperReady(port, future, 5000));
        } finally {
            serverFuture.thenAccept(server -> {
                try {
                    server.close();
                } catch (IOException ignored) {
                }
            });
        }
    }

    @Test
    void testAwaitZookeeperReadyFailsFastWhenProcessExits() throws IOException {
        int unusedPort = findUnusedPort();
        CompletableFuture<Integer> exitedFuture = CompletableFuture.completedFuture(1);

        long startNanos = System.nanoTime();
        DubboTestException ex = assertThrows(
                DubboTestException.class, () -> processor.awaitZookeeperReady(unusedPort, exitedFuture, 5000));
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertTrue(ex.getMessage().contains("exited unexpectedly"));
        assertTrue(elapsedMillis < 2000, "Expected fail-fast, but took " + elapsedMillis + "ms");
    }

    @Test
    void testAwaitZookeeperReadyFailsFastWhenProcessThrowsException() throws IOException {
        int unusedPort = findUnusedPort();
        CompletableFuture<Integer> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new IOException("zkServer.cmd failed"));

        DubboTestException ex = assertThrows(
                DubboTestException.class, () -> processor.awaitZookeeperReady(unusedPort, failedFuture, 5000));
        assertTrue(ex.getMessage().contains("Failed to start zookeeper-"));
    }

    @Test
    void testAwaitZookeeperReadyTimesOut() throws IOException {
        int unusedPort = findUnusedPort();
        CompletableFuture<Integer> runningFuture = new CompletableFuture<>();

        DubboTestException ex = assertThrows(
                DubboTestException.class, () -> processor.awaitZookeeperReady(unusedPort, runningFuture, 300));
        assertTrue(ex.getMessage().contains("Timed out"));
    }

    @Test
    void testAwaitZookeeperReadyFailsWhenPortIsListeningButProcessFails() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int port = serverSocket.getLocalPort();

            CompletableFuture<Integer> failedFuture = new CompletableFuture<>();
            failedFuture.completeExceptionally(new IOException("zkServer.cmd failed"));

            DubboTestException ex = assertThrows(
                    DubboTestException.class, () -> processor.awaitZookeeperReady(port, failedFuture, 5000));

            assertTrue(ex.getMessage().contains("Failed to start zookeeper-"));
        }
    }

    private int findUnusedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }
}

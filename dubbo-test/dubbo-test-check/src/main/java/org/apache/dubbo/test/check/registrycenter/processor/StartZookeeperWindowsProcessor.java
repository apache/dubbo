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

import org.apache.dubbo.common.logger.Logger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.test.check.exception.DubboTestException;
import org.apache.dubbo.test.check.registrycenter.Processor;
import org.apache.dubbo.test.check.registrycenter.context.ZookeeperWindowsContext;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.apache.commons.exec.CommandLine;
import org.apache.commons.exec.DefaultExecutor;
import org.apache.commons.exec.Executor;

/**
 * Create {@link Process} to start zookeeper on Windows OS.
 */
public class StartZookeeperWindowsProcessor extends ZookeeperWindowsProcessor {

    private static final Logger logger = LoggerFactory.getLogger(StartZookeeperWindowsProcessor.class);

    private static final long STARTUP_TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis(30);

    private static final long POLL_INTERVAL_MILLIS = 100;

    private static final int SOCKET_CONNECT_TIMEOUT_MILLIS = 200;

    /**
     * The {@link Processor} to find the pid of zookeeper instance.
     */
    private final Processor findPidProcessor = new FindPidWindowsProcessor();

    /**
     * The {@link Processor} to kill the pid of zookeeper instance.
     */
    private final Processor killPidProcessor = new KillProcessWindowsProcessor();

    @Override
    protected void doProcess(ZookeeperWindowsContext context) throws DubboTestException {
        // find pid and save into global context.
        this.findPidProcessor.process(context);
        // kill pid of zookeeper instance if exists
        this.killPidProcessor.process(context);
        Map<Integer, Future<Integer>> futures = new LinkedHashMap<>();
        for (int clientPort : context.getClientPorts()) {
            logger.info(String.format("The zookeeper-%d is starting...", clientPort));
            Path zookeeperBin = Paths.get(
                    context.getSourceFile().getParent().toString(),
                    String.valueOf(clientPort),
                    context.getUnpackedDirectory(),
                    "bin");
            Executor executor = new DefaultExecutor();
            executor.setExitValues(null);
            executor.setWatchdog(context.getWatchdog());
            CommandLine cmdLine = new CommandLine("cmd.exe");
            cmdLine.addArgument("/c");
            cmdLine.addArgument(Paths.get(zookeeperBin.toString(), "zkServer.cmd")
                    .toAbsolutePath()
                    .toString());
            futures.put(clientPort, context.getExecutorService().submit(() -> executor.execute(cmdLine)));
        }
        for (Map.Entry<Integer, Future<Integer>> entry : futures.entrySet()) {
            this.awaitZookeeperReady(entry.getKey(), entry.getValue(), STARTUP_TIMEOUT_MILLIS);
        }
    }

    /**
     * Wait until the zookeeper instance on the given port is accepting connections, or fail fast if its process exits.
     *
     * @param clientPort    the client port of zookeeper instance.
     * @param future        the future of the started zookeeper process.
     * @param timeoutMillis the maximum time to wait in milliseconds.
     * @throws DubboTestException if the process exits prematurely, times out, or is interrupted.
     */
    void awaitZookeeperReady(int clientPort, Future<?> future, long timeoutMillis) throws DubboTestException {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadlineNanos) {
            if (future.isDone()) {
                try {
                    future.get();
                } catch (ExecutionException | CancellationException e) {
                    throw new DubboTestException(String.format("Failed to start zookeeper-%d", clientPort), e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new DubboTestException(
                            String.format("Interrupted while starting zookeeper-%d", clientPort), e);
                }
                throw new DubboTestException(
                        String.format("Failed to start zookeeper-%d, process exited unexpectedly", clientPort));
            }

            if (this.isPortReady(clientPort) && !future.isDone()) {
                return;
            }
            try {
                TimeUnit.MILLISECONDS.sleep(POLL_INTERVAL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DubboTestException(
                        String.format("Interrupted while waiting for zookeeper-%d to start", clientPort), e);
            }
        }
        throw new DubboTestException(
                String.format("Timed out waiting for zookeeper-%d to start within %d ms", clientPort, timeoutMillis));
    }

    private boolean isPortReady(int clientPort) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", clientPort), SOCKET_CONNECT_TIMEOUT_MILLIS);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}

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
package org.apache.dubbo.qos.logging;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class LoggerLevelCompatibilityTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"logback", "slf4j-log4j2", "log4j2", "jdk", "unsupported-slf4j"})
    void realAdapterAndBindingInAFreshJvm(String mode) throws Exception {
        List<String> entries = new ArrayList<>();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        for (String entry : classpath.split(Pattern.quote(File.pathSeparator))) {
            String name = Paths.get(entry).getFileName().toString();
            boolean logging = name.contains("slf4j") || name.startsWith("logback-") || name.startsWith("log4j-");
            boolean keep = !logging;
            if ("logback".equals(mode)) {
                keep |= name.startsWith("slf4j-api-") || name.startsWith("logback-");
            } else if ("slf4j-log4j2".equals(mode)) {
                keep |= name.startsWith("slf4j-api-")
                        || name.startsWith("log4j-slf4j")
                        || name.startsWith("log4j-core-")
                        || name.startsWith("log4j-api-");
            } else if ("log4j2".equals(mode)) {
                keep |= name.startsWith("log4j-core-") || name.startsWith("log4j-api-");
            } else if ("unsupported-slf4j".equals(mode)) {
                keep |= name.startsWith("slf4j-api-");
            }
            if (keep) {
                entries.add(entry);
            }
        }
        String adapter = "jdk".equals(mode) ? "jdk" : "log4j2".equals(mode) ? "log4j2" : "slf4j";
        Path output = directory.resolve(mode + ".log");
        Process process = new ProcessBuilder(
                        Paths.get(System.getProperty("java.home"), "bin", "java")
                                .toString(),
                        "-Ddubbo.application.logger=" + adapter,
                        "-cp",
                        String.join(File.pathSeparator, entries),
                        LoggerLevelCompatibilityProbe.class.getName(),
                        mode)
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "child JVM timed out: " + mode);
            String text = new String(Files.readAllBytes(output), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), text);
            assertTrue(text.contains("LOGLEVEL_COMPATIBILITY_OK"), text);
        } finally {
            process.destroyForcibly();
        }
    }
}

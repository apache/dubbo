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
package org.apache.dubbo.common.utils;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class PathUtilsTest {
    @Test
    void testBuildPath() {
        Assertions.assertEquals("a/b/c", PathUtils.buildPath("a", "b", "c"));
        Assertions.assertEquals("root/sub", PathUtils.buildPath("root", "sub"));
    }

    @Test
    void testBuildPathKeepsRepeatedSegments() {
        // identical segments are distinct path levels and must not be collapsed
        Assertions.assertEquals("root/api/api", PathUtils.buildPath("root", "api", "api"));
        Assertions.assertEquals("a/a", PathUtils.buildPath("a", "a"));
        Assertions.assertEquals(
                "metadata/org.demo.Svc/v1/v1/provider",
                PathUtils.buildPath("metadata", "org.demo.Svc", "v1", "v1", "provider"));
        // empty segments are still skipped
        Assertions.assertEquals("a/b", PathUtils.buildPath("a", "", null, "b"));
    }

    @Test
    void testNormalize() {
        Assertions.assertEquals("/path", PathUtils.normalize("//path"));
        Assertions.assertEquals("/api/v1", PathUtils.normalize("/api/v1?name=dubbo"));
        // Empty and Null handling (The "Edge Cases")
        Assertions.assertEquals("/", PathUtils.normalize(""));
        Assertions.assertEquals("/", PathUtils.normalize(null));
        // Multiple slashes
        Assertions.assertEquals("/a/b/c", PathUtils.normalize("/a//b///c"));
    }
}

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

/**
 * {@link ExceptionUtils} Test
 */
class ExceptionUtilsTest {

    @Test
    void testAppendFailureReturnsLaterFailureWhenNoEarlierFailure() {
        IllegalStateException later = new IllegalStateException("later");
        Assertions.assertSame(later, ExceptionUtils.appendFailure(null, later));
        Assertions.assertArrayEquals(new Throwable[0], later.getSuppressed());
    }

    @Test
    void testAppendFailureAttachesSuppressed() {
        IllegalStateException first = new IllegalStateException("first");
        IllegalStateException later = new IllegalStateException("later");

        Assertions.assertSame(first, ExceptionUtils.appendFailure(first, later));
        Assertions.assertArrayEquals(new Throwable[] {later}, first.getSuppressed());
    }

    @Test
    void testAppendFailureDoesNotSelfSuppress() {
        IllegalStateException failure = new IllegalStateException("shared");

        Assertions.assertSame(failure, ExceptionUtils.appendFailure(failure, failure));
        Assertions.assertArrayEquals(new Throwable[0], failure.getSuppressed());
    }
}

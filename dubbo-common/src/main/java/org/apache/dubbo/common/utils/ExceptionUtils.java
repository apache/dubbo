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

/**
 * Exception Utilities.
 */
public final class ExceptionUtils {

    private ExceptionUtils() {}

    /**
     * Record the failure {@code t}, attaching it as a suppressed exception to {@code failure}
     * if an earlier failure already exists. The same instance is never suppressed on itself.
     *
     * @param failure the earlier failure, may be {@code null}
     * @param t the failure to record
     * @return {@code t} if {@code failure} is {@code null}, otherwise {@code failure}
     */
    public static Throwable appendFailure(Throwable failure, Throwable t) {
        if (failure == null) {
            return t;
        }
        if (failure != t) {
            failure.addSuppressed(t);
        }
        return failure;
    }
}

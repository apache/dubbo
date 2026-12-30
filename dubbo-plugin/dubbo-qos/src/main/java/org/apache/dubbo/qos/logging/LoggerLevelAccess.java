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

/** Optional control-plane capability; no change to the LoggerAdapter SPI or logging hot path. */
interface LoggerLevelAccess {
    String backend();

    String originalConfiguredLevel();

    String configuredLevel() throws Exception;

    String effectiveLevel() throws Exception;

    /** Must check the original adapter/context/configuration before any mutation or restoration. */
    boolean isCurrent() throws Exception;

    void setLevel(String level) throws Exception;

    /** Restores the explicit level, including the original absence of an explicit setting. */
    void restore() throws Exception;

    interface Resolver {
        LoggerLevelAccess resolve(String name) throws Exception;
    }
}

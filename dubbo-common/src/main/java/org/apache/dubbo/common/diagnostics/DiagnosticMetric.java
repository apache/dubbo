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
package org.apache.dubbo.common.diagnostics;

/** Fixed metric dimensions. Identifiers, methods, addresses and trace IDs are never metric labels. */
public enum DiagnosticMetric {
    CONSUMER_CALL_SUCCESS,
    CONSUMER_CALL_FAILURE,
    PROVIDER_CALL_SUCCESS,
    PROVIDER_CALL_FAILURE,
    CALL_TIMEOUT,
    CALL_NO_ADDRESS,
    CALL_SERIALIZATION,
    CALL_NETWORK,
    CALL_CANCELLED,
    ATTEMPT_FAILURE,
    DISCOVERY_RECEIVED,
    DISCOVERY_APPLIED,
    DISCOVERY_REJECTED,
    ROUTED_TO_ZERO,
    CLIENT_ENCODE_FAILURE,
    PROVIDER_DECODE_FAILURE,
    PROVIDER_ENCODE_FAILURE,
    CLIENT_DECODE_FAILURE,
    LATE_RESPONSE
}

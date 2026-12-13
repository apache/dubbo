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
package org.apache.dubbo.remoting.http12.h2;

import org.apache.dubbo.remoting.http12.HttpInputMessage;

public interface Http2InputMessage extends HttpInputMessage, Http2StreamFrame {

    /**
     * Immutable DATA payload length captured on receipt, excluding padding; -1 if unknown.
     * This is not the body's remaining readable length and must not be inferred from available().
     */
    default int getDataLength() {
        return -1;
    }

    /**
     * Immutable initial HTTP/2 flow-controlled byte count, including padding; -1 if unknown.
     * This evidence does not imply that these bytes still need to be consumed: the transport
     * may already have returned them automatically.
     */
    default int getFlowControlledBytes() {
        return -1;
    }
}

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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.extension.ExtensionScope;
import org.apache.dubbo.common.extension.SPI;
import org.apache.dubbo.rpc.model.FrameworkModel;

/**
 * Decorates every selected listener, including the default non-SPI factory, before request dispatch.
 *
 * <p>The decorated listener returned by {@link #decorate} is registered on the stream channel's close future
 * as the terminal cleanup hook. Implementations must forward {@code close()} (and the other lifecycle
 * callbacks) to the wrapped listener, otherwise request resources such as the form/multipart decoder
 * will never be released.
 */
@SPI(scope = ExtensionScope.FRAMEWORK)
public interface Http2ServerTransportListenerDecorator {
    Http2TransportListener decorate(
            Http2TransportListener listener, H2StreamChannel channel, URL url, FrameworkModel framework);
}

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
package org.apache.dubbo.rpc.cluster;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcException;

import java.util.List;

/**
 * Opt-in selection phase before state and ordinary routers. The inherited route method is invoked
 * once on the available invokers, in router priority order, and must return a subset of its input.
 * Selection ownership belongs to the invocation, not the router chain or a diagnostic snapshot.
 * Ordinary routers that do not implement this interface retain their existing execution order.
 */
public interface PreRoutingRouter extends Router {
    /**
     * Validate each subsequent routing boundary, including empty results and early termination.
     * Lists describe the previous accepted candidates and the current output; they must not be mutated.
     * Implementations may reject overlapping governance with {@link RoutingConflictException}.
     * This rejection is terminal for the invocation: callers must propagate it, not recover with an
     * empty candidate list, retry routing, or dispatch the rejected request.
     */
    <T> void validateCandidates(
            List<Invoker<T>> previous, List<Invoker<T>> result, URL url, Invocation invocation, String routerName);

    /** Explicit opt-in governance rejection; ordinary routing failures retain their existing fallback. */
    final class RoutingConflictException extends RpcException {
        private static final long serialVersionUID = 1L;

        public RoutingConflictException(String message) {
            super(message);
        }
    }
}

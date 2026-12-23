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
package org.apache.dubbo.xds.managed;

import org.apache.dubbo.xds.workload.v2.SyncRequest;
import org.apache.dubbo.xds.workload.v2.SyncResponse;
import org.apache.dubbo.xds.workload.v2.WorkloadGrpc;

import java.util.concurrent.TimeUnit;

import com.google.protobuf.Struct;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ClientCalls;

/** One deadline for a complete Pod-local exchange, including version negotiation. */
final class WorkloadExchange {
    static final String REVISION_PROTOCOL = "revision-v1";
    private static final int MAX_BYTES = 512 * 1024;
    private final Channel channel;
    private final WorkloadGrpc.WorkloadBlockingStub stub;
    private long retryV2At;
    private boolean legacy;

    WorkloadExchange(Channel channel) {
        this.channel = channel;
        stub = WorkloadGrpc.newBlockingStub(channel)
                .withWaitForReady()
                .withMaxInboundMessageSize(MAX_BYTES)
                .withMaxOutboundMessageSize(MAX_BYTES);
    }

    // ManagedWorkload serializes syncs, including the final withdrawal.
    SyncResponse sync(SyncRequest request) {
        Deadline deadline = Deadline.after(8, TimeUnit.SECONDS);
        if (!legacy || System.nanoTime() - retryV2At >= 0) {
            try {
                SyncResponse response = stub.withDeadline(deadline).sync(request);
                legacy = false;
                return response;
            } catch (StatusRuntimeException e) {
                if (e.getStatus().getCode() != Status.Code.UNIMPLEMENTED) throw e;
                legacy = true;
                retryV2At = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
            }
        }
        Struct response = ClientCalls.blockingUnaryCall(
                channel,
                LegacyWorkload.SYNC,
                CallOptions.DEFAULT
                        .withWaitForReady()
                        .withDeadline(deadline)
                        .withMaxInboundMessageSize(MAX_BYTES)
                        .withMaxOutboundMessageSize(MAX_BYTES),
                LegacyWorkload.request(request));
        return LegacyWorkload.response(response);
    }
}

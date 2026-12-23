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

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.util.Scanner;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.protobuf.ListValue;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkloadExchangeTest {
    private ManagedChannel channel;
    private Server server;
    private final AtomicInteger oldCalls = new AtomicInteger();
    private volatile Struct lastLegacy;

    private static byte[] fixture(String name) {
        InputStream in = WorkloadExchangeTest.class.getResourceAsStream("/workload/v2/" + name + ".hex");
        assertNotNull(in);
        try (Scanner scanner = new Scanner(in, "US-ASCII")) {
            String text = scanner.next();
            byte[] data = new byte[text.length() / 2];
            for (int i = 0; i < data.length; i++)
                data[i] = (byte) Integer.parseInt(text.substring(2 * i, 2 * i + 2), 16);
            return data;
        }
    }

    private WorkloadExchange connect(WorkloadGrpc.WorkloadImplBase service) throws Exception {
        NettyServerBuilder builder = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0));
        if (service != null) builder.addService(service);
        server = builder.addService(ServerServiceDefinition.builder("dubbo.platform.v1.Workload")
                        .addMethod(LegacyWorkload.SYNC, ServerCalls.asyncUnaryCall((in, out) -> {
                            oldCalls.incrementAndGet();
                            lastLegacy = in;
                            out.onNext(Struct.newBuilder()
                                    .putFields(
                                            "bindings",
                                            Value.newBuilder()
                                                    .setListValue(ListValue.getDefaultInstance())
                                                    .build())
                                    .build());
                            out.onCompleted();
                        }))
                        .build())
                .build()
                .start();
        channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort())
                .usePlaintext()
                .build();
        return new WorkloadExchange(channel);
    }

    @AfterEach
    void close() {
        if (channel != null) channel.shutdownNow();
        if (server != null) server.shutdownNow();
    }

    @Test
    void exchangesSharedWireExamplesWithoutLosingCountersOrOptionalPresence() throws Exception {
        SyncRequest request = SyncRequest.parseFrom(fixture("request"));
        SyncResponse response = SyncResponse.parseFrom(fixture("response"));
        assertArrayEquals(fixture("request"), request.toByteArray());
        assertArrayEquals(fixture("response"), response.toByteArray());
        assertEquals(9007199254740993L, request.getServed().getSuccessful());
        assertEquals(
                "pricing", request.getMappingCandidatesOrThrow("demo.Price").getNames(0));
        assertFalse(response.getBindings(0).hasGatewayIdentity());
        assertEquals(request.getReferences(0), response.getBindings(0).getContract());
        assertEquals(
                1,
                response.getMetadataRevisionsOrThrow(response.getBindings(0).getTarget())
                        .getMembersCount());
        WorkloadExchange exchange = connect(new WorkloadGrpc.WorkloadImplBase() {
            @Override
            public void sync(SyncRequest in, StreamObserver<SyncResponse> out) {
                if (!request.equals(in)) {
                    out.onError(Status.INVALID_ARGUMENT.asRuntimeException());
                    return;
                }
                out.onNext(response);
                out.onCompleted();
            }
        });
        assertEquals(response, exchange.sync(request));
        assertEquals(0, oldCalls.get());
    }

    @Test
    void unsupportedMethodFallsBackToV1ShapeAndRequiresLegacyNegotiation() throws Exception {
        WorkloadExchange exchange = connect(null);
        SyncResponse response = exchange.sync(SyncRequest.parseFrom(fixture("request")));
        assertEquals(1, oldCalls.get());
        assertTrue(response.getComplete());
        assertEquals(0, response.getBindingsCount());
        assertEquals("", response.getMetadataProtocol());
        assertEquals(
                "pricing",
                lastLegacy
                        .getFieldsOrThrow("mappingCandidates")
                        .getStructValue()
                        .getFieldsOrThrow("demo.Price")
                        .getListValue()
                        .getValues(0)
                        .getStringValue());
        assertEquals(
                "demo.Price",
                lastLegacy
                        .getFieldsOrThrow("references")
                        .getListValue()
                        .getValues(0)
                        .getStructValue()
                        .getFieldsOrThrow("interface")
                        .getStringValue());
        assertEquals(
                500,
                lastLegacy
                        .getFieldsOrThrow("reports")
                        .getListValue()
                        .getValues(0)
                        .getStructValue()
                        .getFieldsOrThrow("timeoutMillis")
                        .getNumberValue());
        assertThrows(IllegalArgumentException.class, () -> LegacyWorkload.response(Struct.getDefaultInstance()));
    }

    @Test
    void neverDowngradesOnAuthorizationTimeoutOrInvalidResponses() throws Exception {
        Status[] errors = {
            Status.PERMISSION_DENIED,
            Status.UNAUTHENTICATED,
            Status.DEADLINE_EXCEEDED,
            Status.UNAVAILABLE,
            Status.INVALID_ARGUMENT,
            Status.DATA_LOSS
        };
        AtomicInteger index = new AtomicInteger();
        WorkloadExchange exchange = connect(new WorkloadGrpc.WorkloadImplBase() {
            @Override
            public void sync(SyncRequest in, StreamObserver<SyncResponse> out) {
                out.onError(errors[index.getAndIncrement()].asRuntimeException());
            }
        });
        for (Status error : errors) {
            StatusRuntimeException failure =
                    assertThrows(StatusRuntimeException.class, () -> exchange.sync(SyncRequest.getDefaultInstance()));
            assertEquals(error.getCode(), failure.getStatus().getCode());
        }
        assertEquals(0, oldCalls.get());
    }
}

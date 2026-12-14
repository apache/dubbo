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

import org.apache.dubbo.xds.workload.v2.Calls;
import org.apache.dubbo.xds.workload.v2.Contract;
import org.apache.dubbo.xds.workload.v2.DestinationReport;
import org.apache.dubbo.xds.workload.v2.MetadataReads;
import org.apache.dubbo.xds.workload.v2.Report;
import org.apache.dubbo.xds.workload.v2.ResourceReport;
import org.apache.dubbo.xds.workload.v2.SyncRequest;
import org.apache.dubbo.xds.workload.v2.SyncResponse;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.ListValue;
import com.google.protobuf.Message;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import com.google.protobuf.util.JsonFormat;
import io.grpc.MethodDescriptor;
import io.grpc.protobuf.ProtoUtils;

/** Compatibility boundary for the untyped v1 socket. Never use protobuf JSON for v1 numeric fields. */
final class LegacyWorkload {
    static final MethodDescriptor<Struct, Struct> SYNC = MethodDescriptor.<Struct, Struct>newBuilder()
            .setFullMethodName("dubbo.platform.v1.Workload/Sync")
            .setType(MethodDescriptor.MethodType.UNARY)
            .setRequestMarshaller(ProtoUtils.marshaller(Struct.getDefaultInstance()))
            .setResponseMarshaller(ProtoUtils.marshaller(Struct.getDefaultInstance()))
            .build();

    // v1 agents reject unknown fields. Never forward future v2 additions by reflection.
    private static final Map<Class<?>, Integer> LAST_V1_FIELD = new HashMap<>();

    static {
        LAST_V1_FIELD.put(SyncRequest.class, SyncRequest.REPORTS_FIELD_NUMBER);
        LAST_V1_FIELD.put(Contract.class, Contract.PROTOCOL_FIELD_NUMBER);
        LAST_V1_FIELD.put(Report.class, Report.METADATA_READS_FIELD_NUMBER);
        LAST_V1_FIELD.put(ResourceReport.class, ResourceReport.ACCEPTED_AT_FIELD_NUMBER);
        LAST_V1_FIELD.put(DestinationReport.class, DestinationReport.LAST_HIT_FIELD_NUMBER);
        LAST_V1_FIELD.put(MetadataReads.class, MetadataReads.DIRECT_FIELD_NUMBER);
        LAST_V1_FIELD.put(Calls.class, Calls.ELAPSED_MICROS_FIELD_NUMBER);
    }

    private LegacyWorkload() {}

    static Struct request(SyncRequest request) {
        Struct.Builder result = object(request);
        if (request.getMappingCandidatesCount() != 0) {
            Struct.Builder mappings = Struct.newBuilder();
            request.getMappingCandidatesMap()
                    .forEach((name, apps) -> mappings.putFields(name, value(apps.getNamesList())));
            result.putFields(
                    "mappingCandidates",
                    Value.newBuilder().setStructValue(mappings).build());
        }
        return result.build();
    }

    private static Struct.Builder object(Message message) {
        Struct.Builder out = Struct.newBuilder();
        for (FieldDescriptor field : message.getDescriptorForType().getFields()) {
            if (field.getNumber() > LAST_V1_FIELD.get(message.getClass())
                    || field.isMapField()
                    || (field.hasPresence() && !message.hasField(field))) continue;
            Object item = message.getField(field);
            if (message instanceof SyncRequest
                    && (field.getNumber() == SyncRequest.METADATA_REVISION_FIELD_NUMBER && item.equals("")
                            || field.getNumber() == SyncRequest.REPORTS_FIELD_NUMBER && ((List<?>) item).isEmpty()))
                continue;
            out.putFields(field.getJsonName(), value(item));
        }
        return out;
    }

    private static Value value(Object item) {
        Value.Builder out = Value.newBuilder();
        if (item instanceof List) {
            ListValue.Builder list = ListValue.newBuilder();
            for (Object entry : (List<?>) item) list.addValues(value(entry));
            return out.setListValue(list).build();
        }
        if (item instanceof Message)
            return out.setStructValue(object((Message) item)).build();
        if (item instanceof Number)
            return out.setNumberValue(((Number) item).doubleValue()).build();
        if (item instanceof Boolean) return out.setBoolValue((Boolean) item).build();
        return out.setStringValue((String) item).build();
    }

    static SyncResponse response(Struct response) {
        if (!response.getFieldsOrThrow("bindings").hasListValue()) {
            throw new IllegalArgumentException("Missing workload bindings");
        }
        boolean revisions = response.getFieldsOrDefault("revisionSupport", Value.getDefaultInstance())
                .getBoolValue();
        SyncResponse.Builder result = SyncResponse.newBuilder();
        try {
            JsonFormat.parser()
                    .ignoringUnknownFields()
                    .merge(JsonFormat.printer().print(response), result);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Invalid workload response", e);
        }
        return result.setComplete(true)
                .setMetadataProtocol(revisions ? WorkloadExchange.REVISION_PROTOCOL : "")
                .build();
    }
}

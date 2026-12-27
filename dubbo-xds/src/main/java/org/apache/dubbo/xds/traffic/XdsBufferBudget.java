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
package org.apache.dubbo.xds.traffic;

import org.apache.dubbo.rpc.TriRpcStatus;
import org.apache.dubbo.rpc.model.PackableMethod;
import org.apache.dubbo.rpc.protocol.tri.call.SerializedRequest;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Atomic accounting of retained encoded bytes, not an estimate of POJO heap size. */
final class XdsBufferBudget {
    static final String ATTRIBUTE = "dubbo.xds.deferred-byte-budget";
    static final long CALL_BYTES = 4L * 1024 * 1024;
    static final long REFERENCE_BYTES = 16L * 1024 * 1024;
    static final long PROCESS_BYTES = 64L * 1024 * 1024;
    private static final Object LOCK = new Object();
    private static long process;
    private static long rejected;

    static long rejected() {
        synchronized (LOCK) {
            return rejected;
        }
    }

    private XdsBufferBudget() {}

    static long processBytes() {
        synchronized (LOCK) {
            return process;
        }
    }

    static final class Reference {
        private long bytes;
        private long rejected;

        long rejected() {
            synchronized (LOCK) {
                return rejected;
            }
        }

        Call newCall() {
            return new Call(this);
        }

        long bytes() {
            synchronized (LOCK) {
                return bytes;
            }
        }
    }

    static final class Call {
        private final Reference reference;
        private final Map<SerializedRequest, Retention> retained = new IdentityHashMap<>();
        private long bytes;

        private Call(Reference reference) {
            this.reference = reference;
        }

        Reservation encode(PackableMethod method, Object message, BooleanSupplier cancelled) throws Exception {
            if (message instanceof SerializedRequest) return reserve((SerializedRequest) message);
            Retention storage = new Retention(0, null);
            Reservation reservation = new Reservation(this, storage);
            SerializedRequest.Allocation allocation = new SerializedRequest.Allocation() {
                public AutoCloseable reserveCopy(int size) {
                    return Call.this.reserve(size);
                }

                public void reserve(int size) {
                    synchronized (LOCK) {
                        checkCapacity(size);
                        storage.size += size;
                        bytes += size;
                        reference.bytes += size;
                        process += size;
                    }
                }

                public void release(int size) {
                    synchronized (LOCK) {
                        storage.size -= size;
                        bytes -= size;
                        reference.bytes -= size;
                        process -= size;
                    }
                    XdsExecutionPool.buffersReleased();
                }
            };
            try {
                SerializedRequest encoded = SerializedRequest.encode(method, message, allocation, cancelled);
                synchronized (LOCK) {
                    storage.encoded = encoded;
                    retained.put(encoded, storage);
                }
                return reservation;
            } catch (Throwable error) {
                reservation.close();
                throw error;
            }
        }

        private void checkCapacity(int size) {
            if (size > CALL_BYTES - bytes
                    || size > REFERENCE_BYTES - reference.bytes
                    || size > PROCESS_BYTES - process) {
                reference.rejected++;
                rejected++;
                throw TriRpcStatus.fromCode(TriRpcStatus.Code.RESOURCE_EXHAUSTED)
                        .withDescription("xDS encoding/retained call/reference/process byte budget exhausted")
                        .asException();
            }
        }

        Reservation reserve(int size) {
            return reserve(size, null);
        }

        Reservation reserve(SerializedRequest encoded) {
            return reserve(encoded.allocationSize(), encoded);
        }

        private Reservation reserve(int size, SerializedRequest encoded) {
            if (size < 0) throw new IllegalArgumentException("Negative encoded message size");
            synchronized (LOCK) {
                Retention existing = encoded == null ? null : retained.get(encoded);
                if (existing != null) {
                    existing.owners++;
                    return new Reservation(this, existing);
                }
                checkCapacity(size);
                bytes += size;
                reference.bytes += size;
                process += size;
                Retention retention = new Retention(size, encoded);
                if (encoded != null) retained.put(encoded, retention);
                return new Reservation(this, retention);
            }
        }

        long bytes() {
            synchronized (LOCK) {
                return bytes;
            }
        }
    }

    // The same immutable marker can be handed between fault/readiness gates without another allocation.
    private static final class Retention {
        int size;
        SerializedRequest encoded;
        int owners = 1;

        Retention(int size, SerializedRequest encoded) {
            this.size = size;
            this.encoded = encoded;
        }
    }

    static final class Reservation implements AutoCloseable {
        private final Call call;
        private final Retention retention;
        private boolean released;

        private Reservation(Call call, Retention retention) {
            this.call = call;
            this.retention = retention;
        }

        SerializedRequest encoded() {
            return retention.encoded;
        }

        @Override
        public void close() {
            synchronized (LOCK) {
                if (released) return;
                released = true;
                if (--retention.owners != 0) return;
                if (retention.encoded != null) call.retained.remove(retention.encoded);
                call.bytes -= retention.size;
                call.reference.bytes -= retention.size;
                process -= retention.size;
            }
            // Never acquire the execution lock while holding the byte-accounting lock.
            XdsExecutionPool.buffersReleased();
        }
    }
}

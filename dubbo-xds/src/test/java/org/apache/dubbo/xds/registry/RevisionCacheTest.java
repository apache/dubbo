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
package org.apache.dubbo.xds.registry;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.metadata.MetadataInfo;
import org.apache.dubbo.metadata.MetadataService;
import org.apache.dubbo.metadata.report.MetadataReport;
import org.apache.dubbo.metadata.report.identifier.SubscriberMetadataIdentifier;
import org.apache.dubbo.xds.managed.MetadataRevisions;
import org.apache.dubbo.xds.workload.v2.RevisionSet;

import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.*;

class RevisionCacheTest {
    private final MetadataInfo metadata = metadata("inventory");
    private final String revision = metadata.getRevision();
    private final MetadataEntryOptions options = new MetadataEntryOptions(
            URL.valueOf("consumer://localhost/demo.Inventory?xds.metadata.application=inventory"),
            URL.valueOf("xds://localhost"),
            DiscoveryTarget.parse("tri://orders.apps.svc.cluster.local:7070"));

    private static MetadataInfo metadata(String app) {
        MetadataInfo info = new MetadataInfo(app);
        MetadataInfo.ServiceInfo item = new MetadataInfo.ServiceInfo(
                "demo.Inventory", "demo", "1", "tri", 50051, "demo.Inventory", Collections.emptyMap());
        info.getServices().put(item.getMatchKey(), item);
        info.calAndGetRevision();
        return info;
    }

    private RevisionSet hint() {
        return RevisionSet.newBuilder()
                .setApplication("inventory")
                .setGeneration(revision + revision)
                .addRevisions(revision)
                .build();
    }

    private ManagedMetadataStore store;

    @AfterEach
    void closeStore() {
        if (store != null) store.close();
    }

    @Test
    void boundedReadsAndLatestPublicationSurviveTemporaryFailure() throws Exception {
        MetadataReport report = mock(MetadataReport.class);
        when(report.shouldReportMetadata()).thenReturn(true);
        CountDownLatch blocked = new CountDownLatch(1);
        when(report.getAppMetadata(any(), anyMap())).thenAnswer(call -> {
            blocked.await(5, TimeUnit.SECONDS);
            return metadata;
        });
        doThrow(new IllegalStateException()).doNothing().when(report).publishAppMetadata(any(), any());
        store = new ManagedMetadataStore(report);
        try {
            assertNull(store.read("inventory", revision, 50));
            store.publish(metadata);
            verify(report, timeout(3500).times(2))
                    .publishAppMetadata(
                            any(), argThat(info -> revision.equals(info.getRevision()) && info.getContent() != null));
        } finally {
            blocked.countDown();
        }
    }

    private RevisionCache cache(MetadataReport report) {
        store = report == null ? null : new ManagedMetadataStore(report);
        return new RevisionCache(MetadataRevisions.parse(hint(), "inventory"), 30000, store);
    }

    private static XdsEndpoint endpoint(String scope) {
        XdsEndpoint endpoint = mock(XdsEndpoint.class);
        doReturn(Collections.singletonList(scope)).when(endpoint).metadataScope();
        return endpoint;
    }

    private MetadataRevisions membership(String authority, String stamp) {
        String key = XdsEndpoint.endpointKey("10.5.0.1", 50051);
        return MetadataRevisions.parse(
                hint().toBuilder()
                        .setAuthority(authority)
                        .putMembers(key, stamp)
                        .build(),
                "inventory");
    }

    @Test
    void reusesVerifiedPayloadAcrossScaleUpButRequiresFreshEndpointConfirmation() throws Exception {
        String key = XdsEndpoint.endpointKey("10.5.0.1", 50051);
        assertEquals("532c81ec6c66fb8c15f8c6225a15e436", key);
        assertEquals("193666566a9d66e67f4188947211eb12", XdsEndpoint.endpointKey("2001:db8::1", 50051));
        assertNull(XdsEndpoint.endpointKey("inventory.example", 50051));
        String changed = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        MetadataRevisions initial = membership(revision + revision, revision);
        MetadataRevisions reused = membership(revision + revision, changed);
        MetadataRevisions recreated = membership(changed + changed, changed);
        assertTrue(initial.sameMember(initial, key));
        assertFalse(reused.sameMember(initial, key));
        assertFalse(recreated.sameMember(reused, key));
        assertFalse(reused.sameMember(MetadataRevisions.parse(hint(), "inventory"), key));
        assertNull(membership(revision + revision, "invalid"));
        MetadataService service = mock(MetadataService.class);
        when(service.getMetadataRevision()).thenReturn(revision);
        when(service.getMetadataInfo(revision)).thenReturn(metadata);
        XdsEndpoint endpoint = endpoint("mesh");
        RevisionCache cache = new RevisionCache(initial, 30000, null);
        assertSame(metadata, cache.lookup(service, options, endpoint));
        cache = cache.advance(reused);
        for (int i = 0; i < 2048; i++) assertSame(metadata, cache.lookup(service, options, endpoint));
        verify(service, times(2049)).getMetadataRevision();
        verify(service).getMetadataInfo(revision);
        assertSame(metadata, cache.advance(recreated).lookup(service, options, endpoint));
        verify(service, times(2)).getMetadataInfo(revision);
    }

    @Test
    void verifiesEachEndpointAndCoalescesConcurrentPayloadReads() throws Exception {
        RevisionCache cache = cache(null);
        MetadataService service = mock(MetadataService.class);
        when(service.getMetadataRevision()).thenReturn(revision);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(service.getMetadataInfo(revision)).thenAnswer(invocation -> {
            started.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return metadata;
        });
        XdsEndpoint first = endpoint("same");
        XdsEndpoint second = endpoint("same");
        CompletableFuture<MetadataInfo> read = CompletableFuture.supplyAsync(() -> {
            try {
                return cache.lookup(service, options, first);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        try {
            // The other worker must still contact its endpoint before joining a shared lookup.
            MetadataService other = mock(MetadataService.class);
            when(other.getMetadataRevision()).thenAnswer(invocation -> {
                release.countDown();
                return revision;
            });
            assertSame(metadata, cache.lookup(other, options, second));
            verify(other, never()).getMetadataInfo(any());
        } finally {
            release.countDown();
        }
        assertSame(metadata, read.get(5, TimeUnit.SECONDS));
        verify(service).getMetadataInfo(revision);
        assertSame(metadata, cache.lookup(service, options, endpoint("rotated")));
        verify(service, times(2)).getMetadataInfo(revision);
    }

    @Test
    void staleOrDeniedEndpointCannotUseAnotherEndpointsCache() throws Exception {
        RevisionCache cache = cache(null);
        MetadataService service = mock(MetadataService.class);
        when(service.getMetadataRevision()).thenReturn(revision, "old", "").thenThrow(new SecurityException());
        when(service.getMetadataInfo(revision)).thenReturn(metadata);
        XdsEndpoint endpoint = endpoint("shared");
        assertSame(metadata, cache.lookup(service, options, endpoint));
        assertNull(cache.lookup(service, options, endpoint));
        assertNull(cache.lookup(service, options, endpoint));
        assertThrows(SecurityException.class, () -> cache.lookup(service, options, endpoint));
        verify(service).getMetadataInfo(revision);
    }

    @Test
    void verifiesFullReportBeforeCachingAndEvictsFailures() throws Exception {
        MetadataReport report = mock(MetadataReport.class);
        MetadataInfo forged = metadata("inventory");
        forged.getServices().clear();
        when(report.getAppMetadata(any(), anyMap())).thenReturn(forged, metadata("foreign"), metadata);
        MetadataService service = mock(MetadataService.class);
        when(service.getMetadataRevision()).thenReturn(revision);
        RevisionCache cache = cache(report);
        XdsEndpoint endpoint = endpoint("same");
        assertThrows(IllegalStateException.class, () -> cache.lookup(service, options, endpoint));
        assertThrows(IllegalStateException.class, () -> cache.lookup(service, options, endpoint));
        assertSame(metadata, cache.lookup(service, options, endpoint));
        assertSame(metadata, cache.lookup(service, options, endpoint));
        verify(report, times(3))
                .getAppMetadata(
                        argThat((SubscriberMetadataIdentifier id) ->
                                "inventory".equals(id.getApplication()) && revision.equals(id.getRevision())),
                        anyMap());
        verify(service, never()).getMetadataInfo(any());
    }

    @Test
    void missingReportFallsBackToConfirmedEndpoint() throws Exception {
        MetadataReport report = mock(MetadataReport.class);
        when(report.getAppMetadata(any(), anyMap())).thenThrow(new IllegalStateException());
        MetadataService service = mock(MetadataService.class);
        when(service.getMetadataRevision()).thenReturn(revision);
        when(service.getMetadataInfo(revision)).thenReturn(metadata);
        assertSame(metadata, cache(report).lookup(service, options, endpoint("same")));
        assertNull(MetadataRevisions.parse(hint(), "another"));
        assertNull(MetadataRevisions.parse(hint().toBuilder().clearGeneration().build(), "inventory"));
    }
}

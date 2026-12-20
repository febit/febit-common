/*
 * Copyright 2013-present febit.org (support@febit.org)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.febit.common.etcd.store;

import io.etcd.jetcd.options.PutOption;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;

import java.util.List;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EtcdAccessorDefaultTest {

    @SuppressWarnings("unchecked")
    private static EtcdAccessor<String, String> accessor(long revision) {
        var accessor = mock(EtcdAccessor.class, CALLS_REAL_METHODS);
        when(accessor.put(any(), any(), any(SidePut[].class)))
                .thenReturn(OptionalLong.of(revision));
        return accessor;
    }

    @SuppressWarnings("unchecked")
    private static List<Put<String, String>> capturePuts(EtcdAccessor<String, String> accessor) {
        var captor = ArgumentCaptor.forClass(List.class);
        verify(accessor).put(any(), captor.capture(), any(SidePut[].class));
        return captor.getValue();
    }

    @SuppressWarnings("unchecked")
    private static PutOption captureOption(EtcdAccessor<String, String> accessor) {
        var captor = ArgumentCaptor.forClass(PutOption.class);
        verify(accessor).put(captor.capture(), any(), any(SidePut[].class));
        return captor.getValue();
    }

    @Test
    void putDelegatesToCoreSinglePut() {
        var accessor = accessor(0L);
        when(accessor.put(any(PutOption.class), any(String.class), any(String.class)))
                .thenReturn(20L);

        assertEquals(20L, accessor.put("k", "v"));
        verify(accessor).put(PutOption.DEFAULT, "k", "v");
    }

    @Test
    void putWithLeaseDelegatesToCoreSinglePut() {
        var accessor = accessor(0L);
        when(accessor.put(any(PutOption.class), any(String.class), any(String.class)))
                .thenReturn(21L);

        assertEquals(21L, accessor.putWithLease("k", "v", 7L));
        var opt = ArgumentCaptor.forClass(PutOption.class);
        verify(accessor).put(opt.capture(), ArgumentMatchers.eq("k"),
                ArgumentMatchers.eq("v"));
        assertEquals(7L, opt.getValue().getLeaseId());
    }

    @Test
    void listWithPrefixDelegatesToRevisionScan() {
        var accessor = accessor(0L);
        var records = List.of(KVRecord.ofGeneric("k", "v", 1L));
        var scan = new EtcdAccessor.PrefixScan<>(5L, records);
        when(accessor.listWithPrefixWithRevision("p")).thenReturn(scan);

        assertEquals(records, accessor.listWithPrefix("p"));
    }

    @Test
    void casDelegatesToCorePutWithCasGuard() {
        var accessor = accessor(13L);

        assertEquals(13L, accessor.cas("k", "v", 3L).getAsLong());

        var puts = capturePuts(accessor);
        assertEquals(1, puts.size());
        assertEquals(3L, ((Put.Cas<String, String>) puts.get(0)).modRevision());
        assertEquals(PutOption.DEFAULT, captureOption(accessor));
    }

    @Test
    void casWithSidePutsDelegatesToCorePut() {
        var accessor = accessor(7L);
        SidePut<String, String> side = new SidePut.Overwrite<>(null, "sk", "sv");

        assertEquals(7L, accessor.cas("k", "v", 1L, side).getAsLong());

        var puts = capturePuts(accessor);
        assertEquals(1, puts.size());
        assertEquals("k", puts.get(0).key());
        assertEquals("v", puts.get(0).value());
        assertEquals(1L, ((Put.Cas<String, String>) puts.get(0)).modRevision());
        assertEquals(PutOption.DEFAULT, captureOption(accessor));

        var sides = ArgumentCaptor.forClass(SidePut[].class);
        verify(accessor).put(any(), any(), sides.capture());
        assertEquals(1, sides.getValue().length);
        assertSame(side, sides.getValue()[0]);
    }

    @Test
    void casBatchDelegatesToCorePut() {
        var accessor = accessor(8L);

        assertEquals(8L, accessor.casBatch(List.of(KVRecord.ofGeneric("k", "v", 2L))).getAsLong());

        var puts = capturePuts(accessor);
        assertEquals(1, puts.size());
        assertEquals(2L, ((Put.Cas<String, String>) puts.get(0)).modRevision());
        assertEquals(PutOption.DEFAULT, captureOption(accessor));
    }

    @Test
    void putIfAbsentDelegatesWithVersionZeroGuard() {
        var accessor = accessor(9L);

        assertEquals(9L, accessor.putIfAbsent("k", "v").getAsLong());

        var puts = capturePuts(accessor);
        assertEquals(1, puts.size());
        assertEquals(Put.IfAbsent.class, puts.get(0).getClass());
        assertEquals(PutOption.DEFAULT, captureOption(accessor));
    }

    @Test
    void putIfAbsentWithLeaseDelegatesWithLeaseOption() {
        var accessor = accessor(10L);

        assertEquals(10L, accessor.putIfAbsentWithLease("k", "v", 5L).getAsLong());

        assertEquals(5L, captureOption(accessor).getLeaseId());
        var puts = capturePuts(accessor);
        assertEquals(1, puts.size());
        assertEquals(Put.IfAbsent.class, puts.get(0).getClass());
    }

    @Test
    void putBatchDelegatesToCorePut() {
        var accessor = accessor(11L);
        var entries = List.of(Put.of("k", "v"));

        assertEquals(11L, accessor.putBatch(entries).getAsLong());

        assertEquals(entries, capturePuts(accessor));
        assertEquals(PutOption.DEFAULT, captureOption(accessor));
    }

    @Test
    void putBatchWithLeaseDelegatesWithLeaseOption() {
        var accessor = accessor(12L);
        var entries = List.of(Put.of("k", "v"));

        assertEquals(12L, accessor.putBatchWithLease(entries, 6L).getAsLong());

        assertEquals(6L, captureOption(accessor).getLeaseId());
        assertEquals(entries, capturePuts(accessor));
    }
}

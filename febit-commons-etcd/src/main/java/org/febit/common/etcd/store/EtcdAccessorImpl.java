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

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.DeleteOption;
import io.etcd.jetcd.options.GetOption;
import io.etcd.jetcd.options.PutOption;
import io.etcd.jetcd.options.WatchOption;

import org.febit.common.etcd.store.codec.CodecUtils;
import org.febit.common.etcd.store.codec.KVCodec;

import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;

/**
 * Default {@link EtcdAccessor} implementation backed by jetcd KV/Watch.
 *
 * <p>See {@link EtcdAccessor} for the typed contract, optimistic-locking and side-put semantics.
 *
 * @param <K> key type, typically a Sub record
 * @param <V> value type, typically a state record
 */
@Slf4j
@lombok.Builder(
        builderClassName = "Builder"
)
@Accessors(fluent = true)
public class EtcdAccessorImpl<K, V> implements EtcdAccessor<K, V> {

    @lombok.Getter
    @lombok.NonNull
    private final KV kv;
    @lombok.Getter
    @lombok.NonNull
    private final Watch watch;
    @lombok.Getter
    @lombok.NonNull
    private final KVCodec<K, V> codec;

    @lombok.NonNull
    private final EtcdMetrics metrics;

    @SuppressWarnings("java:S2142") // "InterruptedException" and "ThreadDeath" should not be ignored
    private <T> T await(CompletableFuture<T> future, String message) {
        try {
            return future.get();
        } catch (Exception e) {
            metrics.error().record(e);
            throw ExceptionUtils.unwrap(e, message);
        }
    }

    @Nullable
    private static Cmp conditionOf(Put<?, ?> put, ByteSequence key) {
        if (put instanceof Put.IfAbsent<?, ?>) {
            return new Cmp(key, Cmp.Op.EQUAL, CmpTarget.version(0));
        }
        if (put instanceof Put.Cas<?, ?> cas) {
            return new Cmp(key, Cmp.Op.EQUAL, CmpTarget.modRevision(cas.modRevision()));
        }
        return null;
    }

    @Nullable
    private static Cmp conditionOf(SidePut<?, ?> put, ByteSequence key) {
        if (put instanceof SidePut.IfAbsent<?, ?>) {
            return new Cmp(key, Cmp.Op.EQUAL, CmpTarget.version(0));
        }
        if (put instanceof SidePut.Cas<?, ?> cas) {
            return new Cmp(key, Cmp.Op.EQUAL, CmpTarget.modRevision(cas.modRevision()));
        }
        return null;
    }

    private Optional<KVRecord<K, V>> decode(@Nullable KeyValue src) {
        if (src == null) {
            return Optional.empty();
        }
        var key = codec.key().decode(src.getKey());
        if (key == null) {
            metrics.error().keyParse();
            return Optional.empty();
        }
        var value = codec.value().decode(src.getValue());
        if (value == null) {
            log.warn("[Etcd] Empty or unparseable value key={}", key);
            metrics.error().emptyValue();
            return Optional.empty();
        }
        return Optional.of(KVRecord.ofGeneric(key, value, src.getModRevision()));
    }

    @Override
    public Optional<KVRecord<K, V>> get(K key) {
        var resp = await(kv.get(codec.key().encode(key)), "Failed to get key: " + key);
        if (resp.getCount() == 0) {
            return Optional.empty();
        }
        return decode(resp.getKvs().getFirst());
    }

    @Override
    public List<K> listKeys(String prefix) {
        var opt = GetOption.builder()
                .isPrefix(true)
                .withKeysOnly(true)
                .build();
        var resp = await(
                kv.get(CodecUtils.bytes(prefix), opt),
                "Failed to list keys: " + prefix
        );
        return resp.getKvs().stream()
                .map(e -> codec.key().decode(e.getKey()))
                .filter(Objects::nonNull)
                .toList();
    }

    @Override
    public PrefixScan<K, V> listWithPrefixWithRevision(String prefix) {
        var opt = GetOption.builder()
                .isPrefix(true)
                .build();
        var resp = await(
                kv.get(CodecUtils.bytes(prefix), opt),
                "Failed to get prefix: " + prefix
        );
        var records = resp.getKvs().stream()
                .map(this::decode)
                .flatMap(Optional::stream)
                .toList();
        return new PrefixScan<>(resp.getHeader().getRevision(), records);
    }

    @Override
    public long countWithPrefix(String prefix) {
        var opt = GetOption.builder()
                .isPrefix(true)
                .withCountOnly(true)
                .build();
        var resp = await(
                kv.get(CodecUtils.bytes(prefix), opt),
                "Failed to count prefix: " + prefix
        );
        return resp.getCount();
    }

    @Override
    public long put(PutOption opt, K key, V value) {
        var encodedKey = codec.key().encode(key);
        var encodedValue = codec.value().encode(value);
        var resp = await(kv.put(encodedKey, encodedValue, opt), "Failed to put key: " + key);
        return resp.getHeader().getRevision();
    }

    @Override
    public OptionalLong put(PutOption opt, List<Put<K, V>> puts, SidePut<?, ?>... sidePuts) {
        if (puts.isEmpty() && sidePuts.length == 0) {
            return OptionalLong.empty();
        }
        var txn = kv.txn();
        var ops = new Op[puts.size() + sidePuts.length];
        var hasConditions = false;
        var firstKey = puts.isEmpty()
                ? sidePuts[0].encodedKey()
                : codec.key().encode(puts.getFirst().key());

        for (int i = 0; i < puts.size(); i++) {
            var e = puts.get(i);
            var key = i == 0 ? firstKey : codec.key().encode(e.key());
            var value = codec.value().encode(e.value());
            ops[i] = Op.put(key, value, opt);
            var cmp = conditionOf(e, key);
            if (cmp != null) {
                txn.If(cmp);
                hasConditions = true;
            }
        }

        for (int i = 0; i < sidePuts.length; i++) {
            var s = sidePuts[i];
            var key = puts.isEmpty() && i == 0 ? firstKey : s.encodedKey();
            var value = s.encodedValue();
            ops[puts.size() + i] = Op.put(key, value, PutOption.DEFAULT);
            var cmp = conditionOf(s, key);
            if (cmp != null) {
                txn.If(cmp);
                hasConditions = true;
            }
        }

        txn.Then(ops);
        if (hasConditions) {
            txn.Else(Op.get(firstKey, GetOption.DEFAULT));
        }

        var resp = await(txn.commit(), "Batch put failed");
        if (resp.isSucceeded()) {
            metrics.cas().batchSuccess();
            return OptionalLong.of(resp.getHeader().getRevision());
        }
        log.debug("[Etcd] Batch put conflict: conditions not met");
        metrics.cas().batchConflict();
        return OptionalLong.empty();
    }

    @Override
    public long delete(K key) {
        var resp = await(kv.delete(codec.key().encode(key)), "Failed to delete key: " + key);
        return resp.getDeleted();
    }

    @Override
    public long deleteWithPrefix(String prefix) {
        var opt = DeleteOption.builder().isPrefix(true).build();
        var resp = await(
                kv.delete(CodecUtils.bytes(prefix), opt),
                "Failed to delete prefix: " + prefix
        );
        log.debug("[Etcd] Deleted {} keys under prefix={}", resp.getDeleted(), prefix);
        return resp.getDeleted();
    }

    @Override
    public Watch.Watcher watch(K key, TypedWatchObserver<K, V> observer) {
        return watch0(
                codec.key().encode(key),
                WatchOption.builder().withPrevKV(true).build(),
                observer
        );
    }

    @Override
    public Watch.Watcher watchPrefix(String prefix, TypedWatchObserver<K, V> observer) {
        return watch0(
                CodecUtils.bytes(prefix),
                WatchOption.builder().isPrefix(true).withPrevKV(true).build(),
                observer
        );
    }

    private Watch.Watcher watch0(
            ByteSequence target, WatchOption opt, TypedWatchObserver<K, V> observer) {
        var listener = TypedWatchListenerAdapter.of(target, codec, observer, metrics);
        return watch.watch(target, opt, listener);
    }
}

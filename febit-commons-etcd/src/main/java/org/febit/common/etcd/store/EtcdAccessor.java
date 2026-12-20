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

import io.etcd.jetcd.KV;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.options.PutOption;

import org.febit.common.etcd.store.codec.KVCodec;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Typed accessor over Etcd KV operations: get, put, delete, CAS, and watch.
 *
 * <p>Binds a {@link KVCodec} (key encoding + value encoding) to the etcd client, so
 * callers work with typed objects ({@code K}, {@code V}) instead of raw {@code ByteSequence}.
 *
 * <h3>Optimistic locking</h3>
 * <p>{@link #get(K)} returns the value with its {@code modRevision}. Pass that revision to
 * {@link #cas(Object, Object, long)} — the write only succeeds if no other writer modified the key.
 * {@link #casBatch(List, SidePut[])} extends this to multiple keys in a single atomic transaction.
 *
 * <p>{@link #putIfAbsent(Object, Object, SidePut[])} uses {@code version == 0} as the guard: atomically checks
 * that the key does not exist before writing. This is the basis for heartbeat lease creation.
 *
 * <h3>Side-put</h3>
 * <p>{@link #cas(Object, Object, long, SidePut[])} and {@link #putIfAbsentWithLease(Object, Object, long, SidePut[])}
 * atomically write additional keys (different types) in the same transaction &mdash; for example,
 * writing a running marker when transitioning pipeline state.
 *
 * <h3>Quick start</h3>
 * <pre>{@code
 * // Read → modify → CAS
 * var entry = accessor.get(stub);
 * if (entry.isPresent()) {
 *     var next = entry.get().value().transitionToRunning();
 *     accessor.cas(stub, next, entry.get().revision());
 * }
 *
 * // putIfAbsent with lease (heartbeat)
 * accessor.putIfAbsentWithLease(stub, heartbeat, leaseId);
 * }</pre>
 *
 * @param <K> key type, typically a Sub record
 * @param <V> value type, typically a state record
 */
public interface EtcdAccessor<K, V> {

    /**
     * Reads a single key, returning the decoded record with its {@code modRevision}.
     *
     * <p>The revision is the optimistic-lock token for {@link #cas(K, V, long)}.
     *
     * @return the record, or empty if the key is absent
     */
    Optional<KVRecord<K, V>> get(K key);

    /**
     * Lists all key-value pairs under the given prefix.
     *
     * <p>Keys that do not match the codec's key format are silently skipped.
     * Only matching keys trigger value deserialization.
     */
    default List<KVRecord<K, V>> listWithPrefix(String prefix) {
        return listWithPrefixWithRevision(prefix).records();
    }

    /**
     * Lists all decoded keys under the given prefix (values are not fetched).
     */
    List<K> listKeys(String prefix);

    /**
     * Prefix GET that also returns the header revision of this read.
     *
     * <p>Use the returned revision as the gate baseline when reconciling a projection:
     * only drop projection rows whose {@code etcd_revision} is older than this read.
     */
    PrefixScan<K, V> listWithPrefixWithRevision(String prefix);

    /**
     * Counts keys under the given prefix (only the count is fetched, not keys or values).
     *
     * @param prefix the prefix to count under
     * @return number of keys matching the prefix
     */
    long countWithPrefix(String prefix);

    /**
     * Core single put: writes one key unconditionally, using {@code opt} as its lease/option.
     *
     * @param opt   put option (lease or default)
     * @param key   key to write
     * @param value value to write
     * @return the new modRevision
     */
    long put(PutOption opt, K key, V value);

    /**
     * Unconditional put &mdash; no version check. Useful for initial writes.
     *
     * @return the new modRevision
     */
    default long put(K key, V value) {
        return put(PutOption.DEFAULT, key, value);
    }

    /**
     * Unconditional put, bound to the given lease.
     *
     * @return the new modRevision
     */
    default long putWithLease(K key, V value, long leaseId) {
        return put(lease(leaseId), key, value);
    }

    /**
     * Core batch put: applies all puts and side-puts in one transaction, using {@code opt}
     * as the lease/option for the typed puts. Empty inputs yield {@link OptionalLong#empty()}.
     *
     * @param opt      put option (lease or default)
     * @param puts     typed puts to apply
     * @param sidePuts additional cross-type writes (varargs)
     * @return the new revision, or empty if any condition conflicts
     */
    OptionalLong put(PutOption opt, List<Put<K, V>> puts, SidePut<?, ?>... sidePuts);

    /**
     * Atomically applies all puts (and optional side-puts) in one transaction.
     *
     * @return the new revision, or empty if any conditional put conflicts
     */
    default OptionalLong putBatch(List<Put<K, V>> entries, SidePut<?, ?>... sidePuts) {
        return put(PutOption.DEFAULT, entries, sidePuts);
    }

    /**
     * Atomically applies all puts (and optional side-puts) in one transaction, bound to the given lease.
     *
     * @return the new revision, or empty if any conditional put conflicts
     */
    default OptionalLong putBatchWithLease(
            List<Put<K, V>> entries, long leaseId, SidePut<?, ?>... sidePuts) {
        return put(lease(leaseId), entries, sidePuts);
    }

    /**
     * Compare-and-swap: writes {@code value} only if the key's current {@code modRevision}
     * equals {@code revision}.
     *
     * @return the new revision on success, {@link OptionalLong#empty()} on conflict
     */
    default OptionalLong cas(K key, V value, long revision) {
        return put(PutOption.DEFAULT, List.of(Put.ofCas(key, value, revision)));
    }

    /**
     * CAS with atomic side-puts. Writes the main key + all {@link SidePut side-puts}
     * in a single transaction, only if the main key's {@code modRevision} matches.
     *
     * @param key      main key
     * @param value    main value
     * @param revision expected modRevision
     * @param sidePuts additional cross-type writes (varargs)
     * @return the new revision on success, {@link OptionalLong#empty()} on conflict
     */
    default OptionalLong cas(K key, V value, long revision, SidePut<?, ?>... sidePuts) {
        return put(PutOption.DEFAULT, List.of(Put.ofCas(key, value, revision)), sidePuts);
    }

    /**
     * Batch CAS: checks the expected revision for every entry, then atomically
     * writes all of them.
     *
     * @param entries list of (key, value, expectedRevision) tuples
     * @return the new revision on success, {@link OptionalLong#empty()} if any check fails
     */
    default <E extends KVRecord<K, V>> OptionalLong casBatch(
            List<E> entries, SidePut<?, ?>... sidePuts) {
        return put(PutOption.DEFAULT, entries.stream().map(Put::ofCas).toList(), sidePuts);
    }

    /**
     * Atomically writes {@code value} only if the key does not yet exist (version == 0).
     *
     * @return the new revision, or empty if the key already exists
     */
    default OptionalLong putIfAbsent(K key, V value, SidePut<?, ?>... sidePuts) {
        return put(PutOption.DEFAULT, List.of(Put.ofIfAbsent(key, value)), sidePuts);
    }

    /**
     * Atomically writes {@code value} only if the key does not yet exist, bound to the given lease.
     *
     * @return the new revision, or empty if the key already exists
     */
    default OptionalLong putIfAbsentWithLease(
            K key, V value, long leaseId, SidePut<?, ?>... sidePuts) {
        return put(lease(leaseId), List.of(Put.ofIfAbsent(key, value)), sidePuts);
    }

    /**
     * Deletes a single key.
     *
     * @return the number of keys removed (0 or 1)
     */
    long delete(K key);

    /**
     * Deletes all keys under the given prefix.
     *
     * @return number of deleted keys
     */
    long deleteWithPrefix(String prefix);

    /**
     * Watches a single key, delivering decoded typed events (with prevKV) to the observer.
     */
    Watch.Watcher watch(K key, TypedWatchObserver<K, V> observer);

    /**
     * Watches every key under the prefix, delivering decoded typed events (with prevKV) to the observer.
     */
    Watch.Watcher watchPrefix(String prefix, TypedWatchObserver<K, V> observer);

    /**
     * Raw jetcd KV client, for operations outside this typed contract.
     */
    KV kv();

    /**
     * Raw jetcd Watch client, for operations outside this typed contract.
     */
    Watch watch();

    /**
     * Codec bound to this accessor; used by {@link SidePut} convenience factories.
     */
    KVCodec<K, V> codec();

    private static PutOption lease(long leaseId) {
        return PutOption.builder().withLeaseId(leaseId).build();
    }

    /**
     * Snapshot of a prefix scan: decoded records plus the header revision of the read.
     *
     * @param revision header revision of the GET, used as the reconcile gate baseline
     * @param records  all decoded KV records under the prefix
     */
    record PrefixScan<K, V>(long revision, List<KVRecord<K, V>> records) {
    }
}

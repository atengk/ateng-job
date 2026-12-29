package io.github.atengk.job.server.worker;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 轻量有界 TTL 内存缓存（全程 {@link ReentrantLock}，零 {@code synchronized}，虚拟线程友好），
 * 供机器鉴权 Nonce 防重放与幂等键短期去重共用，防止缓存无界膨胀。
 *
 * @param <K> 键类型
 * @param <V> 值类型
 * @author Ateng
 * @since 2026-12-29
 */
final class BoundedTtlCache<K, V> {

    private final int maxEntries;
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<K, Entry<V>> entries = new LinkedHashMap<>();

    BoundedTtlCache(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries 必须 > 0");
        }
        this.maxEntries = maxEntries;
    }

    /**
     * 读取尚未过期的缓存值；若已过期返回 {@code null}。
     */
    V getIfValid(K key, long nowMs) {
        Objects.requireNonNull(key, "key 不能为空");
        lock.lock();
        try {
            Entry<V> entry = entries.get(key);
            if (entry == null) {
                return null;
            }
            if (entry.expireAtMs <= nowMs) {
                entries.remove(key);
                return null;
            }
            return entry.value;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 仅在键不存在或已过期时写入；若仍存在未过期条目返回 {@code false}。
     */
    boolean putIfAbsentOrExpired(K key, V value, long nowMs, long expireAtMs) {
        Objects.requireNonNull(key, "key 不能为空");
        lock.lock();
        try {
            Entry<V> existing = entries.get(key);
            if (existing != null && existing.expireAtMs > nowMs) {
                return false;
            }
            ensureCapacityLocked(nowMs);
            entries.put(key, new Entry<>(value, expireAtMs));
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 写入或覆盖指定键并执行有界淘汰。
     */
    void put(K key, V value, long nowMs, long expireAtMs) {
        Objects.requireNonNull(key, "key 不能为空");
        lock.lock();
        try {
            ensureCapacityLocked(nowMs);
            entries.put(key, new Entry<>(value, expireAtMs));
        } finally {
            lock.unlock();
        }
    }

    private void ensureCapacityLocked(long nowMs) {
        if (entries.size() < maxEntries) {
            return;
        }
        Iterator<Map.Entry<K, Entry<V>>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().expireAtMs <= nowMs) {
                it.remove();
            }
        }
        while (entries.size() >= maxEntries) {
            Iterator<Map.Entry<K, Entry<V>>> oldest = entries.entrySet().iterator();
            if (!oldest.hasNext()) {
                break;
            }
            oldest.next();
            oldest.remove();
        }
    }

    private record Entry<V>(V value, long expireAtMs) {
    }
}

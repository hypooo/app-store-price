package com.hypo.appstoreprice.common;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 支持 Stale-While-Revalidate（软过期即返旧值 + 后台刷新）的内存缓存。
 * <ul>
 *     <li>新鲜期内直接命中；</li>
 *     <li>超过软过期但未达硬过期时，返回旧值并标记需要后台刷新；</li>
 *     <li>超过硬过期后视为未命中并移除；</li>
 *     <li>支持后台刷新失败短冷却、定时过期清理与容量上限（近似 LRU 淘汰）。</li>
 * </ul>
 *
 * @param <K> 缓存键类型
 * @param <V> 缓存值类型
 */
public class StaleWhileRevalidateCache<K, V> {

    private final long defaultFreshTtlNanos;
    private final long defaultHardTtlNanos;
    private final int maxEntries;
    private final LongSupplier nanoTimeSupplier;
    private final ConcurrentHashMap<K, CacheEntry<V>> store = new ConcurrentHashMap<>();
    private final AtomicBoolean evicting = new AtomicBoolean(false);

    private ScheduledExecutorService pruneScheduler;
    private ScheduledFuture<?> pruneFuture;

    public StaleWhileRevalidateCache(Duration defaultFreshTtl, Duration defaultHardTtl, int maxEntries) {
        this(defaultFreshTtl, defaultHardTtl, maxEntries, System::nanoTime);
    }

    public StaleWhileRevalidateCache(
        Duration defaultFreshTtl,
        Duration defaultHardTtl,
        int maxEntries,
        LongSupplier nanoTimeSupplier
    ) {
        Objects.requireNonNull(defaultFreshTtl, "defaultFreshTtl must not be null");
        Objects.requireNonNull(defaultHardTtl, "defaultHardTtl must not be null");
        Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier must not be null");
        if (defaultFreshTtl.isNegative() || defaultFreshTtl.isZero()) {
            throw new IllegalArgumentException("defaultFreshTtl must be positive");
        }
        if (defaultHardTtl.compareTo(defaultFreshTtl) < 0) {
            throw new IllegalArgumentException("defaultHardTtl must be >= defaultFreshTtl");
        }
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.defaultFreshTtlNanos = defaultFreshTtl.toNanos();
        this.defaultHardTtlNanos = defaultHardTtl.toNanos();
        this.maxEntries = maxEntries;
        this.nanoTimeSupplier = nanoTimeSupplier;
    }

    /**
     * 查询缓存结果。
     *
     * @param value           缓存值，未命中时为 null
     * @param stale           是否已超过软过期时间
     * @param refreshEligible 是否已软过期且不在刷新失败冷却期内
     */
    public record LookupResult<V>(V value, boolean stale, boolean refreshEligible) {

        private static final LookupResult<?> MISS = new LookupResult<>(null, false, false);

        @SuppressWarnings("unchecked")
        public static <V> LookupResult<V> miss() {
            return (LookupResult<V>) MISS;
        }

        public boolean isHit() {
            return value != null;
        }
    }

    private static final class CacheEntry<V> {

        private final V value;
        private final long freshUntilNanos;
        private final long hardExpireAtNanos;
        private volatile long lastAccessNanos;
        private final AtomicLong nextRefreshAllowedNanos;

        private CacheEntry(V value, long nowNanos, long freshTtlNanos, long hardTtlNanos) {
            this.value = value;
            this.freshUntilNanos = nowNanos + freshTtlNanos;
            this.hardExpireAtNanos = nowNanos + hardTtlNanos;
            this.lastAccessNanos = nowNanos;
            this.nextRefreshAllowedNanos = new AtomicLong(this.freshUntilNanos);
        }
    }

    private record EvictionCandidate<K, V>(K key, CacheEntry<V> entry, long idleNanos) {
    }

    /**
     * 读取缓存条目；若已超过硬过期时间则移除并返回未命中。
     */
    public LookupResult<V> get(K key) {
        Objects.requireNonNull(key, "key must not be null");
        CacheEntry<V> entry = store.get(key);
        if (entry == null) {
            return LookupResult.miss();
        }
        long now = nanoTimeSupplier.getAsLong();
        if (isReached(now, entry.hardExpireAtNanos)) {
            store.remove(key, entry);
            return LookupResult.miss();
        }
        entry.lastAccessNanos = now;
        boolean stale = isReached(now, entry.freshUntilNanos);
        boolean refreshEligible = stale && isReached(now, entry.nextRefreshAllowedNanos.get());
        return new LookupResult<>(entry.value, stale, refreshEligible);
    }

    /**
     * 使用默认软/硬过期时长写入缓存。
     */
    public void put(K key, V value) {
        putNanos(key, value, defaultFreshTtlNanos, defaultHardTtlNanos);
    }

    /**
     * 使用自定义软/硬过期时长写入缓存。
     */
    public void put(K key, V value, Duration freshTtl, Duration hardTtl) {
        Objects.requireNonNull(freshTtl, "freshTtl must not be null");
        Objects.requireNonNull(hardTtl, "hardTtl must not be null");
        if (freshTtl.isNegative() || freshTtl.isZero()) {
            throw new IllegalArgumentException("freshTtl must be positive");
        }
        if (hardTtl.compareTo(freshTtl) < 0) {
            throw new IllegalArgumentException("hardTtl must be >= freshTtl");
        }
        putNanos(key, value, freshTtl.toNanos(), hardTtl.toNanos());
    }

    private void putNanos(K key, V value, long freshTtlNanos, long hardTtlNanos) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(value, "value must not be null");
        long now = nanoTimeSupplier.getAsLong();
        store.put(key, new CacheEntry<>(value, now, freshTtlNanos, hardTtlNanos));
        if (store.size() > maxEntries) {
            evictIfNeeded(now);
        }
    }

    /**
     * 后台刷新失败时为仍处于软过期状态的条目设置冷却时间，保留旧值并避免短时间内反复触发失败刷新。
     */
    public void markRefreshFailed(K key, Duration cooldown) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(cooldown, "cooldown must not be null");
        if (cooldown.isNegative() || cooldown.isZero()) {
            return;
        }
        CacheEntry<V> entry = store.get(key);
        if (entry == null) {
            return;
        }
        long now = nanoTimeSupplier.getAsLong();
        if (isReached(now, entry.hardExpireAtNanos) || !isReached(now, entry.freshUntilNanos)) {
            return;
        }
        long nextAllowed = now + cooldown.toNanos();
        entry.nextRefreshAllowedNanos.accumulateAndGet(nextAllowed, (prev, next) -> next - prev > 0 ? next : prev);
    }

    /**
     * 开启定时清理硬过期条目及超容条目。
     */
    public synchronized void schedulePrune(Duration interval, String threadName) {
        Objects.requireNonNull(interval, "interval must not be null");
        if (interval.isNegative() || interval.isZero()) {
            throw new IllegalArgumentException("interval must be positive");
        }
        cancelPruneSchedule();
        pruneScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, threadName);
            thread.setDaemon(true);
            return thread;
        });
        long intervalMs = Math.max(1L, interval.toMillis());
        pruneFuture = pruneScheduler.scheduleWithFixedDelay(this::prune, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    /**
     * 停止定时清理调度。
     */
    public synchronized void cancelPruneSchedule() {
        if (pruneFuture != null) {
            pruneFuture.cancel(false);
            pruneFuture = null;
        }
        if (pruneScheduler != null) {
            pruneScheduler.shutdownNow();
            pruneScheduler = null;
        }
    }

    /**
     * 主动清理硬过期条目，并在超出容量上限时按最近最少访问淘汰。
     */
    public void prune() {
        long now = nanoTimeSupplier.getAsLong();
        removeHardExpired(now);
        if (store.size() > maxEntries) {
            evictIfNeeded(now);
        }
    }

    public int size() {
        return store.size();
    }

    private void removeHardExpired(long now) {
        for (Map.Entry<K, CacheEntry<V>> entry : store.entrySet()) {
            CacheEntry<V> value = entry.getValue();
            if (isReached(now, value.hardExpireAtNanos)) {
                store.remove(entry.getKey(), value);
            }
        }
    }

    private void evictIfNeeded(long now) {
        if (!evicting.compareAndSet(false, true)) {
            return;
        }
        try {
            removeHardExpired(now);
            int currentSize = store.size();
            if (currentSize <= maxEntries) {
                return;
            }
            int targetSize = maxEntries >= 10 ? Math.max(1, (int) (maxEntries * 0.9)) : maxEntries;
            int toRemove = currentSize - targetSize;
            List<EvictionCandidate<K, V>> candidates = new ArrayList<>(currentSize);
            for (Map.Entry<K, CacheEntry<V>> entry : store.entrySet()) {
                CacheEntry<V> cacheEntry = entry.getValue();
                candidates.add(new EvictionCandidate<>(entry.getKey(), cacheEntry, now - cacheEntry.lastAccessNanos));
            }
            candidates.sort(Comparator.comparingLong(EvictionCandidate<K, V>::idleNanos).reversed());
            int removed = 0;
            for (EvictionCandidate<K, V> candidate : candidates) {
                if (removed >= toRemove) {
                    break;
                }
                if (store.remove(candidate.key(), candidate.entry())) {
                    removed++;
                }
            }
        } finally {
            evicting.set(false);
        }
    }

    private static boolean isReached(long nowNanos, long targetNanos) {
        return nowNanos - targetNanos >= 0L;
    }

}

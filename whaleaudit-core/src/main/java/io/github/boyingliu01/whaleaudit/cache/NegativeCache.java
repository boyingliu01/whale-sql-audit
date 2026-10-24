package io.github.boyingliu01.whaleaudit.cache;

import io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprints;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 负缓存：解析失败 SQL 的"解析失败"结论缓存，避免同语法反复解析 + 刷日志。
 *
 * <p>键 = 原始 SQL 的 SHA-256（64 hex）；value 带过期时间戳，命中时惰性校验过期。
 * maxEntries 默认 1000，同一 LRU 淘汰策略。</p>
 */
public final class NegativeCache {

    /** LRU 缓存的初始容量：写出常量而非字面量 16，表明这是有意的容量选择而非随手抄的默认值。 */
    private static final int INITIAL_CAPACITY = 16;

    /** 负载因子：0.75 是 JDK 默认值，显式写出便于与容量一起审视。 */
    private static final float LOAD_FACTOR = 0.75f;

    public static final int DEFAULT_MAX_ENTRIES = 1000;
    public static final long DEFAULT_TTL_MILLIS = 300_000L;

    private final long ttlMillis;
    private final Map<String, Long> map;

    private long hits;
    private long misses;
    private long puts;
    private long evictions;

    public NegativeCache(int maxEntries, long ttlMillis) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries 必须为正整数: " + maxEntries);
        }
        if (ttlMillis <= 0) {
            throw new IllegalArgumentException("ttlMillis 必须为正数: " + ttlMillis);
        }
        this.ttlMillis = ttlMillis;
        this.map = new LinkedHashMap<String, Long>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                boolean evict = NegativeCache.this.size() > maxEntries;
                if (evict) {
                    evictions++;
                }
                return evict;
            }
        };
    }

    public NegativeCache(long ttlMillis) {
        this(DEFAULT_MAX_ENTRIES, ttlMillis);
    }

    public static NegativeCache defaultCache() {
        return new NegativeCache(DEFAULT_MAX_ENTRIES, DEFAULT_TTL_MILLIS);
    }

    /** 负缓存键：SHA-256(原始 SQL) 64 hex */
    public static String keyOf(String sql) {
        return SqlFingerprints.sha256Hex(sql);
    }

    /** 命中返回 true；未命中或已惰性过期返回 false */
    public synchronized boolean get(String key) {
        Long expireAt = map.get(key);
        if (expireAt == null) {
            misses++;
            return false;
        }
        if (System.currentTimeMillis() > expireAt) {
            // 惰性过期：移除并计 miss
            map.remove(key);
            misses++;
            return false;
        }
        hits++;
        return true;
    }

    public synchronized void put(String key) {
        map.put(key, System.currentTimeMillis() + ttlMillis);
        puts++;
    }

    public synchronized void clear() {
        map.clear();
    }

    public synchronized int size() {
        return map.size();
    }

    public synchronized long getHits() {
        return hits;
    }

    public synchronized long getMisses() {
        return misses;
    }

    public synchronized long getPuts() {
        return puts;
    }

    public synchronized long getEvictions() {
        return evictions;
    }
}

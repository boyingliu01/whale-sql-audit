package io.github.boyingliu01.whaleaudit.cache;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模板缓存（正缓存）：缓存键 = dbType + druid 版本 + 配置版本 + 参数化指纹字符串；
 * 条目 value = 结论 List&lt;Violation&gt;。
 *
 * <p>实现：LinkedHashMap(accessOrder=true) + synchronized + removeEldestEntry LRU 淘汰，
 * maxEntries 可配；命中/写入/淘汰 long 计数器。
 * 规则集热加载 / dbType 变更时（configVersion 变化 → 键变化）整体失效。</p>
 */
public final class TemplateCache {

    private final int maxEntries;
    private final Map<String, List<Violation>> map;

    private long hits;
    private long misses;
    private long puts;
    private long evictions;

    public TemplateCache(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries 必须为正整数: " + maxEntries);
        }
        this.maxEntries = maxEntries;
        this.map = new LinkedHashMap<String, List<Violation>>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, List<Violation>> eldest) {
                boolean evict = TemplateCache.this.size() > maxEntries;
                if (evict) {
                    evictions++;
                }
                return evict;
            }
        };
    }

    /** 缓存键 = dbType | druid 版本 | 配置版本 | 参数化指纹 */
    public static String buildKey(DbType dbType, String druidVersion, long configVersion, String fingerprint) {
        return dbType.name() + '|' + druidVersion + '|' + configVersion + '|' + fingerprint;
    }

    public synchronized List<Violation> get(String key) {
        List<Violation> v = map.get(key);
        if (v == null) {
            misses++;
            return null;
        }
        hits++;
        return v;
    }

    public synchronized void put(String key, List<Violation> conclusion) {
        List<Violation> value = conclusion == null
                ? Collections.<Violation>emptyList()
                : Collections.unmodifiableList(new ArrayList<Violation>(conclusion));
        map.put(key, value);
        puts++;
    }

    public synchronized void clear() {
        map.clear();
    }

    public synchronized int size() {
        return map.size();
    }

    public int getMaxEntries() {
        return maxEntries;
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

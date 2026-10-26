package io.github.boyingliu01.whaleaudit.attribution;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.cache.LruCache;

/**
 * 归因缓存：把 {@code (dbType, configVersion, fingerprint)} 映射到
 * 该模板由哪个业务方法发出。
 *
 * <p>存在的理由是开销：抓一次调用栈实测约 4.4 微秒，而同一模板几乎总由同一方法发出，
 * 所以「每个模板抓一次」就够。容量与 LRU 淘汰由 {@link LruCache} 提供 ——
 * 这正是抽取泛型骨架的目的：除 {@code TemplateCache} 之外，
 * 归因缓存也需要「有界 + LRU + 计数」，且不该再手写一遍。
 *
 * <p><b>键为什么不含执行路径</b>：同一模板无论是从 {@code prepareStatement} 还是
 * {@code execute} 发出，它背后的业务方法都是同一个。把路径放进键只会让条目翻倍而毫无收益。
 *
 * <p><b>键为什么含 configVersion</b>：与 {@code TemplateCache.buildKey} 同一条纪律 ——
 * 配置变更（含方言、指纹算法）后旧结论可能对应不同语义，让键自然失效比显式清缓存更不容易漏。
 */
public final class AttributionCache extends LruCache<Attribution> {

    /**
     * @param maxEntries 容量上限
     * @throws IllegalArgumentException 当 {@code maxEntries <= 0}
     */
    public AttributionCache(int maxEntries) {
        super(maxEntries);
    }

    /**
     * 键 = dbType | configVersion | fingerprint
     *
     * @param dbType        数据库类型
     * @param configVersion 配置版本
     * @param fingerprint   参数化 SQL 指纹
     */
    public static String buildKey(DbType dbType, long configVersion, String fingerprint) {
        return dbType.name() + '|' + configVersion + '|' + fingerprint;
    }
}

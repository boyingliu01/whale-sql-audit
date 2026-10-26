package io.github.boyingliu01.whaleaudit.cache;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.Violation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 模板缓存（正缓存）：缓存键 = dbType + druid 版本 + 配置版本 + 参数化指纹字符串；
 * 条目 value = 结论 List&lt;Violation&gt;。
 *
 * <p>实现：LRU 骨架（容量上限、淘汰、命中/写入/淘汰计数）由 {@link LruCache} 提供，
 * 本类只负责两件模板缓存特有的事：
 * <ol>
 *   <li><b>键构造</b>（{@link #buildKey}）——dbType/druid 版本/configVersion 参与键，
 *       任一变化即整体失效（规则热加载 / dbType 变更）；</li>
 *   <li><b>值归一化</b>——写入时把结论包装成不可变列表，{@code null} 归一为空列表，
 *       保证调用方拿到的永远是「不可变的非 null 列表」，避免共享可变集合被下游改坏。</li>
 * </ol>
 *
 * <p><b>2026-10-26 重构说明</b>：本类由「自带 LinkedHashMap + synchronized 的独立实现」
 * 改为 {@code extends LruCache<List<Violation>>}，目的是让 SQL 归因缓存复用同一 LRU 骨架，
 * 避免手写第二份有界 LRU（并发正确性难保证）。<b>行为、公开签名、锁语义均未改变</b>，
 * 既有 {@code TemplateCacheTest} 一行未改仍全绿，是本次重构行为不变的证据。
 */
public final class TemplateCache extends LruCache<List<Violation>> {

    /**
     * @param maxEntries 容量上限
     * @throws IllegalArgumentException 当 {@code maxEntries <= 0}
     */
    public TemplateCache(int maxEntries) {
        super(maxEntries);
    }

    /** 缓存键 = dbType | druid 版本 | 配置版本 | 参数化指纹 */
    public static String buildKey(DbType dbType, String druidVersion, long configVersion, String fingerprint) {
        return dbType.name() + '|' + druidVersion + '|' + configVersion + '|' + fingerprint;
    }

    /**
     * 写入结论。{@code null} 归一为空列表，其余包装为不可变副本。
     *
     * <p>重写而非在调用方归一：这样「存进去的必然不可变」是本类型的不变量，
     * 任何调用方都无法绕过。
     */
    @Override
    public synchronized void put(String key, List<Violation> conclusion) {
        List<Violation> value = conclusion == null
                ? Collections.<Violation>emptyList()
                : Collections.unmodifiableList(new ArrayList<Violation>(conclusion));
        super.put(key, value);
    }
}

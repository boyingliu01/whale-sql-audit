package io.github.boyingliu01.whaleaudit.attribution;

import com.alibaba.druid.DbType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link AttributionCache} 测试。
 *
 * <p>LRU 骨架与计数语义由 {@code LruCacheTest} 覆盖，这里只测归因缓存特有的部分：
 * 键构造（含 configVersion）与容量校验。
 */
class AttributionCacheTest {

    @Test
    void buildKeyIncludesAllParts() {
        String key = AttributionCache.buildKey(DbType.mysql, 7L, "fp-1");

        assertThat(key).isEqualTo("mysql|7|fp-1");
    }

    @Test
    void buildKeyDiffersByDbType() {
        assertThat(AttributionCache.buildKey(DbType.mysql, 1L, "fp"))
                .isNotEqualTo(AttributionCache.buildKey(DbType.oracle, 1L, "fp"));
    }

    @Test
    void buildKeyDiffersByConfigVersion() {
        assertThat(AttributionCache.buildKey(DbType.mysql, 1L, "fp"))
                .isNotEqualTo(AttributionCache.buildKey(DbType.mysql, 2L, "fp"));
    }

    @Test
    void buildKeyDiffersByFingerprint() {
        assertThat(AttributionCache.buildKey(DbType.mysql, 1L, "fp-a"))
                .isNotEqualTo(AttributionCache.buildKey(DbType.mysql, 1L, "fp-b"));
    }

    @Test
    void storesAndRetrievesAttribution() {
        AttributionCache cache = new AttributionCache(10);
        Attribution a = Attribution.of("com.x.OrderDao", "findByUser");

        cache.put(AttributionCache.buildKey(DbType.mysql, 1L, "fp"), a);

        assertThat(cache.get(AttributionCache.buildKey(DbType.mysql, 1L, "fp"))).isEqualTo(a);
    }

    @Test
    void evictsByLruWhenOverCapacity() {
        AttributionCache cache = new AttributionCache(2);
        cache.put(AttributionCache.buildKey(DbType.mysql, 1L, "a"), Attribution.of("c.A", "m"));
        cache.put(AttributionCache.buildKey(DbType.mysql, 1L, "b"), Attribution.of("c.B", "m"));
        // 访问 a，使 b 成为最久未访问
        cache.get(AttributionCache.buildKey(DbType.mysql, 1L, "a"));

        cache.put(AttributionCache.buildKey(DbType.mysql, 1L, "c"), Attribution.of("c.C", "m"));

        assertThat(cache.get(AttributionCache.buildKey(DbType.mysql, 1L, "a"))).isNotNull();
        assertThat(cache.get(AttributionCache.buildKey(DbType.mysql, 1L, "b"))).isNull();
        assertThat(cache.getEvictions()).isEqualTo(1L);
    }

    @Test
    void rejectsZeroCapacity() {
        assertThatThrownBy(() -> new AttributionCache(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxEntries");
    }
}

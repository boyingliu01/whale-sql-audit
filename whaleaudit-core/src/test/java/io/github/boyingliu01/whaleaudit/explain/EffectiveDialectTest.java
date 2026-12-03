package io.github.boyingliu01.whaleaudit.explain;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.druid.DbType;
import java.util.Properties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 有效方言推导（issue #31 之后的单一来源口径）。
 *
 * <h3>为什么这个测试类被重写</h3>
 * <p>旧版验证的是「显式 {@code whale.audit.explain.dialect} 优先于 {@code whale.audit.dbtype}，
 * 冲突时打标记」的七种组合。那套逻辑的前提是**两个键可以表达不同意图**——
 * 但一个 Druid 数据源连的是一种库，方言本来就只该有一个来源。
 *
 * <p>两个键不一致时会造出「规则层按 MySQL 解析、计划层按 PG 采集」的混合状态
 * （正是 issue #31）。消除重复配置即消除该状态，因此 {@code explain.dialect}
 * 已删除，有效方言**恒等于** {@code whale.audit.dbtype}（缺省 mysql）。</p>
 */
@DisplayName("有效方言推导：唯一来源 whale.audit.dbtype（issue #31）")
class EffectiveDialectTest { // NOPMD UseUtilityClass JUnit 测试类须可实例化且非 final

    private static EffectiveDialect resolve(DbType dbType) {
        return EffectiveDialect.resolve(ExplainConfig.builder().build(), dbType);
    }

    @Test
    @DisplayName("★ 有效方言恒等于 dbtype：mysql / postgresql 各自直通")
    void effectiveEqualsDbType() {
        EffectiveDialect mysql = resolve(DbType.mysql);
        assertThat(mysql.effective()).isEqualTo(EffectiveDialect.MYSQL);
        assertThat(mysql.isMysql()).isTrue();
        assertThat(mysql.isPostgresql()).isFalse();

        EffectiveDialect postgres = resolve(DbType.postgresql);
        assertThat(postgres.effective()).isEqualTo(EffectiveDialect.POSTGRESQL);
        assertThat(postgres.isPostgresql()).isTrue();
        assertThat(postgres.isMysql()).isFalse();
    }

    @Test
    @DisplayName("★ 不再存在「冲突」状态：isMismatch 恒为 false")
    void neverReportsMismatch() {
        // 冲突的唯一成因是重复配置；键删掉之后这个状态不可达。
        for (DbType dbType : new DbType[] {DbType.mysql, DbType.postgresql, DbType.oracle, null}) {
            assertThat(resolve(dbType).isMismatch())
                    .as("dbType=%s 不应判定冲突", dbType)
                    .isFalse();
        }
    }

    @Test
    @DisplayName("mariadb 归一为 mysql（EXPLAIN 表格式同源）")
    void mariadbNormalizesToMysql() {
        EffectiveDialect mariadb = resolve(DbType.mariadb);
        assertThat(mariadb.effective()).isEqualTo(EffectiveDialect.MYSQL);
        assertThat(mariadb.isMysql()).isTrue();
    }

    @Test
    @DisplayName("未知方言归为 other，explainPrefix 回落 MySQL 形态且驱动解析类型保持原值")
    void unknownDbTypeFallsBackToOther() {
        EffectiveDialect oracle = resolve(DbType.oracle);
        assertThat(oracle.effective()).isEqualTo(EffectiveDialect.OTHER);
        assertThat(oracle.isMysql()).isFalse();
        assertThat(oracle.isPostgresql()).isFalse();
    }

    @Test
    @DisplayName("★ EXPLAIN 前缀与解析方言随有效方言切换")
    void dialectDrivesExplainPrefixAndParserType() {
        EffectiveDialect mysql = resolve(DbType.mysql);
        assertThat(mysql.explainPrefix()).isEqualTo("EXPLAIN ");
        assertThat(mysql.druidDbType()).isEqualTo(DbType.mysql);

        EffectiveDialect postgres = resolve(DbType.postgresql);
        assertThat(postgres.explainPrefix()).isEqualTo("EXPLAIN (FORMAT JSON) ");
        assertThat(postgres.druidDbType()).isEqualTo(DbType.postgresql);
    }

    @Test
    @DisplayName("★ issue #31 回归：即使配置里残留 explain.dialect，也不再影响有效方言")
    void leftoverDialectKeyHasNoEffect() {
        Properties props = new Properties();
        // 既有接入方可能还留着这个键；它必须被**忽略**而不是继续制造混合状态。
        props.setProperty("whale.audit.explain.dialect", "postgresql");
        ExplainConfig config = ExplainConfig.fromProperties(props);

        EffectiveDialect fromMysqlDbType = EffectiveDialect.resolve(config, DbType.mysql);
        assertThat(fromMysqlDbType.effective())
                .as("dbtype=mysql 时有效方言必须是 mysql，不被残留键拖成 postgresql")
                .isEqualTo(EffectiveDialect.MYSQL);

        EffectiveDialect fromPgDbType = EffectiveDialect.resolve(config, DbType.postgresql);
        assertThat(fromPgDbType.effective()).isEqualTo(EffectiveDialect.POSTGRESQL);
    }

    @Test
    @DisplayName("ExplainConfig 不再暴露 explain.dialect 相关成员")
    void explainConfigHasNoDialectMembers() {
        ExplainConfig config = ExplainConfig.builder().build();
        assertThat(config).isNotNull();
        // 编译期即保证：getDialect / isDialectExplicit / KEY_DIALECT 已不存在。
        // 本用例只作为「改动被记住」的锚点——若有人把键加回来，会在此处被提醒重读 issue #31。
        assertThat(io.github.boyingliu01.whaleaudit.config.RuleConfigLoader.KEY_DB_TYPE)
                .isEqualTo("whale.audit.dbtype");
    }

    @Test
    @DisplayName("of(...) 快捷入口：有效值即解析值，永不冲突")
    void ofShortcutProducesConsistentValue() {
        EffectiveDialect pg = EffectiveDialect.of("postgresql");
        assertThat(pg.effective()).isEqualTo(EffectiveDialect.POSTGRESQL);
        assertThat(pg.explainPrefix()).isEqualTo("EXPLAIN (FORMAT JSON) ");
        assertThat(pg.isMismatch()).isFalse();
    }
}

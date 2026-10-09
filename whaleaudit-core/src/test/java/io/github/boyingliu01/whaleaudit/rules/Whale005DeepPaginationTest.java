package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class Whale005DeepPaginationTest extends RuleTestSupport {

    private final Whale005DeepPagination rule = new Whale005DeepPagination();

    private RuleConfig cfgWithThreshold(long maxOffset) {
        Map<String, String> params = new HashMap<String, String>();
        params.put("maxOffset", String.valueOf(maxOffset));
        return warnCfgWithParams("WH005", params);
    }

    // ---------- 值敏感标记 ----------

    @Test
    void cacheableMarkerIsFalse() {
        // 值敏感规则不缓存（缓存层批次 C 据此接入）
        assertThat(Whale005DeepPagination.CACHEABLE).isFalse();
    }

    // ---------- MySQL LIMIT ----------

    @Test
    void mysqlDeepLimitIsViolation() {
        List<Violation> vs = check(rule, "SELECT * FROM t LIMIT 10001, 20", DbType.mysql, warnCfg("WH005"));
        assertThat(vs).hasSize(1);
        assertThat(vs.get(0).getRuleId()).isEqualTo("WH005");
        assertThat(vs.get(0).getViolationDesc()).contains("10001");
    }

    @Test
    void mysqlLimitAtThresholdIsOk() {
        // 阈值语义：offset > 10000 才判，等于不判
        assertThat(check(rule, "SELECT * FROM t LIMIT 10000, 20", DbType.mysql, warnCfg("WH005"))).isEmpty();
    }

    @Test
    void mysqlLimitWithoutOffsetIsOk() {
        assertThat(check(rule, "SELECT * FROM t LIMIT 20", DbType.mysql, warnCfg("WH005"))).isEmpty();
    }

    @Test
    void mysqlLimitPlaceholderOffsetIsNotJudged() {
        // offset 为 ? 占位符：不可判定，跳过
        assertThat(check(rule, "SELECT * FROM t LIMIT ?, 20", DbType.mysql, warnCfg("WH005"))).isEmpty();
    }

    // ---------- PG OFFSET ----------

    @Test
    void pgDeepOffsetIsViolation() {
        assertThat(check(rule, "SELECT * FROM t LIMIT 20 OFFSET 10001", DbType.postgresql, warnCfg("WH005"))).hasSize(1);
    }

    @Test
    void pgPlaceholderOffsetIsNotJudged() {
        assertThat(check(rule, "SELECT * FROM t LIMIT 20 OFFSET ?", DbType.postgresql, warnCfg("WH005"))).isEmpty();
    }

    // ---------- Oracle FETCH FIRST ----------

    @Test
    void oracleFetchFirstDeepIsViolation() {
        assertThat(check(rule, "SELECT * FROM t ORDER BY id FETCH FIRST 10001 ROWS ONLY", DbType.oracle, warnCfg("WH005"))).hasSize(1);
    }

    @Test
    void oracleFetchFirstSmallIsOk() {
        assertThat(check(rule, "SELECT * FROM t ORDER BY id FETCH FIRST 10 ROWS ONLY", DbType.oracle, warnCfg("WH005"))).isEmpty();
    }

    @Test
    void oracleFetchFirstPlaceholderIsNotJudged() {
        assertThat(check(rule, "SELECT * FROM t ORDER BY id FETCH FIRST ? ROWS ONLY", DbType.oracle, warnCfg("WH005"))).isEmpty();
    }

    @Test
    void oracleOffsetRowsFormIsNotJudged() {
        // Oracle 12c OFFSET n ROWS 归入未识别不判（S4 备注口径）
        assertThat(check(rule, "SELECT * FROM t ORDER BY id OFFSET 20000 ROWS FETCH NEXT 10 ROWS ONLY", DbType.oracle, warnCfg("WH005"))).isEmpty();
    }

    // ---------- Oracle ROWNUM 三层包裹 ----------

    @Test
    void oracleRownumThreeLayerDeepIsViolation() {
        String sql = "SELECT * FROM (SELECT tmp.*, ROWNUM rn FROM (SELECT id, name FROM t ORDER BY id) tmp"
                + " WHERE ROWNUM <= 10020) WHERE rn > 10001";
        assertThat(check(rule, sql, DbType.oracle, warnCfg("WH005"))).hasSize(1);
    }

    @Test
    void oracleRownumThreeLayerShallowIsOk() {
        String sql = "SELECT * FROM (SELECT tmp.*, ROWNUM rn FROM (SELECT id, name FROM t ORDER BY id) tmp"
                + " WHERE ROWNUM <= 100) WHERE rn > 1";
        assertThat(check(rule, sql, DbType.oracle, warnCfg("WH005"))).isEmpty();
    }

    @Test
    void oracleRownumThreeLayerPlaceholderIsNotJudged() {
        String sql = "SELECT * FROM (SELECT tmp.*, ROWNUM rn FROM (SELECT id, name FROM t ORDER BY id) tmp"
                + " WHERE ROWNUM <= ?) WHERE rn > ?";
        assertThat(check(rule, sql, DbType.oracle, warnCfg("WH005"))).isEmpty();
    }

    @Test
    void oracleRownumUnrelatedShapeIsNotJudged() {
        // 未识别为分页形态的形态一律不判
        assertThat(check(rule, "SELECT * FROM t WHERE rn > 10001", DbType.oracle, warnCfg("WH005"))).isEmpty();
    }

    // ---------- 自定义阈值 ----------

    @Test
    void customThresholdIsHonored() {
        assertThat(check(rule, "SELECT * FROM t LIMIT 101, 5", DbType.mysql, cfgWithThreshold(100))).hasSize(1);
        assertThat(check(rule, "SELECT * FROM t LIMIT 100, 5", DbType.mysql, cfgWithThreshold(100))).isEmpty();
    }

    @Test
    void nonPaginatedSelectIsOk() {
        // 未识别为分页形态的 ORDER BY 不算违规
        assertThat(check(rule, "SELECT * FROM t ORDER BY id", DbType.mysql, warnCfg("WH005"))).isEmpty();
    }
}

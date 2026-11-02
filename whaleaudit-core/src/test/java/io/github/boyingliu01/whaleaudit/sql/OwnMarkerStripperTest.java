package io.github.boyingliu01.whaleaudit.sql;

import com.alibaba.druid.DbType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 自有染色标记剥离：只剥本工具注入的标记，不改写业务 SQL。
 */
class OwnMarkerStripperTest {

    private static final String MARKER = "/* whaleAudit: com.x.OrderDao#findByUser */";

    @Test
    void stripsTailMarker() {
        String sql = "SELECT id FROM t WHERE id = 1" + MARKER;
        assertThat(OwnMarkerStripper.strip(sql)).isEqualTo("SELECT id FROM t WHERE id = 1");
    }

    @Test
    void stripsMarkerBeforeTrailingSemicolon() {
        String sql = "SELECT id FROM t WHERE id = 1 " + MARKER + ";";
        assertThat(OwnMarkerStripper.strip(sql)).isEqualTo("SELECT id FROM t WHERE id = 1 ;");
    }

    @Test
    void stripsMultipleMarkers() {
        String sql = "SELECT " + MARKER + " id FROM t WHERE id = 1 " + MARKER;
        assertThat(OwnMarkerStripper.strip(sql)).isEqualTo("SELECT  id FROM t WHERE id = 1 ");
    }

    @Test
    void keepsMarkerLikeTextInsideStringLiteral() {
        String sql = "SELECT '/* whaleAudit: com.x.OrderDao#findByUser */' FROM t";
        assertThat(OwnMarkerStripper.strip(sql)).isEqualTo(sql);
    }

    @Test
    void keepsMarkerLikeTextInsideQuotedIdentifier() {
        String sql = "SELECT \"/* whaleAudit: com.x.OrderDao#findByUser */\" FROM t";
        assertThat(OwnMarkerStripper.strip(sql)).isEqualTo(sql);
    }

    @Test
    void keepsMarkerLikeTextInsideLineComment() {
        String sql = "SELECT 1 -- /* whaleAudit: com.x.OrderDao#findByUser */\nFROM t";
        assertThat(OwnMarkerStripper.strip(sql)).isEqualTo(sql);
    }

    @Test
    void keepsCommentsThatAreNotOurMarker() {
        String business = "SELECT 1 /* 业务注释 */";
        String samePrefix = "SELECT 1 /* whaleAudit: 这不是类名#方法名 */";
        String trailing = "SELECT 1 /* whaleAudit: com.x.OrderDao#findByUser, extra */";
        assertThat(OwnMarkerStripper.strip(business)).isEqualTo(business);
        assertThat(OwnMarkerStripper.strip(samePrefix)).isEqualTo(samePrefix);
        assertThat(OwnMarkerStripper.strip(trailing)).isEqualTo(trailing);
    }

    @Test
    void keepsUnterminatedComment() {
        String sql = "SELECT 1 /* whaleAudit: com.x.OrderDao#findByUser";
        assertThat(OwnMarkerStripper.strip(sql)).isEqualTo(sql);
    }

    @Test
    void returnsSameInstanceWhenNoMarkerPresent() {
        String sql = "SELECT id FROM t WHERE id = 1";
        assertThat(OwnMarkerStripper.strip(sql)).isSameAs(sql);
    }

    @Test
    void normalizationStripsMarkerForEveryDialect() {
        String marked = "SELECT id FROM t WHERE id = 1 " + MARKER;
        assertThat(SqlParser.normalizeForDialect(marked, DbType.mysql))
                .isEqualTo("SELECT id FROM t WHERE id = 1 ");
        assertThat(SqlParser.normalizeForDialect(marked, DbType.postgresql))
                .isEqualTo("SELECT id FROM t WHERE id = 1 ");
        assertThat(SqlParser.normalizeForDialect(marked, DbType.oracle))
                .isEqualTo("SELECT id FROM t WHERE id = 1 ");
    }
}

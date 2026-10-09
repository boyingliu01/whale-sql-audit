package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLLimit;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOperator;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.statement.SQLSelectItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectQuery;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLSubqueryTableSource;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.api.Violation;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * WH005 深分页（值敏感规则，不参与模板缓存）。
 *
 * <p>{@code cacheable=false} 语义：本规则的判定依赖字面量 offset 数值，
 * 参数化指纹相同的 SQL 可能因字面量不同而结论不同，故标记
 * {@link #CACHEABLE} = false；缓存层（批次 C）据此跳过本规则的模板缓存。</p>
 *
 * <p>判定口径（设计 §4）：
 * <ul>
 *   <li>MySQL/PG：LIMIT 形态且 offset 为<b>字面量</b>且 &gt; 阈值（RuleConfig 参数
 *       {@code maxOffset}，默认 10000）；LIMIT 单参数（无 offset）不判；offset 为
 *       {@code ?} 占位符不判；</li>
 *   <li>Oracle：仅识别两种形态——① {@code FETCH FIRST n ROWS ONLY}（Druid 解析为
 *       limit.offset==null 且 rowCount 为字面量）；② ROWNUM 三层包裹（外层
 *       {@code rn > 字面量}，中层 {@code ROWNUM <= 字面量} 且 select 项 ROWNUM 别名 rn）；
 *       12c {@code OFFSET n ROWS} 形态（limit.offset 非空）归入未识别<b>不判</b>（S4 备注口径）；</li>
 *   <li>未识别为分页形态的 ORDER BY 一律不判；字面量超阈值才违规。</li>
 * </ul></p>
 */
public class Whale005DeepPagination implements WhaleRule {

    public static final String ID = "WH005";

    /** 值敏感规则不缓存标记（缓存层批次 C 接入） */
    public static final boolean CACHEABLE = false;

    /** 默认深分页 offset 阈值 */
    public static final long DEFAULT_MAX_OFFSET = 10000;

    private static final String ROWNUM = "ROWNUM";

    @Override
    public String id() {
        return ID;
    }

    /** 值敏感规则：结论依赖字面量 offset，不参与模板缓存（唯一声明处，经接口暴露） */
    @Override
    public boolean cacheable() {
        return CACHEABLE;
    }

    @Override
    public Set<Class<? extends SQLObject>> nodeTypes() {
        return Collections.<Class<? extends SQLObject>>singleton(SQLSelectStatement.class);
    }

    @Override
    public List<Violation> check(SQLStatement root, DbType dbType, RuleConfig cfg) {
        if (!(root instanceof SQLSelectStatement)) {
            return Collections.emptyList();
        }
        long threshold = cfg.getLongParam("maxOffset", DEFAULT_MAX_OFFSET);
        SQLSelectQuery query = ((SQLSelectStatement) root).getSelect().getQuery();
        if (!(query instanceof SQLSelectQueryBlock)) {
            // UNION 等复合形态未识别为分页形态，不判
            return Collections.emptyList();
        }
        SQLSelectQueryBlock block = (SQLSelectQueryBlock) query;
        Violation v;
        if (dbType == DbType.oracle) {
            v = checkOracle(block, threshold, dbType, cfg.getLevel());
        } else {
            v = checkLimitOffset(block, threshold, dbType, cfg.getLevel());
        }
        return v == null ? Collections.<Violation>emptyList() : Collections.singletonList(v);
    }

    /** MySQL/PG：LIMIT 字面量 offset > 阈值 */
    private Violation checkLimitOffset(SQLSelectQueryBlock block, long threshold, DbType dbType, io.github.boyingliu01.whaleaudit.api.ViolationLevel level) {
        SQLLimit limit = block.getLimit();
        if (limit == null || limit.getOffset() == null) {
            return null; // LIMIT n 单参数 / 无 LIMIT：不判
        }
        Long offset = RuleSupport.literalValue(limit.getOffset());
        if (offset == null) {
            return null; // offset 为 ? 占位符或表达式：不可判定，跳过
        }
        if (offset <= threshold) {
            return null;
        }
        return Violation.builder()
                .ruleId(ID)
                .level(level)
                .dbType(dbType)
                .violationDesc("深分页: LIMIT offset=" + offset + " 超过阈值 " + threshold)
                .build();
    }

    /** Oracle：FETCH FIRST n ROWS ONLY / ROWNUM 三层包裹；OFFSET n ROWS 不判（S4 口径） */
    private Violation checkOracle(SQLSelectQueryBlock block, long threshold, DbType dbType, io.github.boyingliu01.whaleaudit.api.ViolationLevel level) {
        SQLLimit limit = block.getLimit();
        if (limit != null) {
            if (limit.getOffset() != null) {
                // OFFSET n ROWS FETCH NEXT m ROWS ONLY：12c 形态，归入未识别不判
                return null;
            }
            // FETCH FIRST n ROWS ONLY：offset==null 且 rowCount 为字面量
            Long rowCount = RuleSupport.literalValue(limit.getRowCount());
            if (rowCount == null || rowCount <= threshold) {
                return null; // ? 占位符或未超阈值
            }
            return Violation.builder()
                    .ruleId(ID)
                    .level(level)
                    .dbType(dbType)
                    .violationDesc("深分页: FETCH FIRST " + rowCount + " ROWS 超过阈值 " + threshold)
                    .build();
        }
        return checkRownumThreeLayer(block, threshold, dbType, level);
    }

    /**
     * ROWNUM 三层包裹形态：
     * {@code SELECT * FROM (SELECT tmp.*, ROWNUM rn FROM (...) tmp WHERE ROWNUM <= m) WHERE rn > n}
     * offset 取外层 {@code rn > n} 的字面量 n。
     */
    private Violation checkRownumThreeLayer(SQLSelectQueryBlock outer, long threshold, DbType dbType, io.github.boyingliu01.whaleaudit.api.ViolationLevel level) {
        SQLBinaryOpExpr outerWhere = outerRownumWhere(outer);
        if (outerWhere == null) {
            return null;
        }
        String rnAlias = ((SQLIdentifierExpr) outerWhere.getLeft()).getName();
        Long offset = RuleSupport.literalValue(outerWhere.getRight());
        if (offset == null) {
            return null; // rn > ? 占位符：不可判定
        }
        SQLSelectQueryBlock mid = midRownumQueryBlock(outer);
        if (mid == null) {
            return null;
        }
        if (!isRownumUpperBound(mid.getWhere())) {
            return null;
        }
        if (!hasRownumAliasedSelectItem(mid, rnAlias)) {
            return null;
        }
        if (offset <= threshold) {
            return null;
        }
        return Violation.builder()
                .ruleId(ID)
                .level(level)
                .dbType(dbType)
                .violationDesc("深分页: Oracle ROWNUM 三层包裹 offset=" + offset + " 超过阈值 " + threshold)
                .build();
    }

    /** 外层形态匹配：WHERE 为 {@code 别名 > 字面量} 的二元比较，返回该节点；不匹配返回 null */
    private static SQLBinaryOpExpr outerRownumWhere(SQLSelectQueryBlock outer) {
        if (!(outer.getWhere() instanceof SQLBinaryOpExpr)) {
            return null;
        }
        SQLBinaryOpExpr where = (SQLBinaryOpExpr) outer.getWhere();
        if (where.getOperator() != SQLBinaryOperator.GreaterThan) {
            return null;
        }
        if (!(where.getLeft() instanceof SQLIdentifierExpr)) {
            return null;
        }
        return where;
    }

    /** 中层查询块提取：外层 FROM 为子查询表源且其查询体为 SELECT 查询块；否则 null */
    private static SQLSelectQueryBlock midRownumQueryBlock(SQLSelectQueryBlock outer) {
        if (!(outer.getFrom() instanceof SQLSubqueryTableSource)) {
            return null;
        }
        SQLSelectQuery midQuery = ((SQLSubqueryTableSource) outer.getFrom()).getSelect().getQuery();
        if (!(midQuery instanceof SQLSelectQueryBlock)) {
            return null;
        }
        return (SQLSelectQueryBlock) midQuery;
    }

    /** 中层 WHERE 形态：{@code ROWNUM <= 字面量}（? 占位符不可判定返回 false） */
    private static boolean isRownumUpperBound(com.alibaba.druid.sql.ast.SQLExpr where) {
        if (!(where instanceof SQLBinaryOpExpr)) {
            return false;
        }
        SQLBinaryOpExpr midWhere = (SQLBinaryOpExpr) where;
        if (midWhere.getOperator() != SQLBinaryOperator.LessThanOrEqual) {
            return false;
        }
        if (!(midWhere.getLeft() instanceof SQLIdentifierExpr)
                || !ROWNUM.equalsIgnoreCase(((SQLIdentifierExpr) midWhere.getLeft()).getName())) {
            return false;
        }
        return RuleSupport.literalValue(midWhere.getRight()) != null;
    }

    /** 中层 select 项存在 {@code ROWNUM rn}（别名与外层 rnAlias 一致）：三层包裹配套标记 */
    private static boolean hasRownumAliasedSelectItem(SQLSelectQueryBlock mid, String rnAlias) {
        for (SQLSelectItem item : mid.getSelectList()) {
            if (rnAlias.equalsIgnoreCase(item.getAlias())
                    && item.getExpr() instanceof SQLIdentifierExpr
                    && ROWNUM.equalsIgnoreCase(((SQLIdentifierExpr) item.getExpr()).getName())) {
                return true;
            }
        }
        return false;
    }
}

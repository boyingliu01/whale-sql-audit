package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAllColumnExpr;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.alibaba.druid.sql.dialect.postgresql.ast.stmt.PGInsertStatement;
import com.alibaba.druid.sql.dialect.postgresql.ast.stmt.PGUpdateStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.api.Violation;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * WH002 裸 SELECT *。
 *
 * <p>判定口径（设计 §4）：SELECT 列表中出现无限定符的 {@code *}（Druid 解析为
 * {@link SQLAllColumnExpr} 且 owner 为 null）判违规；{@code t.*}（owner 非空，
 * 含 {@code a.*, b.*} 多限定形态）豁免；{@code COUNT(*)} 是聚合函数参数而非
 * select item，天然不判。覆盖 INSERT-SELECT 嵌套与子查询内的 SELECT *。</p>
 */
public class Whale002BareSelectStar implements WhaleRule {

    public static final String ID = "WH002";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Set<Class<? extends SQLObject>> nodeTypes() {
        // SELECT / INSERT-SELECT / UPDATE / DELETE 中的子查询都可能带 SELECT *
        Set<Class<? extends SQLObject>> s = new LinkedHashSet<Class<? extends SQLObject>>();
        s.add(SQLSelectStatement.class);
        s.add(SQLInsertStatement.class);
        s.add(SQLUpdateStatement.class);
        s.add(SQLDeleteStatement.class);
        return s;
    }

    @Override
    public List<Violation> check(SQLStatement root, DbType dbType, RuleConfig cfg) {
        final List<Violation> violations = new ArrayList<Violation>();
        RuleSupport.walkStatement(root, new RuleSupport.Walker() {
            @Override
            void onQueryBlock(SQLSelectQueryBlock block) {
                for (SQLSelectItem item : block.getSelectList()) {
                    addIfBareStar(item.getExpr(), cfg, dbType, violations);
                }
            }
        });
        for (SQLExpr returning : returningList(root)) {
            addIfBareStar(returning, cfg, dbType, violations);
        }
        return violations;
    }

    /**
     * RETURNING 子句里的裸 {@code *} 检查。
     *
     * <p><b>为什么单独处理</b>：{@code RETURNING *} 的投影位于 DML 语句根上
     * （{@code PGUpdateStatement.getReturning()} 等），不产生 {@code SQLSelectQueryBlock}，
     * 因此上面的 {@code onQueryBlock} 回调永远看不到它——{@code UPDATE ... RETURNING *}
     * 此前完全静默。实测 Druid 1.2.25 能正常解析并保留该列表
     * （{@code getReturning()} 返回 {@code [*]}），所以这是可检的，不是不可避免的盲区。</p>
     *
     * <p><b>各方言 API 形态不一致</b>（实测）：{@code PGUpdateStatement.getReturning()} 返回
     * {@code List<SQLExpr>}；{@code PGInsertStatement.getReturning()} 返回单个 {@code SQLExpr}；
     * {@code PGDeleteStatement} 无结构化访问器（RETURNING 仅保留在 toString 中）——
     * DELETE 的 {@code RETURNING *} 因此仍是已知限制。取不到就跳过，不臆造违规。</p>
     */
    private static List<SQLExpr> returningList(SQLStatement root) {
        List<SQLExpr> out = new ArrayList<SQLExpr>();
        if (root instanceof PGUpdateStatement) {
            List<SQLExpr> list = ((PGUpdateStatement) root).getReturning();
            if (list != null) {
                out.addAll(list);
            }
        } else if (root instanceof PGInsertStatement) {
            SQLExpr single = ((PGInsertStatement) root).getReturning();
            if (single != null) {
                out.add(single);
            }
        }
        return out;
    }

    /** 单个投影表达式是裸 * 则记一条违规（{@code t.*} 带 owner 属明确指定表，不算违规） */
    private static void addIfBareStar(SQLExpr expr, RuleConfig cfg, DbType dbType, List<Violation> violations) {
        if (expr instanceof SQLAllColumnExpr && ((SQLAllColumnExpr) expr).getOwner() == null) {
            violations.add(Violation.builder()
                    .ruleId(ID)
                    .level(cfg.getLevel())
                    .dbType(dbType)
                    .violationDesc("SELECT 列表存在裸 *（未指定列清单），建议改为显式列")
                    .build());
        }
    }
}

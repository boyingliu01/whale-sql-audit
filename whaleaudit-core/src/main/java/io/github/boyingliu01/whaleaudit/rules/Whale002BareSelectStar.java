package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAllColumnExpr;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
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
                    if (item.getExpr() instanceof SQLAllColumnExpr
                            && ((SQLAllColumnExpr) item.getExpr()).getOwner() == null) {
                        violations.add(Violation.builder()
                                .ruleId(ID)
                                .level(cfg.getLevel())
                                .dbType(dbType)
                                .violationDesc("SELECT 列表存在裸 *（未指定列清单），建议改为显式列")
                                .build());
                    }
                }
            }
        });
        return violations;
    }
}

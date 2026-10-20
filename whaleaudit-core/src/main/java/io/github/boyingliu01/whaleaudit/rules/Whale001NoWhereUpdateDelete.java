package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.api.Violation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * WH001 无 WHERE 的 UPDATE/DELETE（只判语句根缺 WHERE；子查询/JOIN 内嵌场景不判）。
 *
 * <p>归属矩阵（设计 §4.1）：本规则的唯一 owner 是 wall（deleteWhereNoneCheck/
 * updateWhereNoneCheck），whaleAudit WH001 默认降 warn 观测，统一违规指标口径。
 * 需要表白名单逃生门时：切 whaleAudit=error 并关闭 wall 对应开关（二选一）。</p>
 *
 * <p>逃生门：{@code whale.audit.rule.WH001.tableWhitelist}（逗号分隔，大小写不敏感），
 * 命中白名单的历史批处理全表任务豁免。语句涉及的任意一张表命中白名单即整句豁免。</p>
 */
public class Whale001NoWhereUpdateDelete implements WhaleRule {

    public static final String ID = "WH001";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Set<Class<? extends com.alibaba.druid.sql.ast.SQLObject>> nodeTypes() {
        return new java.util.LinkedHashSet<Class<? extends com.alibaba.druid.sql.ast.SQLObject>>(
                Arrays.<Class<? extends com.alibaba.druid.sql.ast.SQLObject>>asList(
                        SQLUpdateStatement.class, SQLDeleteStatement.class));
    }

    @Override
    public List<Violation> check(SQLStatement root, DbType dbType, RuleConfig cfg) {
        final List<Violation> violations = new ArrayList<Violation>();
        RuleSupport.walkStatement(root, new RuleSupport.Walker() {
            @Override
            void onDmlStatement(SQLStatement dml) {
                Violation v = judge(dml, dbType, cfg);
                if (v != null) {
                    violations.add(v);
                }
            }
        });
        return violations;
    }

    /**
     * 判定单条 UPDATE/DELETE 是否缺 WHERE；合规或被白名单豁免时返回 null。
     *
     * <p>由 Walker 的 {@code onDmlStatement} 回调驱动，而不是在 {@code check()} 里对 root
     * 做 {@code instanceof}。这样 PG 数据修改型 CTE
     * （{@code WITH x AS (DELETE FROM t) SELECT ...}）里的 DML 也能被判定——
     * 该形态的语句根是 SELECT，DML 体挂在 {@code Entry.getReturningStatement()} 上，
     * 靠 root 判断永远看不到（见 {@code RuleSupport.walkWithSubQuery}）。</p>
     */
    private static Violation judge(SQLStatement dml, DbType dbType, RuleConfig cfg) {
        SQLTableSource target;
        String action;
        if (dml instanceof SQLUpdateStatement) {
            target = ((SQLUpdateStatement) dml).getTableSource();
            action = "UPDATE";
        } else if (dml instanceof SQLDeleteStatement) {
            target = ((SQLDeleteStatement) dml).getTableSource();
            action = "DELETE";
        } else {
            return null;
        }
        List<String> tables = new ArrayList<String>();
        RuleSupport.collectTableNames(target, tables);
        for (String t : tables) {
            if (cfg.isTableWhitelisted(t)) {
                return null;
            }
        }
        if (dml instanceof SQLUpdateStatement && ((SQLUpdateStatement) dml).getWhere() != null) {
            return null;
        }
        if (dml instanceof SQLDeleteStatement && ((SQLDeleteStatement) dml).getWhere() != null) {
            return null;
        }
        return Violation.builder()
                .ruleId(ID)
                .level(cfg.getLevel())
                .dbType(dbType)
                .tables(tables)
                .violationDesc(action + " 语句缺少 WHERE 条件，涉及表: " + tables)
                .build();
    }
}

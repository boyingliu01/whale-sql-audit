package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.api.Violation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * WH003 JOIN 缺显式 ON（设计建议 error(先 shadow)，MVP 落地先 warn，shadow 语义由配置层控制）。
 *
 * <p>豁免口径（设计 §4）：NATURAL JOIN（JoinType 以 NATURAL 开头）、JOIN…USING
 * （using 列表非空）、CROSS JOIN、逗号连接（JoinType.COMMA）、STRAIGHT_JOIN；
 * 带 ON 条件（condition 非空）的 JOIN 自然豁免。逗号连接豁免后 {@code FROM a, b}
 * 笛卡尔积暂免检（治理团队确认后的候选规则）。</p>
 *
 * <p>方言说明（PG）：设计文档称"PG 下 JOIN 缺 ON 是语法错误解析即失败走放行"，
 * 但经 Druid 1.2.25 实测 {@code SELECT * FROM a JOIN b}（PG 方言）可正常解析且
 * condition 为 null，故本规则对 MySQL/PG/Oracle 三方言统一生效，PG 不做特殊豁免
 * （此处与设计文档表述存在偏离，见批次报告）。</p>
 */
public class Whale003MissingJoinCondition implements WhaleRule {

    public static final String ID = "WH003";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Set<Class<? extends SQLObject>> nodeTypes() {
        // MySQL 多表 UPDATE 也以 JOIN/COMMA 表源表达
        return new java.util.LinkedHashSet<Class<? extends SQLObject>>(
                Arrays.<Class<? extends SQLObject>>asList(
                        SQLSelectStatement.class, SQLUpdateStatement.class));
    }

    @Override
    public List<Violation> check(SQLStatement root, DbType dbType, RuleConfig cfg) {
        final List<Violation> violations = new ArrayList<Violation>();
        RuleSupport.walkStatement(root, new RuleSupport.Walker() {
            @Override
            void onTableSource(SQLTableSource ts) {
                if (!(ts instanceof SQLJoinTableSource)) {
                    return;
                }
                SQLJoinTableSource join = (SQLJoinTableSource) ts;
                if (isExempt(join)) {
                    return;
                }
                violations.add(Violation.builder()
                        .ruleId(ID)
                        .level(cfg.getLevel())
                        .dbType(dbType)
                        .violationDesc("JOIN 缺少显式 ON 连接条件（joinType=" + join.getJoinType() + "）")
                        .build());
            }
        });
        return violations;
    }

    private static boolean isExempt(SQLJoinTableSource join) {
        SQLJoinTableSource.JoinType t = join.getJoinType();
        if (t == SQLJoinTableSource.JoinType.COMMA
                || t == SQLJoinTableSource.JoinType.CROSS_JOIN
                || t == SQLJoinTableSource.JoinType.STRAIGHT_JOIN
                || t == SQLJoinTableSource.JoinType.CROSS_APPLY
                || t == SQLJoinTableSource.JoinType.OUTER_APPLY
                || t.name().startsWith("NATURAL")) {
            return true;
        }
        // JOIN ... USING (col) 无 ON，属显式声明形态
        if (!join.getUsing().isEmpty()) {
            return true;
        }
        // 带显式 ON 条件
        return join.getCondition() != null;
    }
}

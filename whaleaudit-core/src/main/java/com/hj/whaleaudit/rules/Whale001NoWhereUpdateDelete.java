package com.hj.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.hj.whaleaudit.api.RuleConfig;
import com.hj.whaleaudit.api.WhaleRule;
import com.hj.whaleaudit.api.Violation;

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
        if (!(root instanceof SQLUpdateStatement) && !(root instanceof SQLDeleteStatement)) {
            return Collections.emptyList();
        }
        SQLTableSource target;
        String action;
        if (root instanceof SQLUpdateStatement) {
            target = ((SQLUpdateStatement) root).getTableSource();
            action = "UPDATE";
        } else {
            target = ((SQLDeleteStatement) root).getTableSource();
            action = "DELETE";
        }
        List<String> tables = new ArrayList<String>();
        RuleSupport.collectTableNames(target, tables);
        for (String t : tables) {
            if (cfg.isTableWhitelisted(t)) {
                return Collections.emptyList();
            }
        }
        if (root instanceof SQLUpdateStatement && ((SQLUpdateStatement) root).getWhere() != null) {
            return Collections.emptyList();
        }
        if (root instanceof SQLDeleteStatement && ((SQLDeleteStatement) root).getWhere() != null) {
            return Collections.emptyList();
        }
        return Collections.singletonList(Violation.builder()
                .ruleId(ID)
                .level(cfg.getLevel())
                .dbType(dbType)
                .tables(tables)
                .violationDesc(action + " 语句缺少 WHERE 条件，涉及表: " + tables)
                .build());
    }
}

package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.ViolationLevel;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 规则单测辅助：解析 + 直调 check。
 */
abstract class RuleTestSupport {
    /* 供各规则测试类继承，静态方法直呼 */

    protected RuleTestSupport() {
    }

    static SQLStatement parse(String sql, DbType db) {
        return SQLUtils.parseSingleStatement(sql, db);
    }

    static List<Violation> check(WhaleRule rule, String sql, DbType db, RuleConfig cfg) {
        SQLStatement stmt = parse(sql, db);
        return rule.check(stmt, db, cfg);
    }

    /** 默认 WARN 级、启用、无白名单、无参数 */
    static RuleConfig warnCfg(String ruleId) {
        return new RuleConfig(ruleId, ViolationLevel.WARN, false, true,
                Collections.<String>emptySet(), Collections.<String, String>emptyMap());
    }

    /** ERROR 级 */
    static RuleConfig errorCfg(String ruleId) {
        return new RuleConfig(ruleId, ViolationLevel.ERROR, false, true,
                Collections.<String>emptySet(), Collections.<String, String>emptyMap());
    }

    /** 带表白名单（WH001 逃生门） */
    static RuleConfig warnCfgWithWhitelist(String ruleId, String... tables) {
        Set<String> wl = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        Collections.addAll(wl, tables);
        return new RuleConfig(ruleId, ViolationLevel.WARN, false, true, wl,
                Collections.<String, String>emptyMap());
    }

    /** 带类型安全参数（WH005 阈值等） */
    static RuleConfig warnCfgWithParams(String ruleId, Map<String, String> params) {
        return new RuleConfig(ruleId, ViolationLevel.WARN, false, true,
                Collections.<String>emptySet(), params);
    }
}

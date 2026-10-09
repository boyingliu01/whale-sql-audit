package io.github.boyingliu01.whaleaudit.rules;

import io.github.boyingliu01.whaleaudit.api.WhaleRule;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 规则注册表。
 *
 * <p><b>注册方式选择：显式列表（而非 ServiceLoader）。</b>理由：
 * MVP 规则集固定 8 条（设计 §4），显式列表顺序确定（WH001→WH008，违规上报顺序稳定可测）、
 * 编译期可查、无 META-INF/services 配置漂移风险，且省去 ServiceLoader 类路径扫描开销；
 * 后续规则数增长或需第三方规则扩展时，再引入 ServiceLoader 装载本列表之外的增量规则。</p>
 */
public final class WhaleRules {

    private static final List<WhaleRule> DEFAULT_RULES = Collections.unmodifiableList(Arrays.<WhaleRule>asList(
            new Whale001NoWhereUpdateDelete(),
            new Whale002BareSelectStar(),
            new Whale003MissingJoinCondition(),
            new Whale004LikeLeadingWildcard(),
            new Whale005DeepPagination(),
            new Whale006FunctionWrappedColumn(),
            new Whale007InAnyAllSubQuery(),
            new Whale008OrCondition()));

    private static final Map<String, WhaleRule> BY_ID;

    static {
        Map<String, WhaleRule> m = new LinkedHashMap<String, WhaleRule>();
        for (WhaleRule r : DEFAULT_RULES) {
            WhaleRule prev = m.put(r.id(), r);
            if (prev != null) {
                throw new IllegalStateException("规则 ID 重复注册: " + r.id());
            }
        }
        BY_ID = Collections.unmodifiableMap(m);
    }

    private WhaleRules() {
    }

    /** 全部内置规则（顺序 WH001→WH008） */
    public static List<WhaleRule> defaults() {
        return DEFAULT_RULES;
    }

    /** 按规则 ID 查找；未知 ID 返回 null */
    public static WhaleRule byId(String ruleId) {
        return BY_ID.get(ruleId);
    }
}

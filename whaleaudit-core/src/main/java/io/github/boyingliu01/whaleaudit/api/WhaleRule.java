package io.github.boyingliu01.whaleaudit.api;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;

import java.util.List;
import java.util.Set;

/**
 * 审计规则 SPI。
 *
 * <p>nodeTypes() 仅作预过滤开关（决定规则是否参与某条语句的检查）；
 * check 一律收语句根，规则内部自行遍历子树。
 * 返回 List&lt;Violation&gt;（一条 SQL 多处违规全量上报）。</p>
 */
public interface WhaleRule {

    /** 规则 ID，如 WH001 */
    String id();

    /** 规则自声明关心的语句根类型（预过滤用） */
    Set<Class<? extends SQLObject>> nodeTypes();

    /**
     * 对一条语句做检查。
     *
     * @param root   语句根 AST
     * @param dbType 数据库方言
     * @param cfg    该规则的运行期配置
     * @return 违规列表（无违规返回空列表，不返回 null）
     */
    List<Violation> check(SQLStatement root, DbType dbType, RuleConfig cfg);

    /**
     * 结论是否可入模板缓存。默认 true；值敏感规则（结论依赖字面量参数值，
     * 参数化指纹相同结论可能不同，如 WH005 深分页）覆写返回 false，
     * 缓存层据此跳过其模板缓存并保证每次实判。
     */
    default boolean cacheable() {
        return true;
    }
}

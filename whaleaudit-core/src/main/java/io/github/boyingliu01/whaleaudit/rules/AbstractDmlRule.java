package io.github.boyingliu01.whaleaudit.rules;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;

import java.util.List;
import java.util.Set;

/**
 * 「全 DML 语句、按表达式遍历」这一类规则的<b>公共骨架</b>。
 *
 * <h3>为什么需要这个基类</h3>
 * <p>本项目的 DML 规则（WH004/006/007/008）在结构上完全同构，每个类都重复这三段样板：</p>
 * <ol>
 *   <li>{@code id()} 只是 {@code return ID;} —— 10 个规则 10 份一模一样的实现；</li>
 *   <li>{@code nodeTypes()} 都是 {@code RuleSupport.allDmlStatementTypes()}；</li>
 *   <li>{@code check()} 都以「建 violations 列表 → walkStatement → 在 onExpr 里判定」开头。</li>
 * </ol>
 * <p>实测这四处雷同在 Gate 2（jscpd）里贡献了 6 组克隆、共 18 行重复。把它们上提到基类后，
 * 每个规则类只剩真正属于它的那部分：一个 {@code ID} 常量、一条规则说明、以及
 * {@link #onExpression} 里的判定逻辑 —— 读一个新规则时不再需要先翻过 20 行样板。</p>
 *
 * <h3>为什么不是把 check() 也模板化</h3>
 * <p>{@code check()} 的骨架（建列表 → 遍历 → 收集）确实同构，但没有上提：规则的
 * <b>可读性来自「一眼看到它检查什么」</b>。若 check 也被基类接管，新规则的作者就得先理解
 * 基类的遍历协议才能读懂任何一条规则，这对 10 个短规则来说是净损失。这里只上提
 * <b>声明性</b>的部分（id / 关心的节点类型），把<b>行为性</b>的部分留在各规则里。</p>
 *
 * <p>注意：本基类不实现 {@link #check}，它是抽象方法。子类必须显式实现，因此不存在
 * 「忘记实现 check 却编译通过」的可能。</p>
 *
 * @see WhaleRule
 */
abstract class AbstractDmlRule implements WhaleRule {

    /**
     * 子类的规则 ID 常量（{@code public static final String ID}）。
     *
     * <p>通过抽象方法读回而不是用实例字段：规则 ID 需要被
     * {@link io.github.boyingliu01.whaleaudit.api.RuleConfig} 与外部配置按名引用，
     * 必须保持 {@code public static final} 编译期常量。基类拿不到子类的静态字段，
     * 因此留一个抽象钩子让子类返回它。</p>
     *
     * @return 子类声明的 {@code ID} 常量
     */
    protected abstract String ruleId();

    /**
     * 规则 ID：统一委托给 {@link #ruleId()}。
     *
     * <p>子类因此不必再逐字写一遍 {@code public String id() { return ID; }} ——
     * 这段样板在每个规则里完全相同，是 Gate 2（jscpd）判出的克隆来源之一。</p>
     *
     * @return 规则 ID
     */
    @Override
    public final String id() {
        return ruleId();
    }

    /**
     * 这些规则都作用于全部 DML 语句（UPDATE / DELETE / INSERT-SELECT 等），
     * 具体判定发生在表达式层面（LIKE 通配符、函数包裹、IN/ANY/ALL 子查询、OR 条件），
     * 因此统一返回 {@link RuleSupport#allDmlStatementTypes()}。
     *
     * @return 全部 DML 语句根类型
     */
    @Override
    public Set<Class<? extends SQLObject>> nodeTypes() {
        return RuleSupport.allDmlStatementTypes();
    }

    @Override
    public abstract List<Violation> check(SQLStatement root, DbType dbType, RuleConfig cfg);

    /**
     * 遍历范围内的单个表达式判定：命中则往 {@code out} 追加一条违规。
     *
     * <p>提供给子类复用的钩子：子类在 {@code check()} 里建好列表与 walker，把
     * 「这个表达式是否违规」的判断交给本方法，从而把「怎么遍历」与「判定什么」
     * 分开写。已有子类若沿用自身的 walker 实现，无需改写。</p>
     *
     * @param expr   当前表达式
     * @param dbType 数据库方言
     * @param cfg    规则配置
     * @param out    违规收集列表
     */
    protected void onExpression(SQLObject expr, DbType dbType, RuleConfig cfg, List<Violation> out) {
        // 默认不判定：基类不预设任何语义，由子类按需覆写
    }
}

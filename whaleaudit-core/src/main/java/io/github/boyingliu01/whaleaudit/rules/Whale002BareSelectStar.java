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
import com.alibaba.druid.sql.dialect.postgresql.ast.stmt.PGDeleteStatement;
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
 *
 * <p><b>RETURNING 子句</b>：{@code UPDATE/INSERT/DELETE ... RETURNING *} 的投影挂在 DML
 * 语句根上，不产生 select item，故单独判定（见 {@link #returningList}）。</p>
 */
public class Whale002BareSelectStar implements WhaleRule {

    public static final String ID = "WH002";

    /** SELECT 投影列表的告警文案（金样固化，勿改）。 */
    private static final String MSG_SELECT_LIST = "SELECT 列表存在裸 *（未指定列清单），建议改为显式列";

    /** RETURNING 投影列表的告警文案（指向 RETURNING 子句，别让运维去找 SELECT 列表）。 */
    private static final String MSG_RETURNING = "RETURNING 列表存在裸 *（未指定列清单），建议改为显式列";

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
        RuleSupport.walkStatement(root, new RuleSupport.Walker(dbType) {
            @Override
            void onQueryBlock(SQLSelectQueryBlock block) {
                for (SQLSelectItem item : block.getSelectList()) {
                    addIfBareStar(item.getExpr(), MSG_SELECT_LIST, cfg, dbType, violations);
                }
            }
        });
        for (SQLExpr returning : returningList(root)) {
            addIfBareStar(returning, MSG_RETURNING, cfg, dbType, violations);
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
     * {@code List<SQLExpr>}（惰性初始化，永不为 null）；{@code PGInsertStatement.getReturning()}
     * 返回单个 {@code SQLExpr}（无 RETURNING 时为 null）；{@code PGDeleteStatement} 只有
     * {@code isReturning()} 布尔位——见 {@link #addDeleteReturning}。</p>
     */
    private static List<SQLExpr> returningList(SQLStatement root) {
        List<SQLExpr> out = new ArrayList<SQLExpr>();
        if (root instanceof PGUpdateStatement) {
            out.addAll(((PGUpdateStatement) root).getReturning());
        } else if (root instanceof PGInsertStatement) {
            SQLExpr single = ((PGInsertStatement) root).getReturning();
            if (single != null) {
                out.add(single);
            }
        } else if (root instanceof PGDeleteStatement) {
            addDeleteReturning(out, (PGDeleteStatement) root);
        }
        return out;
    }

    /**
     * DELETE 的 RETURNING 投影（实测 Druid 1.2.25 的形状限制）。
     *
     * <p>{@code PGDeleteStatement} 没有结构化投影访问器，只有 {@code isReturning()} 布尔位。
     * 但该布尔位足以定位裸 {@code *}：Druid 的 PG 解析器对 DELETE 的 RETURNING
     * <b>只接受</b> {@code RETURNING *}——{@code RETURNING id}、{@code RETURNING t.*}、
     * {@code RETURNING *, id} 一律直接解析失败（走 RETURNING 剥离恢复，RETURNING 不参与规则）。
     * 因此 {@code isReturning()} 为 true ⟺ 源码里是裸 {@code *}。</p>
     *
     * <p><b>版本兼容性</b>：该推断只对 Druid 1.2.25（本仓 {@code druid.version} 锁定的版本）
     * 成立——即「Druid &lt; 1.2.26 的 DELETE RETURNING 只接受裸 {@code *}」。
     * Druid 一旦支持了 DELETE 的 RETURNING 列清单，{@code isReturning()} 仍为 true 但
     * 源码未必是裸 {@code *}，本方法会<b>误报</b>（方向是误报，不是漏报）。</p>
     *
     * <p><b>护栏</b>：该推断由 {@code ReturningMatrixTest} 的 delete-returning-columns 行
     * 反证保护，而该测试是 {@code mvn verify} 的常规单元测试（不在需要额外开关的
     * 集成测试里）——Druid 升级后若 DELETE 支持了列清单，该行会先红（预期结局从
     * 「剥离恢复」变为「直接解析」），构建失败而不是发版后才误报。</p>
     */
    private static void addDeleteReturning(List<SQLExpr> out, PGDeleteStatement stmt) {
        if (stmt.isReturning()) {
            // Druid 只留了布尔位，投影本身无处可取：按裸 * 建一个占位投影走统一判定路径
            out.add(new SQLAllColumnExpr());
        }
    }

    /** 单个投影表达式是裸 * 则记一条违规（{@code t.*} 带 owner 属明确指定表，不算违规） */
    private static void addIfBareStar(SQLExpr expr, String message, RuleConfig cfg, DbType dbType,
                                      List<Violation> violations) {
        if (expr instanceof SQLAllColumnExpr && ((SQLAllColumnExpr) expr).getOwner() == null) {
            violations.add(RuleSupport.violation(ID, cfg, dbType, message));
        }
    }
}

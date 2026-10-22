package io.github.boyingliu01.whaleaudit.explain;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * 借还一条 JDBC 连接的抽象（设计 §3.1 新方案）。
 *
 * <p><b>为什么这一层要定义连接接口，而不是自己建连</b>：原设计曾让 {@code explain} 层
 * 用 {@code DriverManager} 自建专用连接，R1 评审三专家一致否决（CI-01），理由有三：
 * ① 依赖「能否从 Druid {@code DataSourceProxy} 取出原始 URL/凭据」这一未验证假设；
 * ② 绕开连接池自行管理连接，引入连接泄漏与配置不一致的新风险；
 * ③ 口令需要被二次持有与传递，扩大泄漏面（违背 HC-8 精神）。</p>
 *
 * <p>改为本接口后：连接生命周期、超时、池化、凭据全部留给既有的连接池机制，
 * <b>{@code explain} 层零连接管理代码，从结构上排除连接泄漏</b>；
 * 实现方（{@code filter} 层的 {@code FilterExplainConnectionProvider}）负责具体借用方式，
 * 见设计 §3.1.1 —— 它必须先判定 {@code dataSource instanceof javax.sql.DataSource}
 * （Druid 的 {@code DataSourceProxy} 没有 {@code getConnection()}），拿不到就不采集，
 * <b>绝不退回 {@code DriverManager} 自行建连</b>（HC-9）。</p>
 *
 * <p><b>为什么返回类型必须是 {@link Connection}（JDK 类型）</b>：
 * 若此处出现任何 Druid 类型，{@code explain} 层就被钉死在 Druid 上，
 * 架构约束「{@code explain} 不依赖 Druid」（AC-10）会被破坏，
 * 且单元测试无法脱离 Druid 构造假实现。</p>
 *
 * <p><b>为什么声明 {@code throws SQLException} 而不是吞掉并返回 null</b>：
 * 池耗尽/超时/库不可达是必须被采集侧识别的正常失败路径，需要按错误码分类计数
 * 并驱动熔断（设计 §3.3.1）。返回 null 会让「借不到」与「借到了但没计划」混为一谈，
 * 熔断将永远无法触发。</p>
 */
public interface ExplainConnectionProvider {

    /**
     * 借一条连接用于执行 {@code EXPLAIN}；调用方必须在 {@code finally} 中 {@code close()}
     * （{@code close()} 在池化数据源上语义是「归还」而非「物理关闭」）。
     *
     * @return 一条可用连接，永不为 null
     * @throws SQLException 借连接失败（池耗尽/超时/库不可达/无 {@code javax.sql.DataSource}），由调用方 fail-open 处理
     */
    Connection borrow() throws SQLException;
}

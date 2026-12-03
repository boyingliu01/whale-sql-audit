package io.github.boyingliu01.whaleaudit.explain;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 计划采集相关测试的<b>公共假对象工厂</b>（S4）。
 *
 * <h3>一、为什么集中到一个类，而不是各测试类各写一份</h3>
 * <p>三个原因，前两个是硬门禁：</p>
 * <ol>
 *   <li><b>Simian 重复代码门禁</b>：{@code PlanCollectorTest} 与 {@code ExplainSidecarTest}
 *       都需要「假 Provider / 假 Connection / 假 ResultSet」。若各写一份，
 *       这几段（每段 30 行以上）会被 Simian 判为重复并让静态检查失败；</li>
 *   <li><b>假对象的一致性</b>：本切片最关心的是「连接是否被关闭」「标记是否被清除」
 *       「borrow 被调了几次」。三处各写一份假对象，极易出现「断言 A 用假对象甲、
 *       行为验证用假对象乙」，从而验错了对象却仍然通过；</li>
 *   <li><b>JDBC 接口太宽</b>：{@link Connection} 有 50+ 个方法，手写实现类会产生
 *       几百行噪音。用 {@link Proxy} 动态代理后，每个假对象只实现我们真正关心的
 *       几个方法，其余一律抛 {@link UnsupportedOperationException} ——
 *       这本身就是一道防线：采集器若意外调用了别的 JDBC 方法（例如
 *       {@code setReadOnly}），测试会<b>当场失败</b>而不是静默通过。</li>
 * </ol>
 *
 * <h3>二、用动态代理而不是 Mockito 的理由</h3>
 * <p>本项目已依赖 Mockito，但本切片刻意不用它来造 JDBC 假对象：</p>
 * <ul>
 *   <li>Mockito 的 {@code mock(Connection.class)} 对未打桩的方法返回默认值（{@code null}/{@code 0}），
 *       <b>而不是失败</b>。采集器若误调 {@code conn.getAutoCommit()}，Mockito 版测试照样通过，
 *       动态代理版会当场炸 —— 对「最小 JDBC 用法」这种约束，前者是不可接受的；</li>
 *   <li>Mockito 的 {@code verify(conn).close()} 只回答「调没调」，本类需要的是
 *       「在自己的 close 里再抛一次异常，看它会不会掩盖原异常」这种<b>行为</b>注入，
 *       动态代理写起来更直接。</li>
 * </ul>
 *
 * <h3>三、不放顶级类的原因</h3>
 * <p>Checkstyle {@code OuterTypeNumber} / {@code OneTopLevelClass} 要求一个 {@code .java}
 * 只有一个顶级类，因此这里做成一个公共工具类的<b>静态嵌套类集合</b>，
 * 全部集中在本文件内（也正好避开 Simian 的多文件重复判定）。
 * 注意：本类的内部类型顺序不受 {@code InnerTypeLast} 影响（该规则只看「内部类型
 * 是否在类尾」，本类全部内容都是内部类型与静态工厂方法，方法放在最前面即可）。</p>
 */
final class PlanTestFixtures {

    /** 一条走索引的 MySQL 表格式计划行（对应 EFFECTIVE）。 */
    static final Map<String, String> ROW_RANGE = row("1", "SIMPLE", "t_order", "range", "idx_created", "idx_created");
    /** 一条全表扫的计划行（对应 NONE）。 */
    static final Map<String, String> ROW_ALL = row("1", "SIMPLE", "t_order", "ALL", null, "idx_created");

    private PlanTestFixtures() {
    }

    // ------------------------------------------------------------------
    // 构造入口
    // ------------------------------------------------------------------

    /**
     * 造一行 MySQL 表格式计划（列名与 MySQL 完全一致，便于解析器按名取值）。
     *
     * @param id           {@code id} 列
     * @param selectType   {@code select_type} 列
     * @param table        {@code table} 列
     * @param type         {@code type} 列（判定要素）
     * @param key          {@code key} 列（判定要素，可为 null）
     * @param possibleKeys {@code possible_keys} 列（判定要素，可为 null）
     * @return 列名 → 列值（含 rows/Extra 证据列）
     */
    static Map<String, String> row(String id, String selectType, String table,
                                   String type, String key, String possibleKeys) {
        Map<String, String> columns = new LinkedHashMap<String, String>();
        columns.put("id", id);
        columns.put("select_type", selectType);
        columns.put("table", table);
        columns.put("partitions", null);
        columns.put("type", type);
        columns.put("possible_keys", possibleKeys);
        columns.put("key", key);
        columns.put("key_len", "5");
        columns.put("ref", "const");
        columns.put("rows", "42");
        columns.put("filtered", "100.00");
        columns.put("Extra", "Using index condition");
        return Collections.unmodifiableMap(columns);
    }

    /**
     * 造一条 PG {@code EXPLAIN (FORMAT JSON)} 的结果行。
     *
     * <p>与 MySQL 的 {@link #row} 形状不同：PG 的结果集<b>只有一列</b>
     * （{@code QUERY PLAN}），整棵计划树以 JSON 文本放在这一格里。
     * 用同一个 {@code row(...)} 造不出这个形状 —— 那正是「按表格式读 PG 的 JSON」
     * 这类串味 bug 的来源，因此形状必须分开造。</p>
     *
     * @param json {@code QUERY PLAN} 列的 JSON 文本
     * @return 单列映射（列名 → JSON 文本）
     */
    static Map<String, String> pgRow(String json) {
        Map<String, String> columns = new LinkedHashMap<String, String>();
        columns.put("QUERY PLAN", json);
        return Collections.unmodifiableMap(columns);
    }

    /**
     * 造一个「什么都不会失败」的 Provider：每次 borrow 返回一条新连接，记录借用次数与
     * 每条连接的关闭次数。
     */
    static FakeProvider provider() {
        return new FakeProvider();
    }

    /**
     * 造一个假连接：{@code createStatement()} 返回一个会执行给定行的假 Statement，
     * {@code close()} 计数（可配置为失败）。
     *
     * @param rows          {@code EXPLAIN} 返回的行（每行一个 Map）
     * @param statements    收集 {@code createStatement()} 建出的 Statement（用于断言 SQL 原文）
     * @param closeCount    关闭次数计数
     * @param executedSql   收集实际执行的 SQL（断言 {@code EXPLAIN + sql} 与标记时序）
     * @param markedAtExec  执行时刻的 {@code isInternalSql()} 快照（验证防递归标记生效）
     * @return 假 Connection
     */
    static Connection connection(List<Map<String, String>> rows, List<FakeStatement> statements,
                                 AtomicInteger closeCount, List<String> executedSql,
                                 List<Boolean> markedAtExec) {
        return connection(rows, statements, closeCount, executedSql, markedAtExec, null,
                new FakeConnectionOptions());
    }

    /**
     * 造一个假连接，并记录 {@code setQueryTimeout} 的调用（ADR-005）。
     *
     * @param queryTimeouts 记录被设置过的超时秒数；可为 null（不记录）
     * @return 假 Connection
     */
    static Connection connection(List<Map<String, String>> rows, List<FakeStatement> statements,
                                 AtomicInteger closeCount, List<String> executedSql,
                                 List<Boolean> markedAtExec, List<Integer> queryTimeouts) {
        return connection(rows, statements, closeCount, executedSql, markedAtExec, queryTimeouts,
                new FakeConnectionOptions());
    }

    /**
     * 造一个假连接，并可控制 EXPLAIN 失败时的异常形态（ADR-005 / 设计 §5.1 失败分类表）。
     *
     * @param options 假连接的行为开关（异常码、SQLState、是否抛非 SQLException 等）
     * @return 假 Connection
     */
    static Connection connection(List<Map<String, String>> rows, List<FakeStatement> statements,
                                 AtomicInteger closeCount, List<String> executedSql,
                                 List<Boolean> markedAtExec, List<Integer> queryTimeouts,
                                 FakeConnectionOptions options) {
        return (Connection) Proxy.newProxyInstance(
                PlanTestFixtures.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                new ConnectionHandler(rows, statements, closeCount, executedSql, markedAtExec,
                        queryTimeouts, options));
    }

    /** 造一条可直接喂给采集器的请求（SELECT，摘要为真实 sha256）。 */
    static PlanRequest selectRequest(String sql) {
        return new PlanRequest(PlanCache.sqlDigest(sql), "mysql", "schema-1", "config-1", sql, 1_000L);
    }

    /** 造一条任意 SQL 的请求（用于 DML/DDL 用例）。 */
    static PlanRequest requestFor(String sql) {
        return new PlanRequest(PlanCache.sqlDigest(sql), "mysql", "schema-1", "config-1", sql, 1_000L);
    }

    // ==================================================================
    // 假对象（静态嵌套类）
    // ==================================================================

    // ------------------------------------------------------------------
    // 假对象工厂（必须置于内部类型之前，满足 InnerTypeLastCheck）
    // ------------------------------------------------------------------

    /** 造一个假 ResultSet：按给定行序列返回，{@code next()} 走完即 false。 */
    private static ResultSet resultSetProxy(List<Map<String, String>> rows) {
        return (ResultSet) Proxy.newProxyInstance(
                PlanTestFixtures.class.getClassLoader(),
                new Class<?>[] {ResultSet.class},
                new ResultSetHandler(new ArrayList<Map<String, String>>(rows)));
    }


    /** 造一个假 ResultSetMetaData：列数与标签来自给定的列名列表。 */
    private static ResultSetMetaData metaDataProxy(List<String> columnNames) {
        return (ResultSetMetaData) Proxy.newProxyInstance(
                PlanTestFixtures.class.getClassLoader(),
                new Class<?>[] {ResultSetMetaData.class},
                new MetaDataHandler(new ArrayList<String>(columnNames)));
    }


    /**
     * 等待条件成立（有界），用于线程相关断言。
     *
     * <p>为什么不用 {@code Thread.sleep(N)}：sleep 的语义是「等 N 毫秒」，
     * 而测试真正要的是「等到某个条件成立」。前者在慢 CI 上随机失败、在快机器上白等；
     * 后者在两端的成功率都高。超时上限仍然保留，作为「条件永不成立」时的兜底失败。</p>
     *
     * @param condition 条件
     * @param timeoutMillis 最长等待毫秒数
     * @return true=条件在超时前成立
     */
    static boolean awaitTrue(BooleanCondition condition, long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (condition.evaluate()) {
                return true;
            }
            // 极短退让而不是 sleep：让出 CPU 给采样线程，又不引入「睡死」
            Thread.yield();
        }
        return condition.evaluate();
    }

    /**
     * 假连接的行为开关：把「会失败的几种方式」打包成一个对象。
     *
     * <p><b>为什么打包而不是摊平成参数</b>：这些开关总是同时出现在
     * 「造一条假连接」的调用里；摊平后签名会越过 Checkstyle 的 10 参上限，
     * 而拆成多个重载的代价是「这次到底改了哪个开关」在调用点上看不出来
     * （要翻到最宽的那个重载才知道）。打包后调用点自带字段名，
     * 读的人一眼能看出这次注入的是哪一种失败。</p>
     */
    static final class FakeConnectionOptions {

        /** {@code close()} 是否抛异常（验证「close 失败不掩盖原异常」）。 */
        boolean closeFails;

        /** {@code executeQuery} 抛出的 SQLException 错误码（0 = 不抛）。 */
        int explainErrorCode;

        /** {@code executeQuery} 抛出的 SQLException 的 SQLState（PG 权限拒绝靠它识别）。 */
        String explainSqlState = "42000";

        /** {@code executeQuery} 是否抛非 SQLException 的 RuntimeException（模拟驱动缺陷）。 */
        boolean explainThrowsRuntime;

        /** {@code setQueryTimeout} 是否抛「驱动不支持」异常（模拟护栏装不上）。 */
        boolean setQueryTimeoutFails;

        /** {@code setQueryTimeout} 是否抛非 SQLException 的 RuntimeException（模拟代理驱动）。 */
        boolean setQueryTimeoutThrowsRuntime;
    }

    /**
     * 假 {@link ExplainConnectionProvider}：可控成功/失败、记录借用次数。
     *
     * <p>记录「借用次数」是本切片熔断测试的核心断言手段：熔断期间必须
     * 「Provider 不再被调用」，仅断言状态字段为 OPEN 是不够的。</p>
     */
    static final class FakeProvider implements ExplainConnectionProvider {

        /** 每次 borrow 返回的连接的默认行（走索引计划）。 */
        private final List<Map<String, String>> rows = new ArrayList<Map<String, String>>(
                Collections.singletonList(ROW_RANGE));

        /** 借出连接的 close 是否抛异常。 */
        private volatile boolean closeFails;

        /** borrow 是否抛 SQLException（模拟池耗尽）。 */
        private volatile boolean borrowFails;

        /** borrow 是否抛 RuntimeException（模拟 provider 实现缺陷）。 */
        private volatile boolean borrowThrowsRuntime;

        /** borrow 是否抛 Error（模拟 provider 初始化失败）。 */
        private volatile boolean borrowThrowsError;

        /** borrow 抛出的 SQLException 错误码（仅 borrowFails 时生效）。 */
        private volatile int borrowErrorCode = 0;

        /** EXPLAIN 执行时抛出的 SQLException 错误码（0 = 不抛）。 */
        private volatile int explainErrorCode = 0;

        /** EXPLAIN 执行时抛出的 SQLException 的 SQLState（默认 42000 = 通用语法错）。 */
        private volatile String explainSqlState = "42000";

        /** EXPLAIN 是否抛非 SQLException 的 RuntimeException（模拟驱动/解析器缺陷）。 */
        private volatile boolean explainThrowsRuntime;

        /** 驱动是否拒绝 setQueryTimeout（模拟「不支持该方法的驱动」，护栏装不上）。 */
        private volatile boolean setQueryTimeoutFails;

        /** 驱动是否用 RuntimeException 拒绝 setQueryTimeout（模拟代理/包装驱动）。 */
        private volatile boolean setQueryTimeoutThrowsRuntime;

        private final AtomicInteger borrowCount = new AtomicInteger();
        private final AtomicInteger closeCount = new AtomicInteger();
        private final List<FakeStatement> statements = Collections.synchronizedList(new ArrayList<FakeStatement>());
        private final List<String> executedSql = Collections.synchronizedList(new ArrayList<String>());
        private final List<Boolean> markedAtExec = Collections.synchronizedList(new ArrayList<Boolean>());
        private final List<Integer> queryTimeouts = Collections.synchronizedList(new ArrayList<Integer>());

        @Override
        public Connection borrow() throws SQLException {
            borrowCount.incrementAndGet();
            if (borrowThrowsError) {
                throw new AssertionError("provider 初始化失败（假 Error）");
            }
            if (borrowThrowsRuntime) {
                throw new IllegalStateException("provider 实现缺陷（假 RuntimeException）");
            }
            if (borrowFails) {
                throw new SQLException("池耗尽（假）", "08001", borrowErrorCode);
            }
            FakeConnectionOptions options = new FakeConnectionOptions();
            options.closeFails = closeFails;
            options.explainErrorCode = explainErrorCode;
            options.explainSqlState = explainSqlState;
            options.explainThrowsRuntime = explainThrowsRuntime;
            options.setQueryTimeoutFails = setQueryTimeoutFails;
            options.setQueryTimeoutThrowsRuntime = setQueryTimeoutThrowsRuntime;
            return connection(rows, statements, closeCount, executedSql, markedAtExec, queryTimeouts,
                    options);
        }

        FakeProvider rows(List<Map<String, String>> newRows) {
            rows.clear();
            rows.addAll(newRows);
            return this;
        }

        FakeProvider closeFails(boolean fails) {
            this.closeFails = fails;
            return this;
        }

        FakeProvider borrowFails(int errorCode) {
            this.borrowFails = true;
            this.borrowErrorCode = errorCode;
            return this;
        }

        FakeProvider borrowThrowsRuntime() {
            this.borrowThrowsRuntime = true;
            return this;
        }

        FakeProvider borrowThrowsError() {
            this.borrowThrowsError = true;
            return this;
        }

        FakeProvider explainFails(int errorCode) {
            this.explainErrorCode = errorCode;
            return this;
        }

        /**
         * 指定 EXPLAIN 抛出的 SQLException 的 SQLState（PG 的权限拒绝靠它识别）。
         *
         * @param sqlState 五位 SQLState（如 {@code 42501}）
         * @return 本 Provider
         */
        FakeProvider explainSqlState(String sqlState) {
            this.explainSqlState = sqlState;
            return this;
        }

        /**
         * 让 EXPLAIN 抛非 SQLException 的 RuntimeException（模拟驱动/解析器缺陷）。
         *
         * <p>这条路径必须能单独注入：它是 {@code UNEXPECTED} 分类的唯一来源，
         * 而 {@code UNEXPECTED} 又只能靠「异常类型不是 SQLException」才走到 ——
         * 用 SQLException 注入永远测不到它。</p>
         *
         * @return 本 Provider
         */
        FakeProvider explainThrowsRuntime() {
            this.explainThrowsRuntime = true;
            return this;
        }

        /**
         * 让驱动拒绝 {@code setQueryTimeout}（模拟不支持该方法的驱动）。
         *
         * <p>用来走「超时护栏装不上」这条路径：采集必须照样成功（fail-open），
         * 且护栏失效要被计数，不能只留一条一次性 WARN。</p>
         *
         * @return 本 Provider
         */
        FakeProvider setQueryTimeoutFails() {
            this.setQueryTimeoutFails = true;
            return this;
        }

        /**
         * 让驱动用<b>运行期异常</b>拒绝 {@code setQueryTimeout}（模拟代理/包装驱动）。
         *
         * <p>与 {@link #setQueryTimeoutFails()} 的差别在于异常类型：走这条路径时，
         * 采集器若只兜 {@code SQLException}，异常会一路冒到最外层被记成
         * 「采集出现未预期异常」——一次「护栏装不上」被记成一次「采集故障」，
         * 两件事混在一张计数里。</p>
         *
         * @return 本 Provider
         */
        FakeProvider setQueryTimeoutThrowsRuntime() {
            this.setQueryTimeoutThrowsRuntime = true;
            return this;
        }

        int borrowCount() {
            return borrowCount.get();
        }

        int closeCount() {
            return closeCount.get();
        }

        List<String> executedSql() {
            return new ArrayList<String>(executedSql);
        }

        List<Boolean> markedAtExec() {
            return new ArrayList<Boolean>(markedAtExec);
        }

        /** 被设置过的查询超时秒数（按调用顺序；未设置过则为空列表）。 */
        List<Integer> queryTimeouts() {
            return new ArrayList<Integer>(queryTimeouts);
        }
    }

    /** 假 Statement：只实现 {@code executeQuery} 与 {@code close}，其余方法抛异常。 */
    static final class FakeStatement {

        private final String executed;
        private final boolean closed;

        FakeStatement(String executed, boolean closed) {
            this.executed = executed;
            this.closed = closed;
        }

        String executed() {
            return executed;
        }

        boolean isClosed() {
            return closed;
        }
    }

    /** 假 Connection 的调用处理器（只允许 createStatement / close 两个方法）。 */
    private static final class ConnectionHandler implements InvocationHandler {

        private final List<Map<String, String>> rows;
        private final List<FakeStatement> statements;
        private final AtomicInteger closeCount;
        private final List<String> executedSql;
        private final List<Boolean> markedAtExec;
        private final List<Integer> queryTimeouts;
        private final FakeConnectionOptions options;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        ConnectionHandler(List<Map<String, String>> rows, List<FakeStatement> statements,
                          AtomicInteger closeCount, List<String> executedSql,
                          List<Boolean> markedAtExec, List<Integer> queryTimeouts,
                          FakeConnectionOptions options) {
            this.rows = rows;
            this.statements = statements;
            this.closeCount = closeCount;
            this.executedSql = executedSql;
            this.markedAtExec = markedAtExec;
            this.queryTimeouts = queryTimeouts;
            this.options = options;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("close".equals(name)) {
                return doClose();
            }
            if ("createStatement".equals(name)) {
                return statementProxy(null);
            }
            if ("prepareStatement".equals(name)) {
                // issue #64：参数化 SQL 的 EXPLAIN 走 PreparedStatement；
                // 记录 SQL 供无参 executeQuery() 复用，错误注入逻辑与 Statement 完全一致。
                return statementProxy((String) args[0]);
            }
            return objectMethod(proxy, name, args);
        }

        /** close：计数 + 置关闭位，可选抛「归还失败」。 */
        private Object doClose() throws SQLException {
            closeCount.incrementAndGet();
            closed.set(true);
            if (options.closeFails) {
                throw new SQLException("归还连接失败（假）", "08003", 0);
            }
            return null;
        }

        /** Object 三个方法的代理语义（拆出来压低 invoke 的圈复杂度）。 */
        private Object objectMethod(Object proxy, String name, Object[] args) {
            if ("isClosed".equals(name)) {
                return closed.get();
            }
            if ("toString".equals(name)) {
                return "FakeConnection";
            }
            if ("hashCode".equals(name)) {
                return System.identityHashCode(proxy);
            }
            if ("equals".equals(name)) {
                return proxy == args[0]; // NOPMD CompareObjectsWithEquals 动态代理的 equals 语义即引用比较（与 Proxy 契约一致）
            }
            throw new UnsupportedOperationException("假 Connection 不支持方法: " + name);
        }

        private Statement statementProxy(String preparedSql) {
            StatementHandler handler = new StatementHandler(rows, statements, executedSql,
                    markedAtExec, queryTimeouts, options);
            if (preparedSql == null) {
                return (Statement) Proxy.newProxyInstance(
                        PlanTestFixtures.class.getClassLoader(),
                        new Class<?>[] {Statement.class}, handler);
            }
            handler.preparedSql(preparedSql);
            return (java.sql.PreparedStatement) Proxy.newProxyInstance(
                    PlanTestFixtures.class.getClassLoader(),
                    new Class<?>[] {java.sql.PreparedStatement.class}, handler);
        }
    }

    /** 假 Statement 的调用处理器（只允许 executeQuery / close）。 */
    private static final class StatementHandler implements InvocationHandler {

        private final List<Map<String, String>> rows;
        private final List<FakeStatement> statements;
        private final List<String> executedSql;
        private final List<Boolean> markedAtExec;
        private final List<Integer> queryTimeouts;
        private final FakeConnectionOptions options;
        private String preparedSql;
        private boolean closed;

        /** 记录 prepareStatement(sql) 传入的 SQL，供无参 executeQuery() 使用。 */
        void preparedSql(String sql) {
            this.preparedSql = sql;
        }

        StatementHandler(List<Map<String, String>> rows, List<FakeStatement> statements,
                         List<String> executedSql, List<Boolean> markedAtExec,
                         List<Integer> queryTimeouts, FakeConnectionOptions options) {
            this.rows = rows;
            this.statements = statements;
            this.executedSql = executedSql;
            this.markedAtExec = markedAtExec;
            this.queryTimeouts = queryTimeouts;
            this.options = options;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("close".equals(name)) {
                closed = true;
                return null;
            }
            if ("executeQuery".equals(name)) {
                // issue #64：PreparedStatement 的无参 executeQuery() 不带 SQL，
                // 用 prepareStatement 时记下的 SQL。
                executeQuery(args == null || args.length == 0 ? preparedSql : (String) args[0]);
                return resultSetProxy(rows);
            }
            if ("setInt".equals(name) || "setString".equals(name) || "setLong".equals(name)
                    || "setObject".equals(name) || "setNull".equals(name)) {
                // 参数绑定：本假实现只关心「有没有调过」，值本身不影响计划形态断言
                return null;
            }
            if ("setQueryTimeout".equals(name)) {
                // ADR-005：采集器只在配置了正数超时时才调它；记录下来供断言「设了/没设」
                if (queryTimeouts != null) {
                    queryTimeouts.add((Integer) args[0]);
                }
                if (options.setQueryTimeoutFails) {
                    throw new java.sql.SQLFeatureNotSupportedException("setQueryTimeout 不被支持（假）");
                }
                if (options.setQueryTimeoutThrowsRuntime) {
                    throw new IllegalStateException("假 setQueryTimeout 抛运行期异常（模拟代理驱动）");
                }
                return null;
            }
            return objectMethod(proxy, name, args);
        }

        /** Object 三个方法的代理语义（拆出来压低 invoke 的圈复杂度）。 */
        private Object objectMethod(Object proxy, String name, Object[] args) {
            if ("isClosed".equals(name)) {
                return closed;
            }
            if ("toString".equals(name)) {
                return "FakeStatement";
            }
            if ("hashCode".equals(name)) {
                return System.identityHashCode(proxy);
            }
            if ("equals".equals(name)) {
                return proxy == args[0]; // NOPMD CompareObjectsWithEquals 动态代理的 equals 语义即引用比较（与 Proxy 契约一致）
            }
            throw new UnsupportedOperationException("假 Statement 不支持方法: " + name);
        }

        /**
         * 记录「执行了什么 SQL」「执行那一刻标记是否为真」，然后按配置决定成功或抛
         * {@link SQLException}。
         *
         * <p>先记录再抛：这样「失败路径下标记是否仍被置上」也可被断言
         * （本切片的防递归断言必须覆盖失败路径）。</p>
         */
        private void executeQuery(String sql) throws SQLException {
            executedSql.add(sql);
            markedAtExec.add(io.github.boyingliu01.whaleaudit.probe.InternalSqlMarker.isInternalSql());
            statements.add(new FakeStatement(sql, closed));
            if (options.explainThrowsRuntime) {
                throw new IllegalStateException("假 EXPLAIN 抛非 SQLException（模拟驱动缺陷）");
            }
            if (options.explainErrorCode > 0) {
                throw new SQLException("假 EXPLAIN 失败", options.explainSqlState,
                        options.explainErrorCode);
            }
        }
    }

    /** 假 ResultSet 的调用处理器（getMetaData / next / getString(int) / close）。 */
    private static final class ResultSetHandler implements InvocationHandler {

        private final List<Map<String, String>> rows;
        private final List<String> columnNames;
        private int cursor = -1;

        ResultSetHandler(List<Map<String, String>> rows) {
            this.rows = rows;
            this.columnNames = rows.isEmpty()
                    ? Collections.<String>emptyList() : new ArrayList<String>(rows.get(0).keySet());
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("next".equals(name)) {
                cursor++;
                return cursor < rows.size();
            }
            if ("getMetaData".equals(name)) {
                return metaDataProxy(columnNames);
            }
            if ("getString".equals(name)) {
                int index = (Integer) args[0];
                String column = columnNames.get(index - 1);
                return rows.get(cursor).get(column);
            }
            if ("close".equals(name)) {
                return null;
            }
            return objectMethod(proxy, name, args);
        }

        /** Object 三个方法的代理语义（拆出来压低 invoke 的圈复杂度）。 */
        private Object objectMethod(Object proxy, String name, Object[] args) {
            if ("toString".equals(name)) {
                return "FakeResultSet";
            }
            if ("hashCode".equals(name)) {
                return System.identityHashCode(proxy);
            }
            if ("equals".equals(name)) {
                return proxy == args[0]; // NOPMD CompareObjectsWithEquals 动态代理的 equals 语义即引用比较（与 Proxy 契约一致）
            }
            throw new UnsupportedOperationException("假 ResultSet 不支持方法: " + name);
        }
    }

    /** 假 ResultSetMetaData 的调用处理器（getColumnCount / getColumnLabel）。 */
    private static final class MetaDataHandler implements InvocationHandler {

        private final List<String> columnNames;

        MetaDataHandler(List<String> columnNames) {
            this.columnNames = columnNames;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("getColumnCount".equals(name)) {
                return columnNames.size();
            }
            if ("getColumnLabel".equals(name)) {
                return columnNames.get((Integer) args[0] - 1);
            }
            return objectMethod(proxy, name, args);
        }

        /** Object 三个方法的代理语义（拆出来压低 invoke 的圈复杂度）。 */
        private Object objectMethod(Object proxy, String name, Object[] args) {
            if ("toString".equals(name)) {
                return "FakeResultSetMetaData";
            }
            if ("hashCode".equals(name)) {
                return System.identityHashCode(proxy);
            }
            if ("equals".equals(name)) {
                return proxy == args[0]; // NOPMD CompareObjectsWithEquals 动态代理的 equals 语义即引用比较（与 Proxy 契约一致）
            }
            throw new UnsupportedOperationException("假 ResultSetMetaData 不支持方法: " + name);
        }
    }

    /**
     * 假单调时钟：测试用「显式推进」代替 sleep。
     *
     * <p>与 S3 各测试类里的同类略有不同：本切片的退避量级是 30s–5min，
     * 因此这里不提供 {@code advanceBytes} 之类语义模糊的方法，只有
     * {@link #advanceMillis(long)}，单位与退避参数一致，断言里不会出现换算常数。</p>
     */
    static final class FakeNanoClock implements NanoClock {

        private final AtomicReference<Long> nanos = new AtomicReference<Long>(0L);

        @Override
        public long nanoTime() {
            return nanos.get();
        }

        void advanceMillis(long millis) {
            long delta = TimeUnit.MILLISECONDS.toNanos(millis);
            nanos.updateAndGet(current -> current + delta);
        }
    }

    /**
     * 统计型指标钩子：把每次调用记成 {@code "方法名:delta"} 字符串，
     * 便于用 {@code countOf("planSampled")} 这类语义化断言。
     */
    static final class RecordingMetricsSink implements PlanMetricsSink {

        private final List<String> events = Collections.synchronizedList(new ArrayList<String>());

        @Override
        public void planSubmitted(long delta) {
            events.add("planSubmitted:" + delta);
        }

        @Override
        public void planDropped(long delta) {
            events.add("planDropped:" + delta);
        }

        @Override
        public void planEligible(long delta) {
            events.add("planEligible:" + delta);
        }

        @Override
        public void planCacheHit(long delta) {
            events.add("planCacheHit:" + delta);
        }

        @Override
        public void planCacheMiss(long delta) {
            events.add("planCacheMiss:" + delta);
        }

        @Override
        public void planSampled(long delta) {
            events.add("planSampled:" + delta);
        }

        @Override
        public void planSucceeded(long delta) {
            events.add("planSucceeded:" + delta);
        }

        @Override
        public void planFailed(long delta) {
            events.add("planFailed:" + delta);
        }

        @Override
        public void planFailed(PlanCollector.FailureKind kind, long delta) {
            events.add("planFailed[" + kind + "]:" + delta);
        }

        @Override
        public void planCircuitOpen(long delta) {
            events.add("planCircuitOpen:" + delta);
        }

        @Override
        public void planRateLimited(long delta) {
            events.add("planRateLimited:" + delta);
        }

        @Override
        public void planUnsupportedDialect(long delta) {
            events.add("planUnsupportedDialect:" + delta);
        }

        @Override
        public void planNonSelectSkipped(long delta) {
            events.add("planNonSelectSkipped:" + delta);
        }

        @Override
        public void planSqlUnavailable(long delta) {
            events.add("planSqlUnavailable:" + delta);
        }

        @Override
        public void planMultiStatementSkipped(long delta) {
            events.add("planMultiStatementSkipped:" + delta);
        }

        @Override
        public void planDialectMismatch(long delta) {
            events.add("planDialectMismatch:" + delta);
        }

        @Override
        public void planQueryTimeoutInvalid(long delta) {
            events.add("planQueryTimeoutInvalid:" + delta);
        }

        @Override
        public void planQueryTimeoutGuardrailDisabled(long delta) {
            events.add("planQueryTimeoutGuardrailDisabled:" + delta);
        }

        @Override
        public void planFingerprintTableEvicted(long delta) {
            events.add("planFingerprintTableEvicted:" + delta);
        }

        @Override
        public void planFingerprintCountsDiscarded(long delta) {
            events.add("planFingerprintCountsDiscarded:" + delta);
        }

        @Override
        public void planCollectLatency(long millis) {
            events.add("planCollectLatency:" + millis);
        }

        @Override
        public void planDowngraded(long delta) {
            events.add("planDowngraded:" + delta);
        }

        @Override
        public void planRuleViolations(long delta) {
            events.add("planRuleViolations:" + delta);
        }

        /** 某方法被调用时累计的 delta 之和。 */
        long deltaOf(String method) {
            long total = 0L;
            synchronized (events) {
                for (String event : events) {
                    int colon = event.lastIndexOf(':');
                    if (method.equals(event.substring(0, colon))) {
                        total += Long.parseLong(event.substring(colon + 1));
                    }
                }
            }
            return total;
        }

        /** 所有事件的快照（诊断用）。 */
        /** 某一类失败被记录的次数（issue #64 用它断言「参数化」与「采集失败」分开计数）。 */
        int countOf(PlanCollector.FailureKind kind) {
            int n = 0;
            for (String e : events) {
                if (e.startsWith("planFailed[" + kind + "]:")) {
                    n++;
                }
            }
            return n;
        }

        List<String> events() {
            return new ArrayList<String>(events);
        }
    }

    /** 条件接口（避免用 {@code Supplier<Boolean} 带来不必要的装箱语义歧义）。 */
    interface BooleanCondition {
        boolean evaluate();
    }
}

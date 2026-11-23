package io.github.boyingliu01.whaleaudit.bench;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLStatement;
import io.github.boyingliu01.whaleaudit.sql.SqlComplexityScanner;
import io.github.boyingliu01.whaleaudit.sql.SqlParser;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * SQL 解析基准：审计主路径的最大单项 CPU 成本。
 *
 * <p>每次调用都解析同一条 SQL，测量的是「模板重复出现时仍要付的解析钱」——
 * 现有 TemplateCache 只缓存结论，不缓存 AST，所以这条路径在启用态是每语句必付。
 * 结果按方言 × 语句形态分层，用于判断哪类 SQL 把 p99 拉高。</p>
 *
 * <p>{@code scanSimple} / {@code scanLongLegal} 测的是解析前规模预检（D-07 / issue #50）的固定开销：
 * 它排在负缓存之前，是每条 SQL 都要付的一步。</p>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
public class ParseBenchmark {

    /** 与默认配置（D-07 / #50）一致：256 KiB / 10,000 项 / 200 层。 */
    private static final int DEFAULT_MAX_BYTES = 262144;
    private static final int DEFAULT_MAX_TERMS = 10000;
    private static final int DEFAULT_MAX_DEPTH = 200;

    @Param({"mysql", "postgresql"})
    public String dialect;

    @Param({"simple", "join", "insert", "subquery"})
    public String shape;

    private DbType dbType;
    private String sql;
    private String simpleSql;
    private String longLegalSql;

    @Setup(Level.Trial)
    public void setup() {
        dbType = SqlFixtures.dbType(dialect);
        sql = SqlFixtures.byShape(shape);
        simpleSql = SqlFixtures.byShape("simple");
        StringBuilder longLegal = new StringBuilder("SELECT id FROM orders WHERE status = 'PAID'");
        for (int i = 0; i < 20; i++) {
            longLegal.append(" OR id = ").append(i);
        }
        longLegalSql = longLegal.toString();
    }

    @Benchmark
    public List<SQLStatement> parse() throws Exception {
        return SqlParser.parse(sql, dbType).getStatements();
    }

    /**
     * 解析前规模预检（D-07 / issue #50）本身的钱。
     *
     * <p>它现在是<b>每条 SQL 必付</b>的一步：负缓存之前、解析器之前。所以必须证明
     * 对正常 SQL 可忽略，否则「加了保护」会变成「给主路径加税」。两个采样点：
     * 普通语句（字节闸一过即返），以及「合法但扫描必须走到底」的 20 个 OR 项语句。</p>
     */
    @Benchmark
    public Object scanSimple() {
        return SqlComplexityScanner.check(simpleSql, DEFAULT_MAX_BYTES, DEFAULT_MAX_TERMS, DEFAULT_MAX_DEPTH);
    }

    /**
     * 扫描走到底的代价：20 个 OR 项远低于阈值，所以 {@code scan()} 会逐字符扫完。
     *
     * <p>这一格是主路径的真实上限——正常 SQL 的长度量级就在几十到几百字节，
     * 而「长到需要全量扫描」的语句已经离阈值不远，届时解析器本身才是更大的开销。</p>
     */
    @Benchmark
    public Object scanLongLegal() {
        return SqlComplexityScanner.check(longLegalSql, DEFAULT_MAX_BYTES, DEFAULT_MAX_TERMS, DEFAULT_MAX_DEPTH);
    }
}

package io.github.boyingliu01.whaleaudit.bench;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLStatement;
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
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
public class ParseBenchmark {

    @Param({"mysql", "postgresql"})
    public String dialect;

    @Param({"simple", "join", "insert", "subquery"})
    public String shape;

    private DbType dbType;
    private String sql;

    @Setup(Level.Trial)
    public void setup() {
        dbType = SqlFixtures.dbType(dialect);
        sql = SqlFixtures.byShape(shape);
    }

    @Benchmark
    public List<SQLStatement> parse() throws Exception {
        return SqlParser.parse(sql, dbType).getStatements();
    }
}

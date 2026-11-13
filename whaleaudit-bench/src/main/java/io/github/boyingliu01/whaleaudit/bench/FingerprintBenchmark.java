package io.github.boyingliu01.whaleaudit.bench;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLDialect;
import com.alibaba.druid.sql.ast.SQLStatement;
import io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprints;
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

import java.util.concurrent.TimeUnit;

/**
 * 指纹与负缓存键基准。
 *
 * <p>三个方法对应三条真实调用路径：</p>
 * <ul>
 *   <li>{@code parseAndParameterize}：Filter 正常路径——解析一次，再对 AST 参数化；</li>
 *   <li>{@code parameterizeString}：库的字符串入口，内部会重新解析（部分调用方直接用它）；</li>
 *   <li>{@code sha256Hex}：负缓存键，只做 SHA-256，不含解析。</li>
 * </ul>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
public class FingerprintBenchmark {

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
    public String parseAndParameterize() throws Exception {
        SQLStatement stmt = SqlParser.parseSingleStatement(sql, dbType);
        return SqlFingerprints.parameterize(stmt, dbType);
    }

    @Benchmark
    public String parameterizeString() {
        return SqlFingerprints.parameterize(sql, dbType);
    }

    @Benchmark
    public String sha256Hex() {
        return SqlFingerprints.sha256Hex(sql);
    }

    /**
     * 归因项：参数化的主要固定成本来自 Druid 的 {@link SQLDialect#of(DbType)}。
     * 1.2.25 每次调用都会重新读取 dialect.properties 与 5 个关键字资源文件；
     * 1.2.28 起改为 computeIfAbsent 缓存。单独测这一项，避免把「Druid 版本差异」
     * 误读成「whaleAudit 自身变慢/变快」。
     */
    @Benchmark
    public SQLDialect dialectOf() {
        return SQLDialect.of(dbType);
    }
}

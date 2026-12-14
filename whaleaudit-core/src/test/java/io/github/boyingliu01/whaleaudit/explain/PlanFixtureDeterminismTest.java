package io.github.boyingliu01.whaleaudit.explain;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 执行计划夹具的**确定性**守卫（issue #23）。
 *
 * <h3>为什么需要它</h3>
 * <p>{@code plan-cte-scan.json} 曾经的谓词是 {@code created_at > now() - interval '1 day'}。
 * {@code now()} 随真实时间走，于是同一份夹具在不同日子采集出的 {@code Plan Rows}
 * 不同（Phase C 记录过 1600 → 1400 → 285）。它不会让测试变红——测试断言的是
 * {@code Node Type}，而 {@code Plan Rows} 只是漂移——但它让「这份夹具代表什么」
 * 随时间静默变化，也让基于它的性能对比失去可比性。</p>
 *
 * <h3>被禁止的是什么</h3>
 * <p>不是「所有时间函数」：{@code date_trunc('day', '2026-10-20'::timestamp)} 这类
 * 对**字面量**做运算的写法是确定的，应当允许。被禁的是**读取当前时刻**的函数
 * （{@code now()} / {@code CURRENT_TIMESTAMP} / {@code clock_timestamp()} 等），
 * 它们让夹具的取值依赖运行时刻。</p>
 */
@DisplayName("执行计划夹具不依赖当前时刻（issue #23）")
class PlanFixtureDeterminismTest {

    /** 读取「当前时刻」的表式/函数名（不含对字面量运算的确定性函数）。 */
    private static final String[] NON_DETERMINISTIC = {
        "now()", "current_timestamp", "clock_timestamp()", "statement_timestamp()",
        "transaction_timestamp()", "localtimestamp", "current_date", "curdate()",
        "current_time", "curtime()", "sysdate()", "unix_timestamp()",
    };

    @Test
    @DisplayName("★ 所有 pg 夹具都不含读取当前时刻的谓词")
    void fixturesDoNotReadTheCurrentInstant() throws IOException {
        List<String> offenders = new ArrayList<String>();
        try (Stream<Path> files = Files.list(fixtureDir())) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".json"))::iterator) {
                String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8)
                        .toLowerCase(java.util.Locale.ROOT);
                for (String token : NON_DETERMINISTIC) {
                    if (text.contains(token)) {
                        offenders.add(file.getFileName() + " 含 " + token);
                    }
                }
            }
        }
        assertThat(offenders)
                .as("夹具里的当前时刻函数会让 Plan Rows 随采集日期漂移，"
                        + "使「这份夹具代表什么」静默变化；改用固定时间戳字面量")
                .isEmpty();
    }

    @Test
    @DisplayName("CTE 夹具保留 Index Scan + CTE Scan（重采样不得换掉被覆盖的形态）")
    void cteFixtureStillCoversBothNodeTypes() throws IOException {
        String text = new String(
                Files.readAllBytes(fixtureDir().resolve("plan-cte-scan.json")),
                StandardCharsets.UTF_8);
        // issue #23 的一个陷阱：把 now() 换成「覆盖全表」的固定值，可复现了，
        // 但计划会从 Index Scan 变成 Seq Scan——夹具不再覆盖它原本的形态。
        assertThat(text).as("这份夹具的用途就是覆盖 CTE Scan 下的子计划访问")
                .contains("CTE Scan").contains("Index Scan");
    }

    private static Path fixtureDir() {
        Path dir = Paths.get("").toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve("whaleaudit-core/src/test/resources/fixtures/pg");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            dir = dir.getParent();
        }
        throw new AssertionError("未找到 pg 夹具目录");
    }
}

package io.github.boyingliu01.whaleaudit.gate;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 真实 PG 验证清单的可执行性守卫（AC-021 / AC-022）。
 *
 * <p>清单是<b>唯一</b>能回答「真实 PostgreSQL 上到底发生了什么」的载体。
 * 它一旦腐化，后果比「没有清单」更糟：使用者会以为 PG 支持已被真机验证过。
 * 因此这里把清单的<b>结构约定</b>钉死：</p>
 * <ul>
 *   <li><b>P0 恰好九项</b>——少一项，说明某个决定性维度被漏检；多一项，说明分级口径漂移。
 *       九项分别是：JSON 采集、权限、超时、Seq Scan 阈值、索引证据、连接归还、
 *       dollar-quote、RETURNING、大计划规模观测。</li>
 *   <li><b>每项含「命令」与「预期」两列且非空</b>——「预期」不写出来，等于没有判定标准，
 *       执行人只能凭感觉说「通过」。</li>
 *   <li><b>每项的状态显式标注</b>：要么「已执行」，要么「未执行」。
 *       没标状态会被读成「已执行」，这正是最危险的误读。</li>
 *   <li><b>夹具来源表含五要素</b>（文件 / 大版本 / 采集语句 / 采集命令 / 日期），
 *       且合成夹具显式标注——把生成器产物当成 PG 契约是本项目踩过的坑。</li>
 *   <li><b>字段级复核口径在场</b>：整份 JSON 逐字节相等不是可用的复核标准
 *       （优化器估算天然会漂），必须写明哪些字段精确相等、哪些同量级即可。</li>
 * </ul>
 */
@DisplayName("真实 PG 验证清单守卫（P0 九项 / 命令+预期 / 夹具来源 / 复核口径）")
class PostgresChecklistConsistencyTest {

    private static final String CHECKLIST_RELATIVE = "docs/验证清单-真实PG-2026-10-31.md";

    /** P0 项数：少一项 = 某个决定性维度被漏检；多一项 = 分级口径漂移。 */
    private static final int P0_ITEM_COUNT = 9;

    /** 清单总项数下限（REQ-010 要求「至少 18 项」）。 */
    private static final int MIN_TOTAL_ITEM_COUNT = 18;

    /** P0 必须覆盖的九个主题（关键词出现在「检查项」列里）。 */
    private static final String[] P0_TOPICS = {
            "JSON", "权限", "超时", "Seq Scan", "索引", "连接", "dollar-quote", "RETURNING", "规模"
    };

    /** 夹具来源表必须登记的五要素。 */
    private static final String[] PROVENANCE_COLUMNS = {
            "文件", "PostgreSQL 大版本", "采集语句", "采集命令", "日期"
    };

    /** 字段级复核口径必须点名的字段。 */
    private static final String[] REVIEW_FIELDS = {
            "Node Type", "Index Name", "Index Cond", "Plan Rows", "ANALYZE"
    };

    @Test
    @DisplayName("P0 恰好九项，每项含非空的「命令」与「预期」两列")
    void p0SectionHasNineItemsWithCommandAndExpectation() throws IOException {
        List<String[]> p0 = p0Rows();

        assertThat(p0)
                .as("P0 必须恰好 %d 项（AC-022：JSON 采集/权限/超时/Seq Scan 阈值/索引证据/连接归还/dollar-quote/RETURNING/大计划规模观测）",
                        P0_ITEM_COUNT)
                .hasSize(P0_ITEM_COUNT);

        for (String[] row : p0) {
            String id = row[0];
            assertThat(row).as("P0 行必须至少 6 列（编号/检查项/命令/预期/状态/执行人）").hasSizeGreaterThanOrEqualTo(6);
            assertThat(row[2]).as("%s 的「命令」列不得为空（没有命令 = 不可执行）", id).isNotBlank();
            assertThat(row[3]).as("%s 的「预期」列不得为空（没有预期 = 没有判定标准）", id).isNotBlank();
            assertThat(row[4]).as("%s 的「状态」列不得为空（空状态会被读成「已执行」）", id).isNotBlank();
        }
    }

    @Test
    @DisplayName("P0 九项覆盖规定主题，且状态显式标注「已执行」或「未执行」")
    void p0TopicsCoveredAndStatusExplicit() throws IOException {
        List<String[]> p0 = p0Rows();

        for (String topic : P0_TOPICS) {
            List<String> items = p0.stream().map(row -> row[1]).collect(Collectors.toList());
            assertThat(items)
                    .as("P0 必须覆盖主题「%s」", topic)
                    .anyMatch(item -> item.contains(topic));
        }

        for (String[] row : p0) {
            String status = row[4];
            assertThat(status.contains("已执行") || status.contains("未执行"))
                    .as("%s 的状态必须显式写明「已执行」或「未执行」，实际为「%s」", row[0], status)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("总项数不少于 18，未执行项显式标注「未执行」")
    void totalItemCountMeetsFloorAndUnexecutedItemsAreMarked() throws IOException {
        List<String[]> items = rowsOf(lines().stream()
                .filter(PostgresChecklistConsistencyTest::isItemRow)
                .collect(Collectors.toList()));

        assertThat(items)
                .as("清单总项数不得少于 %d 项（REQ-010）", MIN_TOTAL_ITEM_COUNT)
                .hasSizeGreaterThanOrEqualTo(MIN_TOTAL_ITEM_COUNT);

        for (String[] row : items) {
            String status = row[4];
            boolean executed = status.contains("已执行");
            boolean notExecuted = status.contains("未执行");
            assertThat(executed || notExecuted)
                    .as("%s 的状态必须显式写明「已执行」或「未执行」，实际为「%s」", row[0], status)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("夹具来源表登记五要素，合成夹具显式标注")
    void fixtureProvenanceTableIsComplete() throws IOException {
        List<String> all = lines();

        String header = all.stream()
                .filter(line -> line.startsWith("| 文件"))
                .findFirst()
                .orElse(null);
        assertThat(header)
                .as("清单必须含夹具来源表（表头以「| 文件」开头）")
                .isNotNull();
        for (String column : PROVENANCE_COLUMNS) {
            assertThat(header)
                    .as("夹具来源表必须登记「%s」列", column)
                    .contains(column);
        }

        List<String[]> fixtures = rowsOf(sectionLines("### 5.1 来源表").stream()
                .filter(line -> line.startsWith("| `plan-"))
                .collect(Collectors.toList()));
        assertThat(fixtures)
                .as("夹具来源表至少登记 6 份真实夹具 + 1 份合成夹具")
                .hasSizeGreaterThanOrEqualTo(7);

        assertThat(fixtures)
                .as("合成夹具 plan-60-nodes.json 必须显式标注来源类型为「合成」（不得混进真实采集）")
                .anySatisfy(row -> {
                    assertThat(row[0]).contains("plan-60-nodes.json");
                    assertThat(String.join(" ", row)).contains("合成");
                });
    }

    @Test
    @DisplayName("字段级复核口径点名了必须精确比对的字段")
    void fieldLevelReviewCriteriaArePresent() throws IOException {
        String doc = doc();
        for (String field : REVIEW_FIELDS) {
            assertThat(doc)
                    .as("字段级复核口径必须点名「%s」（否则复核人只能整份 JSON 比对，估算漂移会误判失败）", field)
                    .contains(field);
        }
        assertThat(doc)
                .as("复核口径必须给出同量级容忍阈值（当前口径 max/min ≤ 5.0）")
                .contains("5.0");
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** P0 行（编号列以 P0- 开头的表格行）。 */
    private static List<String[]> p0Rows() throws IOException {
        return rowsOf(lines().stream()
                .filter(PostgresChecklistConsistencyTest::isItemRow)
                .filter(line -> line.startsWith("| P0-"))
                .collect(Collectors.toList()));
    }

    /**
     * 是否是清单条目行：首格<b>恰好</b>是编号（{@code P0-1} / {@code P1-10} 形态）。
     *
     * <p>刻意收紧：说明性表格里也会出现 {@code | P1-3 真实 JMX 读数 | …} 这类以编号开头的行，
     * 但它只有三列、不是清单条目。宽松匹配会把说明表当成清单项，
     * 断言随之在错误的行上取值。</p>
     */
    private static boolean isItemRow(String line) {
        return line.matches("\\| P[01]-\\d+ \\|.*");
    }

    /** 解析 Markdown 表格行：去首尾竖线，按竖线切分，逐格 trim。 */
    private static List<String[]> rowsOf(List<String> lines) {
        List<String[]> rows = new ArrayList<>();
        for (String line : lines) {
            String body = line.trim();
            if (body.startsWith("|")) {
                body = body.substring(1);
            }
            if (body.endsWith("|")) {
                body = body.substring(0, body.length() - 1);
            }
            String[] cells = body.split("\\|", -1);
            for (int i = 0; i < cells.length; i++) {
                cells[i] = cells[i].trim();
            }
            rows.add(cells);
        }
        return rows;
    }

    /**
     * 文档全文按行切分。
     *
     * <p>刻意用 {@code split("\\R")} 而非 {@code String.lines()}：后者是 Java 11 才有的 API，
     * 而本模块编译目标是 Java 8（{@code release=8}）。</p>
     */
    private static List<String> lines() throws IOException {
        return Arrays.asList(doc().split("\\R"));
    }

    /**
     * 取某个小节内的行：从标题行之后开始，到下一个 {@code ###} 标题之前结束。
     *
     * <p>用于把「来源表」与「复核结果表」区分开——两处都以 {@code | `plan-} 开头，
     * 不限定小节就会把复核结果误当成来源登记。</p>
     */
    private static List<String> sectionLines(String heading) throws IOException {
        List<String> all = lines();
        int start = -1;
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).startsWith(heading)) {
                start = i + 1;
                break;
            }
        }
        assertThat(start)
                .as("清单必须含小节「%s」", heading)
                .isNotEqualTo(-1);
        List<String> section = new ArrayList<>();
        for (int i = start; i < all.size(); i++) {
            if (all.get(i).startsWith("###")) {
                break;
            }
            section.add(all.get(i));
        }
        return section;
    }

    private static String doc() throws IOException {
        Path path = resolveRepoRoot().resolve(Paths.get(CHECKLIST_RELATIVE));
        assertThat(Files.isRegularFile(path))
                .as("真实 PG 验证清单必须存在：%s", CHECKLIST_RELATIVE)
                .isTrue();
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    /** 自当前工作目录向上找仓库根（同时含 whaleaudit-core 与 whaleaudit-demo）。 */
    private static Path resolveRepoRoot() {
        Path start = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        Path dir = start;
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("whaleaudit-core"))
                    && Files.isDirectory(dir.resolve("whaleaudit-demo"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new AssertionError("repo-root 解析失败：自 " + start
                + " 向上未找到同时含 whaleaudit-core 与 whaleaudit-demo 的祖先目录");
    }
}

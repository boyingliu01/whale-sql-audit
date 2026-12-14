package io.github.boyingliu01.whaleaudit.attribution;

// @no-test-required: 本文件自身即测试，无需配套测试类
import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import io.github.boyingliu01.whaleaudit.fingerprint.SqlFingerprints;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MySQL 染色的<b>金样护栏</b>：把「MySQL 侧不随 PostgreSQL 锚点改动」这件事
 * 固化成一张可逐行核对的矩阵（E-01）。
 *
 * <h3>一、它防的是什么</h3>
 * <p>PostgreSQL 走锚点语义（标记插在尾分号之前 / 尾部注释之前），
 * MySQL/MariaDB 保持 0.6.x 的「追加到末尾」语义。这条方言门（{@code usesAnchoredSemantics}）
 * 存在的唯一理由是 INV-1：既有方言发往数据库的 SQL 文本必须逐字不变。</p>
 * <p>方言门一旦被误删，MySQL 用户拿到的 SQL 字节序列就会变——而这正是
 * 「MySQL 零回归」这条发布硬约束要拦的事。本类就是拦它的护栏：
 * 每种下游常见的 SQL 形态都锁死一份<b>逐字</b>期望值，
 * 任何人把 MySQL 改到锚点语义，这些断言立刻变红。</p>
 *
 * <h3>二、矩阵覆盖了哪些形态</h3>
 * <p>覆盖的是「SQL 尾部长什么样」这一维——标记落点只取决于尾部形态，
 * 覆盖完整了，落点就没有未测的角落：</p>
 * <ul>
 *   <li>无尾饰 / 尾分号 / 尾行注释 / 尾块注释（单要素）；</li>
 *   <li>尾分号 + 尾注释（双要素）；</li>
 *   <li>分号出现在<b>字符串字面量</b> / <b>块注释</b> / <b>行注释</b>里
 *       （分号是数据或装饰，不是语句分隔符）；</li>
 *   <li>尾随空白（尾分号 + 空格、尾分号 + 尾注释 + 换行）；</li>
 *   <li>尾块注释内含 {@code --}（块注释里的 {@code --} 不是行注释）；</li>
 *   <li>多行 SQL（标记落在<b>整个文本</b>末尾，不是最后一行末尾）；
 *       尾分号 + 尾块注释 + 换行；多行 SQL + 尾分号。</li>
 * </ul>
 *
 * <p>另有几类形态<b>不进矩阵</b>，各有理由，各自有单独用例覆盖：</p>
 * <ul>
 *   <li>{@code #} 行注释：MySQL 专有（PostgreSQL 里它根本不是注释，同一形态两侧不可比）；</li>
 *   <li>反引号标识符：MySQL 专有语法，PG 侧<b>解析不了</b>（不是「能解析但落点不同」），
 *       方言门断言在它上面没有意义；</li>
 *   <li>{@code --x}（{@code --} 后不跟空白）：在 MySQL 里是减号减号，
 *       属于判定口径本身的用例，不属于落点矩阵。</li>
 * </ul>
 *
 * <p>还有一类形态<b>根本不会被染色</b>：{@code --} 后跟 DEL(0x7F)、未闭合块注释——
 * Druid 1.2.25 解析不了，fail-open 使业务 SQL 逐字返回。这类单独断言，
 * 因为「标记落点」在它们身上<b>不成立</b>：没有标记。</p>
 *
 * <h3>三、每行锁住四件事</h3>
 * <ol>
 *   <li><b>逐字输出</b>：期望值写成字面量，不是用公式算出来的——
 *       用公式就变成「实现自己证明自己」；</li>
 *   <li><b>幂等</b>：染完再染一次，文本不变；</li>
 *   <li><b>仍是单条语句</b>：Druid 解析出的语句数恒为 1；</li>
 *   <li><b>方言门确实在分叉</b>：锚点会移位的形态上，MySQL 与 PG 的输出必须不同。</li>
 * </ol>
 *
 * <p>另外单独有一条断言锁住 <b>MariaDB</b>：INV-1 覆盖的是「MySQL/MariaDB」两个方言，
 * 而方言门一旦被写成「非 MySQL 即锚点语义」，MariaDB 就会在无人察觉的情况下被改掉——
 * 矩阵里只有 mysql 行的话，这条改动不会被任何断言抓住。</p>
 *
 * <h3>四、矩阵同时暴露了一个已知缺陷</h3>
 * <p>标记「追加到末尾」在<b>尾部是行注释</b>时会落在行注释内部：
 * 数据库侧（慢日志）根本看不到归因，表现为「配了染色但慢日志里找不到标记」。
 * 这是已登记的缺陷（仓库 issue #15），修复它属于 0.6.x 行为变更，需独立变更评审。
 * 本类把该事实<b>显式断言出来</b>（{@code swallowedByLineComment} 列），
 * 而不是让它藏在一句「标记拼在末尾」的描述里：将来修它时，
 * 这几行断言会一起变红，改动因此是显式且可评审的。</p>
 */
@DisplayName("MySQL 染色金样矩阵（E-01：锚点改动不得影响既有方言）")
class MySqlMarkingGoldenTest {

    private static final Attribution DAO = Attribution.of("com.x.OrderDao", "findByUser");

    /** 本工具注入的标记全文。 */
    private static final String MARK = "/* whaleAudit: com.x.OrderDao#findByUser */";

    /**
     * DEL(0x7F)：ASCII 里的删除控制字符。
     *
     * <p>写成常量而不是 {@code "\\u007F"} 字面量——源码里的 Unicode 转义会被
     * Checkstyle 的 {@code AvoidEscapedUnicodeCharacters} 拦下，而且转义形式在
     * 肉眼阅读时完全看不出那个字符是 DEL。</p>
     */
    private static final String DEL = String.valueOf((char) 0x7F);

    private static SqlMarking mysqlMarking() {
        return new SqlMarking(true, false,
                Collections.singletonList(DbType.mysql), 200, null);
    }

    private static SqlMarking pgMarking() {
        return new SqlMarking(true, false,
                Collections.singletonList(DbType.postgresql), 200, null);
    }

    /** 覆盖矩阵：尾部形态 × MySQL 逐字期望输出。 */
    /**
     * 金样矩阵：15 条逐字用例。拆成三组是为了单函数不超过 50 行，
     * 分组依据是「尾饰形态」——无尾饰/单尾饰、组合与多行、分号藏在字面量或注释里。
     */
    private static List<Row> matrix() {
        List<Row> all = new ArrayList<Row>();
        all.addAll(trailingDecorationCases());
        all.addAll(combinedOrMultilineCases());
        all.addAll(semicolonInsideLiteralOrCommentCases());
        all.addAll(issue40GapCases());
        return all;
    }

    /**
     * issue #40 补齐的三类形态：纯尾随空白、多语句、未闭合块注释。
     *
     * <p><b>为什么现在才登记</b>：三者中有两类的语义此前已有专门用例覆盖
     * （多语句见 {@code SqlMarkingTest} 与 {@code SqlMarkingAnchorTest}；
     * 未闭合块注释见 {@code unparsableSqlIsReturnedVerbatim}），但**没有以矩阵行的形式**
     * 登记，导致「金样矩阵覆盖了哪些形态」这件事口径不统一。这里补上是为了让矩阵
     * 成为形态覆盖的唯一清单，而不是「矩阵 + 散落的专门用例」两处维护。</p>
     *
     * <p><b>expected 是人工确认的</b>，不是「跑出来是什么就写什么」：
     * <ul>
     *   <li>纯尾随空白：标记追加在空白之后（{@code ...orders  /* mark *\/}）。
     *       数据库对 {@code ... orders /* c *\/} 与 {@code ... orders  /* c *\/} 等价，
     *       保留原空白比改写 SQL 更安全——审计不得改动业务语句的字节。</li>
     *   <li>多语句：**不染色**，SQL 原样返回。只给其中一条加注释会改变语义。</li>
     *   <li>未闭合块注释：解析失败 → 同样**不染色**（fail-open 的保守方向）。</li>
     * </ul></p>
     */
    private static List<Row> issue40GapCases() {
        return Arrays.asList(
new Row("纯尾随空白（无尾分号）",
                        "SELECT id FROM orders  ",
                        "SELECT id FROM orders  ",
                        "SELECT id FROM orders  " + MARK,
                        false, false),
new Row("纯尾随换行",
                        "SELECT id FROM orders\n",
                        "SELECT id FROM orders\n",
                        "SELECT id FROM orders\n" + MARK,
                        false, false),
new Row("多语句（不染色，原样返回）",
                        "SELECT id FROM a; SELECT id FROM b",
                        "SELECT id FROM a; SELECT id FROM b",
                        "SELECT id FROM a; SELECT id FROM b",
                        false, false, false),
new Row("未闭合块注释（不染色，原样返回）",
                        "SELECT id FROM orders /* unclosed",
                        "SELECT id FROM orders /* unclosed",
                        "SELECT id FROM orders /* unclosed",
                        false, false, false));
    }

    private static List<Row> trailingDecorationCases() {
        return Arrays.asList(
new Row("无尾饰",
                        "SELECT id FROM orders",
                        "SELECT id FROM orders WHERE user_id = ?",
                        "SELECT id FROM orders" + MARK,
                        false, false),
new Row("尾分号",
                        "SELECT id FROM orders;",
                        "SELECT id FROM orders WHERE user_id = ?;",
                        "SELECT id FROM orders;" + MARK,
                        true, false),
new Row("尾行注释",
                        "SELECT id FROM orders -- note",
                        "SELECT id FROM orders WHERE user_id = ? -- note",
                        "SELECT id FROM orders -- note" + MARK,
                        true, true),
new Row("尾块注释",
                        "SELECT id FROM orders /* c */",
                        "SELECT id FROM orders WHERE user_id = ? /* c */",
                        "SELECT id FROM orders /* c */" + MARK,
                        true, false));
    }

    private static List<Row> combinedOrMultilineCases() {
        return Arrays.asList(
new Row("尾分号 + 尾行注释",
                        "SELECT id FROM orders; -- note",
                        "SELECT id FROM orders WHERE user_id = ?; -- note",
                        "SELECT id FROM orders; -- note" + MARK,
                        true, true),
new Row("尾分号 + 尾块注释",
                        "SELECT id FROM orders; /* c */",
                        "SELECT id FROM orders WHERE user_id = ?; /* c */",
                        "SELECT id FROM orders; /* c */" + MARK,
                        true, false),
new Row("尾分号 + 尾随空白",
                        "SELECT id FROM orders;  ",
                        "SELECT id FROM orders WHERE user_id = ?;  ",
                        "SELECT id FROM orders;  " + MARK,
                        true, false),
new Row("尾分号 + 尾注释 + 换行",
                        "SELECT id FROM orders; -- note\n",
                        "SELECT id FROM orders WHERE user_id = ?; -- note\n",
                        "SELECT id FROM orders; -- note\n" + MARK,
                        true, false),
new Row("尾块注释内含 --",
                        "SELECT id FROM orders /* -- c */",
                        "SELECT id FROM orders WHERE user_id = ? /* -- c */",
                        "SELECT id FROM orders /* -- c */" + MARK,
                        true, false),
new Row("多行 SQL",
                        "SELECT id\nFROM orders",
                        "SELECT id\nFROM orders WHERE user_id = ?",
                        "SELECT id\nFROM orders" + MARK,
                        false, false),
new Row("尾分号 + 尾块注释 + 换行",
                        "SELECT id FROM orders; /* c */\n",
                        "SELECT id FROM orders WHERE user_id = ?; /* c */\n",
                        "SELECT id FROM orders; /* c */\n" + MARK,
                        true, false),
new Row("多行 SQL + 尾分号",
                        "SELECT id\nFROM orders;",
                        "SELECT id\nFROM orders WHERE user_id = ?;",
                        "SELECT id\nFROM orders;" + MARK,
                        true, false));
    }

    private static List<Row> semicolonInsideLiteralOrCommentCases() {
        return Arrays.asList(
new Row("分号在字符串字面量里",
                        "SELECT ';' FROM orders",
                        "SELECT ';' FROM orders WHERE user_id = ?",
                        "SELECT ';' FROM orders" + MARK,
                        false, false),
new Row("分号在块注释里",
                        "SELECT id FROM orders /* ; */",
                        "SELECT id FROM orders WHERE user_id = ? /* ; */",
                        "SELECT id FROM orders /* ; */" + MARK,
                        true, false),
new Row("分号在行注释里",
                        "SELECT id FROM orders -- ;",
                        "SELECT id FROM orders WHERE user_id = ? -- ;",
                        "SELECT id FROM orders -- ;" + MARK,
                        true, true));
    }

    @Test
    @DisplayName("MySQL 侧输出逐字等于金样（标记恒追加在末尾）")
    void mysqlOutputMatchesGolden() {
        for (Row row : matrix()) {
            assertThat(mysqlMarking().apply(row.sql, DAO, DbType.mysql))
                    .as("MySQL 染色输出（形态：%s）", row.shape)
                    .isEqualTo(row.expected);
        }
    }

    @Test
    @DisplayName("MySQL 侧染色幂等：再染一次文本不变")
    void mysqlMarkingIsIdempotent() {
        for (Row row : matrix()) {
            SqlMarking marking = mysqlMarking();
            String once = marking.apply(row.sql, DAO, DbType.mysql);
            assertThat(marking.apply(once, DAO, DbType.mysql))
                    .as("MySQL 染色幂等（形态：%s）", row.shape)
                    .isEqualTo(once);
        }
    }

    @Test
    @DisplayName("MySQL 侧染色后仍是单条语句")
    void mysqlMarkedSqlIsStillOneStatement() {
        for (Row row : matrix()) {
            if (!row.marked) {
                continue; // 多语句 / 不可解析：刻意不染色，本断言不适用（见 Row.marked）
            }
            String marked = mysqlMarking().apply(row.sql, DAO, DbType.mysql);
            assertThat(SQLUtils.parseStatements(marked, DbType.mysql))
                    .as("染色后应是单条语句（形态：%s）", row.shape)
                    .hasSize(1);
        }
    }

    /**
     * 方言门真的在起作用：凡锚点规则会把标记放到别处的形态，
     * MySQL 与 PG 的输出必须<b>不同</b>。
     *
     * <p>这一条是整个护栏的关键。若两者输出相同，就说明「MySQL 保持旧语义」
     * 这件事没有被真正锁住——将来有人把方言门删掉、把锚点语义全局打开，
     * 前面几条断言里至少有一半仍然会绿。</p>
     */
    @Test
    @DisplayName("方言门在起作用：锚点会移位的形态上 MySQL 与 PG 输出不同")
    void dialectGateActuallyDiverges() {
        for (Row row : matrix()) {
            String mysqlOut = mysqlMarking().apply(row.sql, DAO, DbType.mysql);
            String pgOut = pgMarking().apply(row.sql, DAO, DbType.postgresql);
            assertThat(mysqlOut.equals(pgOut))
                    .as("形态「%s」：锚点是否移位（true=MySQL 与 PG 输出应不同）", row.shape)
                    .isEqualTo(!row.anchorMoves);
        }
    }

    /**
     * 尾部是行注释时，标记落在注释内部——数据库侧看不到归因。
     *
     * <p>这是已登记的缺陷（仓库 issue #15），本断言把它<b>钉成事实</b>而不是留在描述里：
     * 将来修它时这几行会变红，改动因此是显式且可评审的。</p>
     *
     * <p>判定口径：标记恒在文本末尾，故它落在<b>最后一行</b>；
     * 若最后一行在标记之前出现一个<b>真正的</b>行注释起始符，标记就在该行注释内部。
     * 「真正的」三个字不能省——块注释里的 {@code --} 不是行注释
     * （形态「尾块注释内含 --」就是这种情形），用「出现 -- 就吞」的粗口径会把它判反。</p>
     */
    @Test
    @DisplayName("尾部行注释会吞掉标记（已知缺陷 #15，事实被钉住）")
    void trailingLineCommentSwallowsMarker() {
        for (Row row : matrix()) {
            String marked = mysqlMarking().apply(row.sql, DAO, DbType.mysql);
            String lastLine = marked.substring(marked.lastIndexOf('\n') + 1);
            assertThat(markerIsInsideLineComment(lastLine))
                    .as("标记是否落在尾部行注释内（形态：%s）", row.shape)
                    .isEqualTo(row.swallowedByLineComment);
        }
    }

    /**
     * PG 侧的反向保护：尾部是行注释时，锚点把标记放在<b>注释之前</b>，因此标记<b>不在</b>注释内。
     *
     * <p>为什么这条必须单独写：{@link #trailingLineCommentSwallowsMarker()} 只断言
     * MySQL 侧「标记被吞」，它<b>完全不涉及</b> PG 侧。而方言门真正要守住的是
     * 「PG 的锚点语义把标记放到注释之前，数据库侧能看到归因」。
     * 若将来有人把 PG 侧的锚点退化回「也追加到末尾」，
     * 上面那条断言<b>照样全绿</b>——它只看 MySQL 侧；
     * 只有这条断言会变红。</p>
     *
     * <p>判定方式与 MySQL 侧同口径：标记恒在文本末尾，
     * 取最后一行看它前面有没有真正的行注释起始符。
     * PG 侧标记落在行注释<b>之前</b>，因此最后一行以行注释起始符结尾、
     * 标记<b>不在</b>其内部。</p>
     */
    @Test
    @DisplayName("PG 侧锚点把标记放在尾注释之前：标记不落在行注释内（方言门反向保护）")
    void pgAnchorKeepsMarkerOutsideTrailingLineComment() {
        for (Row row : matrix()) {
            if (!row.swallowedByLineComment) {
                // MySQL 侧本来就没被吞的形态，PG 侧自然也无从谈起；只断言有意义的那些。
                continue;
            }
            String pgMarked = pgMarking().apply(row.sql, DAO, DbType.postgresql);
            assertThat(pgMarked)
                    .as("PG 侧标记落在尾注释之前，形态「%s」不应与 MySQL 侧逐字相同", row.shape)
                    .isNotEqualTo(mysqlMarking().apply(row.sql, DAO, DbType.mysql));
            String lastLine = pgMarked.substring(pgMarked.lastIndexOf('\n') + 1);
            assertThat(markerIsInsideLineComment(lastLine))
                    .as("PG 侧标记不得落在尾部行注释内（形态：%s）", row.shape)
                    .isFalse();
        }
    }

    /**
     * 标记是否落在行注释内部。
     *
     * <p>逐字符扫一遍标记之前的部分，跟踪「是否在块注释里」「是否在字符串里」，
     * 只有两者都不在时遇到的行注释起始符才算数。</p>
     *
     * @param lastLine 标记所在的最后一行
     * @return true=标记被行注释吞掉
     */
    private static boolean markerIsInsideLineComment(String lastLine) {
        int marker = lastLine.indexOf(MARK);
        if (marker < 0) {
            return false;
        }
        return scanForLineComment(lastLine, marker, oracleMode());
    }

    /**
     * 扫描 {@code text} 的 {@code [0, limit)} 区间，看是否遇到行注释起始。
     *
     * <p><b>按 MySQL 的真实语法判定</b>，而不是按「看起来像注释」：
     * <ul>
     *   <li>行注释起始符有<b>两个</b>：{@code --} 与 {@code #}。只认 {@code --}
     *       会把 {@code # note} 形态判成「没被吞」，给出假绿；</li>
     *   <li>{@code --} <b>必须跟空白或控制字符</b>才是注释：{@code a--b} 在 MySQL 里
     *       是「a 减 (-b)」，不是注释。少了这条，{@code SELECT a--b} 会被误判成被吞；</li>
     *   <li>块注释与引号串里的 {@code --} / {@code #} 都不是行注释。</li>
     * </ul></p>
     *
     * @param text  待扫描文本
     * @param limit 扫描区间的结束下标（不含）
     * @param mode  反斜杠语义（决定引号段在哪里结束，见 {@link BackslashMode}）
     * @return true=遇到行注释起始
     */
    private static boolean scanForLineComment(String text, int limit, BackslashMode mode) {
        int i = 0;
        while (i < limit) {
            char c = text.charAt(i);
            if (isBlockCommentStart(text, i)) {
                i = skipBlockComment(text, i);
            } else if (isQuoteChar(c)) {
                i = skipQuoted(text, i, c, mode);
            } else if (isLineCommentStart(text, i)) {
                return true;
            } else {
                i++;
            }
        }
        return false;
    }

    /** 块注释自 {@code i} 起，跳过整段后返回其结束下标。 */
    private static int skipBlockComment(String text, int i) {
        int end = text.indexOf("*/", i + 2);
        return end < 0 ? text.length() : end + 2;
    }

    /** {@code i} 处是否为块注释起始 {@code /&#47;}。 */
    private static boolean isBlockCommentStart(String text, int i) {
        return text.charAt(i) == '/' && i + 1 < text.length() && text.charAt(i + 1) == '*';
    }

    /**
     * {@code i} 处是否为行注释起始。
     *
     * <p>MySQL 的规则：{@code #} 直接起始行注释；{@code --} 需要后面跟空白或控制字符。
     * 文本以 {@code --} 结束时同样算注释——其后已无内容可解析。</p>
     *
     * <p><b>「控制字符」的取值依据</b>：MySQL 手册《Comments》一节写明——
     * 「the {@code --} (double-dash) comment style requires the second dash to be
     * followed by at least one whitespace or <b>control character</b>」。
     * 控制字符即 C0 区（0x00–0x1F）与 DEL(0x7F)，故此处判 {@code next < 0x20 || next == 0x7F}，
     * 而不是只判 {@code next < 0x20}——漏掉 DEL 会把 {@code --} 后跟 DEL 的语句
     * 误判成减号减号。</p>
     *
     * @param text 待扫描文本
     * @param i    当前位置
     * @return true=行注释起始
     */
    private static boolean isLineCommentStart(String text, int i) {
        char c = text.charAt(i);
        if (c == '#') {
            return true;
        }
        if (c != '-' || i + 1 >= text.length() || text.charAt(i + 1) != '-') {
            return false;
        }
        if (i + 2 >= text.length()) {
            return true;
        }
        char next = text.charAt(i + 2);
        return Character.isWhitespace(next) || next < 0x20 || next == 0x7F;
    }

    /**
     * 反斜杠在单引号串里的语义（issue #37）。
     *
     * <p>MySQL 的 {@code NO_BACKSLASH_ESCAPES} 是<b>会话级 sql_mode</b>，
     * 同一段 SQL 在开关两侧会被服务器理解成不同的分词。测试预言机既然是
     * 「按 MySQL 语义判定标记是否被行注释吞掉」，就必须知道自己在判哪种模式。</p>
     *
     * <p>刻意做成<b>显式入参</b>而不是让辅助去探测：
     * 探测需要连接或配置，会把纯函数变成有状态判定器，且探测结果可能与
     * 被测会话实际使用的 {@code sql_mode} 不一致——那正是「两个会说谎的数字」。</p>
     */
    enum BackslashMode {
        /** 默认 sql_mode：{@code \} 是转义符。 */
        ESCAPES("默认 sql_mode（反斜杠转义）"),
        /** {@code NO_BACKSLASH_ESCAPES}：{@code \} 只是普通字符。 */
        NO_BACKSLASH_ESCAPES("NO_BACKSLASH_ESCAPES");

        private final String label;

        BackslashMode(String label) {
            this.label = label;
        }

        String label() {
            return label;
        }
    }

    /**
     * 本类预言机假定的 sql_mode。
     *
     * <p>取默认模式，理由：本仓库的夹具不依赖具体模式（矩阵 15 种形态都不含反斜杠），
     * 因此选哪个都不改变现有结论；取默认模式是为了让<b>唯一一处可能与真实库不一致的
     * 假设</b>集中在这一个常量上——将来要按目标库切换，只改这里。</p>
     */
    private static BackslashMode oracleMode() {
        return BackslashMode.ESCAPES;
    }

    /** {@code i} 处是否为引号类字符（单引号串、双引号串、反引号标识符）。 */
    private static boolean isQuoteChar(char c) {
        return c == '\'' || c == '"' || c == '`';
    }

    /**
     * 引号段：自 {@code i} 起跳过整段，返回其结束下标。
     *
     * <p>处理三种转义：反斜杠转义（{@code \'}）、双写引号（{@code ''}）。
     * 反斜杠转义漏掉时，{@code 'it\'s -- x'} 里的字符串会被提前判成结束，
     * 后面的 {@code --} 就会被误认成行注释起始。反引号标识符不支持反斜杠转义，
     * 故按引号字符分别处理。</p>
     *
     * <p><b>{@code NO_BACKSLASH_ESCAPES}（issue #37）已显式化</b>：反斜杠是否转义
     * 由入参 {@link BackslashMode} 决定，<b>不再是本方法的隐式假设</b>。</p>
     *
     * <p>背景：MySQL 在默认 sql_mode 下 {@code \} 是转义符，在
     * {@code NO_BACKSLASH_ESCAPES} 下只是普通字符。两种语义对 {@code 'a\'} 的分词
     * 结果相反——前者是「未闭合的串，{@code \} 转义了收尾引号」，后者是
     * 「值为 {@code a\} 的串，到此结束」。同一段文本在两种模式下
     * 「标记是否被行注释吞掉」的答案不同，因此<b>预言机必须知道自己在判哪种模式</b>。</p>
     *
     * <p><b>为什么不读连接属性</b>：本方法是纯函数，不该有 IO；更根本的是它判定的是
     * 「MySQL 服务器会怎么理解这段文本」，而服务器实际的 {@code sql_mode} 是
     * <b>运行时状态</b>，测试辅助无从得知。所以口径由调用方显式指定
     * （见 {@link #oracleMode()}），而不是让本方法去猜。</p>
     *
     * <p><b>影响面（不要放大）</b>：判错<b>只限本测试的预言机</b>。MySQL 侧的染色输出是
     * 「原串 + 标记」的直接拼接，<b>不经过本方法</b>，产品输出不受影响。
     * 矩阵里的 15 种形态都不含反斜杠，故当前结论在<b>两种模式下都成立</b>
     * （{@code MySqlMarkingGoldenTest#noBackslashShapeMakesMatrixModeInsensitive} 钉住这一点）。</p>
     *
     * <h3>转义规则表（issue #41 要求的权威描述）</h3>
     *
     * <table border="1">
     *   <caption>引号类型 × 反斜杠行为</caption>
     *   <tr><th>引号</th><th>语义</th><th>反斜杠</th><th>结束条件</th><th>本方法行为</th></tr>
     *   <tr><td>{@code '}</td><td>字符串字面量</td><td><b>是转义</b>（默认 sql_mode）</td>
     *       <td>未转义的 {@code '}，或双写 {@code ''}</td><td>已覆盖</td></tr>
     *   <tr><td>{@code `}</td><td>标识符引用</td><td><b>不是转义</b>——MySQL 反引号内没有反斜杠转义，
     *       只有双写 {@code ``} 表示一个字面反引号</td>
     *       <td>未双写的 {@code `}</td><td>本单补齐</td></tr>
     * </table>
     *
     * <p>反引号那一行是 issue #41 指出的空白：代码里 {@code quote != '`'} 这个条件
     * 表达了「反引号不认反斜杠转义」，但此前**没有任何用例**验证它。
     * 读者只看到单引号侧被契约化，会误以为整个「反斜杠转义语义」都已覆盖。</p>
     *
     * <p><b>sql_mode 维度不在本表</b>：那是 #37 的范畴（{@code NO_BACKSLASH_ESCAPES}）。
     * 两单共同构成 {@code skipQuoted} 的完整契约：本单管**引号类型**，#37 管 **sql_mode**。</p>
     *
     * <p>产品侧另有一处同源的边界（PG 的 {@code standard_conforming_strings}），
     * 记在 {@code SqlLexicalSkipper.skipQuoted} 的说明里，不在本方法重复展开。</p>
     *
     * @param text  待扫描文本
     * @param i     引号起始下标
     * @param quote 引号字符
     * @param mode  反斜杠语义（默认 sql_mode / {@code NO_BACKSLASH_ESCAPES}）
     * @return 引号段的结束下标（不含）
     */
    private static int skipQuoted(String text, int i, char quote, BackslashMode mode) {
        int n = text.length();
        int j = i + 1;
        while (j < n) {
            char c = text.charAt(j);
            // 反斜杠只有在「该 sql_mode 下它是转义符」且「不是反引号」时才跳过下一字符。
            // 反引号标识符在两种模式下都没有反斜杠转义（issue #41）。
            if (c == '\\' && quote != '`' && mode == BackslashMode.ESCAPES) {
                j += 2;
                continue;
            }
            if (c == quote) {
                if (j + 1 < n && text.charAt(j + 1) == quote) {
                    j += 2;
                    continue;
                }
                return j + 1;
            }
            j++;
        }
        return n;
    }

    /**
     * MariaDB 与 MySQL 的染色结果必须逐字相同。
     *
     * <p>INV-1 覆盖的是「MySQL/MariaDB」<b>两个</b>方言。矩阵里只有 mysql 行的话，
     * 有人把方言门改成「非 MySQL 即走锚点语义」时，MariaDB 会在无人察觉的情况下
     * 被改掉——它的标记落点从「末尾追加」变成「锚点插入」，发往数据库的 SQL 字节序列
     * 随之改变。这条断言把 MariaDB 也钉在同一套金样上。</p>
     */
    @Test
    @DisplayName("MariaDB 与 MySQL 输出逐字相同（方言门只对 PostgreSQL 生效）")
    void mariadbMatchesMysqlByteForByte() {
        SqlMarking mariadb = new SqlMarking(true, false,
                Collections.singletonList(DbType.mariadb), 200, null);
        for (Row row : matrix()) {
            String mysqlOut = mysqlMarking().apply(row.sql, DAO, DbType.mysql);
            String mariadbOut = mariadb.apply(row.sql, DAO, DbType.mariadb);
            assertThat(mariadbOut)
                    .as("MariaDB 染色输出必须与 MySQL 逐字相同（形态：%s）", row.shape)
                    .isEqualTo(mysqlOut);
        }
    }

    /** MariaDB 侧的染色同样幂等。 */
    @Test
    @DisplayName("MariaDB 侧染色幂等：再染一次文本不变")
    void mariadbMarkingIsIdempotent() {
        SqlMarking mariadb = new SqlMarking(true, false,
                Collections.singletonList(DbType.mariadb), 200, null);
        for (Row row : matrix()) {
            String once = mariadb.apply(row.sql, DAO, DbType.mariadb);
            assertThat(mariadb.apply(once, DAO, DbType.mariadb))
                    .as("MariaDB 染色幂等（形态：%s）", row.shape)
                    .isEqualTo(once);
        }
    }

    /**
     * 方言门的<b>负向</b>边界：不在白名单里的方言不染色，SQL 逐字不变。
     *
     * <p>矩阵里的断言都只覆盖「MySQL 与 PG 两侧」，因此「白名单之外的方言」
     * 这条边界在矩阵里是隐形的。而这条边界恰好是方言门最容易写歪的地方——
     * 一旦写成「非 PG 即走旧语义」或「只排除 PG」，白名单就形同虚设：
     * 任何方言都会被染色或被改写。这里用 Oracle 作为白名单外的样本把它钉死。</p>
     */
    @Test
    @DisplayName("白名单外的方言不染色（SQL 逐字不变）")
    void unsupportedDialectIsNotMarked() {
        String sql = "SELECT id FROM orders";
        SqlMarking mysqlOnly = new SqlMarking(true, false,
                Collections.singletonList(DbType.mysql), 200, null);

        assertThat(mysqlOnly.apply(sql, DAO, DbType.oracle))
                .as("Oracle 不在白名单内，必须原样返回，不得被追加标记")
                .isEqualTo(sql);
        assertThat(mysqlOnly.apply(sql, DAO, null))
                .as("方言为 null 时同样不染色")
                .isEqualTo(sql);
    }

    /**
     * MySQL 的 {@code #} 也是行注释起始符，标记同样会被它吞掉。
     *
     * <p>矩阵里不能放这一行：{@code #} 在 PostgreSQL 里根本不是注释，
     * 同一形态在两个方言上的行为本就不可比，放在共享矩阵里只会制造假红。
     * 故单列一条 MySQL 专有用例。</p>
     */
    @Test
    @DisplayName("MySQL 的 # 行注释同样会吞掉标记（已知缺陷 #15，MySQL 专有形态）")
    void mysqlHashLineCommentSwallowsMarker() {
        String sql = "SELECT id FROM orders # note";
        String marked = mysqlMarking().apply(sql, DAO, DbType.mysql);

        assertThat(marked)
                .as("MySQL 侧标记恒追加在末尾")
                .isEqualTo(sql + MARK);
        assertThat(markerIsInsideLineComment(marked.substring(marked.lastIndexOf('\n') + 1)))
                .as("# 是行注释起始符，标记落在它内部")
                .isTrue();
    }

    /**
     * MySQL 的反引号标识符：标记照常追加在末尾。
     *
     * <p><b>不进矩阵的原因</b>：反引号标识符是 MySQL 专有语法，PostgreSQL 用双引号。
     * 同一段文本在 PG 侧根本解析不了（不是「解析得了但落点不同」），因此
     * 「MySQL 与 PG 输出是否相同」这条方言门断言在它上面<b>没有意义</b>：
     * PG 侧压根不染色，两侧输出必然不同，那不是方言门在工作，是解析失败。
     * 与 {@code #} 行注释同因，故同样单列。</p>
     */
    @Test
    @DisplayName("MySQL 的反引号标识符：标记照常追加在末尾（MySQL 专有形态）")
    void mysqlBacktickIdentifierIsMarkedAtEnd() {
        String sql = "SELECT `id` FROM `orders`";
        String marked = mysqlMarking().apply(sql, DAO, DbType.mysql);

        assertThat(marked)
                .as("MySQL 侧标记恒追加在末尾")
                .isEqualTo(sql + MARK);
        assertThat(SQLUtils.parseStatements(marked, DbType.mysql))
                .as("染色后仍是单条语句")
                .hasSize(1);
        assertThat(markerIsInsideLineComment(marked.substring(marked.lastIndexOf('\n') + 1)))
                .as("反引号标识符不是行注释，标记没被吞")
                .isFalse();
    }

    /**
     * 反引号标识符<b>内部</b>的 {@code --} 与双写反引号都不是行注释起始。
     *
     * <p>守的是判定口径里「引号段整体跳过」这条规则：反引号里的 {@code --}
     * 是标识符的一部分（{@code `a--b`} 是一个列名），不是减号减号，更不是注释；
     * 双写反引号（{@code ``}）是 MySQL 的标识符内转义写法，
     * 识别时不能把它当成引号段的结束。</p>
     *
     * <p><b>为什么必须用「{@code --} + 空白」而不是「{@code --} + 普通字符」</b>：
     * MySQL 的行注释要求 {@code --} 后面跟空白或控制字符，
     * 所以 {@code `a--b`} 里的 {@code --} <b>即便引号段没被跳过</b>也判不出行注释
     * （后面跟的是 {@code b}，不是空白）——那样这条用例就<b>证伪不了</b>
     * 「引号段没被整体跳过」这个缺陷，它恒绿。
     * 真正能证伪它的是 {@code `a-- b`}：{@code --} 后面跟的是空白，
     * 引号段一旦没被跳过就会被认成行注释起始、标记被吞。</p>
     */
    @Test
    @DisplayName("反引号标识符内的 -- 与双写反引号都不构成行注释")
    void mysqlBacktickIdentifierContentIsNotComment() {
        String dashes = "SELECT `a--b` FROM orders";
        assertThat(mysqlMarking().apply(dashes, DAO, DbType.mysql))
                .as("标记恒追加在末尾")
                .isEqualTo(dashes + MARK);
        assertThat(markerIsInsideLineComment(dashes + MARK))
                .as("反引号标识符内的 -- 是列名的一部分，不是行注释，标记没被吞")
                .isFalse();

        String doubled = "SELECT `a``b` FROM orders";
        assertThat(mysqlMarking().apply(doubled, DAO, DbType.mysql))
                .as("标记恒追加在末尾")
                .isEqualTo(doubled + MARK);
        assertThat(SQLUtils.parseStatements(doubled + MARK, DbType.mysql))
                .as("双写反引号被正确识别为一个标识符，染色后仍是单条语句")
                .hasSize(1);
    }

    /**
     * 反引号标识符里含「{@code --} + 空白」时，标记<b>不得</b>被吞。
     *
     * <p>这条是 {@link #mysqlBacktickIdentifierContentIsNotComment()} 的<b>可证伪版本</b>：
     * 那一条用的是 {@code `a--b`}，{@code --} 后跟非空白字符，
     * 按 MySQL 规则本来就<b>不</b>是行注释起始——即便引号段整体跳过这条规则失效，
     * 那条用例也照样绿，因此它守不住「引号段整体跳过」。
     * 这里换成 {@code `a-- b`}：{@code --} 后跟空白，满足行注释起始条件；
     * 只要引号段没被整体跳过，扫描就会在这里认出行注释、判定「标记被吞」，
     * 断言随之变红。这条断言因此<b>真的能证伪</b>反引号分支。</p>
     */
    @Test
    @DisplayName("反引号标识符内的「-- + 空白」不是行注释（可证伪反引号分支）")
    void mysqlBacktickIdentifierWithDashAndSpaceIsNotComment() {
        String sql = "SELECT `a-- b` FROM orders";
        assertThat(mysqlMarking().apply(sql, DAO, DbType.mysql))
                .as("标记恒追加在末尾")
                .isEqualTo(sql + MARK);
        assertThat(SQLUtils.parseStatements(sql + MARK, DbType.mysql))
                .as("反引号标识符内的空格是标识符的一部分，染色后仍是单条语句")
                .hasSize(1);
        assertThat(markerIsInsideLineComment(sql + MARK))
                .as("引号段被整体跳过，标识符内的「-- + 空白」没有构成行注释，标记没被吞")
                .isFalse();
    }

    /**
     * {@code --} 后跟 DEL(0x7F)：按 MySQL 的规则，它是行注释起始。
     *
     * <p><b>依据</b>：MySQL 手册《Comments》一节写明——
     * 「the {@code --} (double-dash) comment style requires the second dash to be
     * followed by at least one whitespace or <b>control character</b>」。
     * 控制字符即 C0 区（0x00–0x1F）与 DEL(0x7F)，故 {@code --} 后跟 DEL 是行注释，
     * 而 {@code --} 后跟普通可见字符是减号减号。</p>
     */
    @Test
    @DisplayName("-- 后跟 DEL(0x7F) 算行注释起始（MySQL 规则：空白或控制字符）")
    void mysqlDashDashFollowedByDelIsALineCommentStart() {
        assertThat(markerIsInsideLineComment("SELECT a--" + DEL + " " + MARK))
                .as("-- 后紧跟 DEL，DEL 是控制字符，故是行注释，标记被吞")
                .isTrue();
    }

    /**
     * Druid 1.2.25 解析不了的 SQL：原样返回、不染色（fail-open）。
     *
     * <p>覆盖两种形态：{@code --} 后跟 DEL（MySQL 认作行注释，Druid 拒绝解析）
     * 与未闭合块注释（MySQL 认作语法错误，Druid 同样拒绝解析）。</p>
     *
     * <p>本工具的 fail-open 方向是「解析不了就不染」：业务 SQL 逐字返回，
     * 代价是这条 SQL 没有归因线索——少一条线索好过改坏业务 SQL。
     * 未闭合块注释这条同时解释了「标记是否被吞」在这里<b>不成立</b>：
     * 根本没有标记。</p>
     */
    @Test
    @DisplayName("Druid 解析不了的 SQL 原样返回、不染色（fail-open）")
    void unparsableSqlIsReturnedVerbatim() {
        String dashDel = "SELECT id FROM orders --" + DEL;
        assertThatThrownBy(() -> SQLUtils.parseStatements(dashDel, DbType.mysql))
                .as("本用例的前提：Druid 1.2.25 解析不了「-- 后跟 DEL」；"
                        + "若将来 Druid 能解析，这条会先红，届时需复核标记落点")
                .isInstanceOf(Exception.class);
        assertThat(mysqlMarking().apply(dashDel, DAO, DbType.mysql))
                .as("解析不了就不染，业务 SQL 逐字返回")
                .isEqualTo(dashDel);

        String unclosed = "SELECT id FROM orders /* c";
        assertThatThrownBy(() -> SQLUtils.parseStatements(unclosed, DbType.mysql))
                .as("本用例的前提：Druid 1.2.25 解析不了未闭合块注释")
                .isInstanceOf(Exception.class);
        assertThat(mysqlMarking().apply(unclosed, DAO, DbType.mysql))
                .as("解析不了就不染，业务 SQL 逐字返回")
                .isEqualTo(unclosed);
    }

    /**
     * 测试辅助的注释判定必须与 Druid 1.2.25 的真实词法<b>并排</b>核对。
     *
     * <p><b>为什么需要这条</b>：本类的「标记是否落在尾部行注释内」
     * （{@link #markerIsInsideLineComment}）是一条<b>不经过 Druid</b> 的纯词法判定。
     * 若它与 Druid 的真实词法不一致，就会出现「辅助说被吞、解析器说没被吞」的矛盾：
     * 矩阵里的 {@code swallowedByLineComment} 列会因此说谎，
     * 而基于它的「染色后仍是单条语句」断言可能变成假红。
     * 只钉一边都不够——只钉辅助，它可能整体跑偏；只钉 Druid，辅助与它脱节也看不出来。</p>
     *
     * <p><b>四种形态，两边一致，两边不一致</b>：</p>
     * <ul>
     *   <li>{@code # 注释}：辅助与 Druid 一致（都当注释）；</li>
     *   <li>{@code -- + 空白}：一致（都当注释）；</li>
     *   <li>{@code --x}：一致（都不是注释，是减号减号）；</li>
     *   <li>{@code -- + DEL(0x7F)}：<b>不一致</b>。辅助按 MySQL 服务器规则判定
     *       （{@code --} 后跟控制字符即注释，见 {@link #mysqlDashDashFollowedByDelIsALineCommentStart()}），
     *       而 Druid 1.2.25 把 {@code --} 当成两个减号。</li>
     * </ul>
     *
     * <p>最后一种不一致<b>不是本产品的缺陷</b>，但必须被显式登记：
     * 辅助实现的是<b>服务器</b>语义，Druid 实现的是另一套更窄的规则。
     * 两者的分歧只在 {@code -- + DEL} 这一形态上显形，而该形态下产品的最终结果是
     * 「Druid 解析不了 → fail-open 逐字返回」或「标记落在服务器眼中的尾注释内」
     * （即已登记的缺陷 #15）。两个结果都不引入新的行为偏差，
     * 但把这个事实钉在这里，才能防止将来某一方改动后无人察觉。</p>
     */
    @Test
    @DisplayName("注释判定与 Druid 的真实词法并排核对（# / --+空白 / --x / --+DEL）")
    void commentLexerAgreesWithDruid() {
        // (1) '#' 注释：两侧一致 —— 都当注释。
        String hash = "SELECT id FROM orders # note";
        assertThat(markerIsInsideLineComment(hash + MARK))
                .as("辅助判定：# 直接起始行注释")
                .isTrue();
        assertThat(SQLUtils.parseStatements(hash + MARK, DbType.mysql))
                .as("Druid 判定：# 之后是注释，染色后仍是单条语句")
                .hasSize(1);

        // (2) '--' + 空白：两侧一致 —— 都当注释。
        String dashSpace = "SELECT id FROM orders -- note";
        assertThat(markerIsInsideLineComment(dashSpace + MARK))
                .as("辅助判定：-- 后跟空白即行注释")
                .isTrue();
        assertThat(SQLUtils.parseStatements(dashSpace + MARK, DbType.mysql))
                .as("Druid 判定：-- 之后是注释，染色后仍是单条语句")
                .hasSize(1);

        // (3) '--x'：两侧一致 —— 都不是注释，是减号减号。
        String dashX = "SELECT 1 --x";
        assertThat(markerIsInsideLineComment(dashX + MARK))
                .as("辅助判定：-- 后不跟空白，不是行注释")
                .isFalse();
        assertThat(SQLUtils.parseStatements(dashX, DbType.mysql))
                .as("Druid 判定：这一条能解析")
                .hasSize(1);
        assertThat(SQLUtils.parseStatements(dashX, DbType.mysql).get(0).toString())
                .as("Druid 把它当表达式：-- 变成两个减号，而不是注释")
                .contains("- -x");

        // (4) '--' + DEL：两侧不一致 —— 辅助按服务器规则，Druid 按两个减号。
        String dashDel = "SELECT id FROM orders --" + DEL;
        assertThat(markerIsInsideLineComment(dashDel + MARK))
                .as("辅助判定（MySQL 服务器规则）：-- 后跟控制字符 DEL 即行注释")
                .isTrue();
        assertThatThrownBy(() -> SQLUtils.parseStatements(dashDel, DbType.mysql))
                .as("Druid 1.2.25 判定：-- 被当成两个减号，随后解析失败（与服务器规则不同）")
                .isInstanceOf(Exception.class);

        // (4b) 分歧真正显形的那一条：-- + DEL 之后还有内容时 Druid 能解析，
        //      但它解析出来的是「减号减号」，而不是服务器眼中的「注释」。
        String dashDelWithTail = "SELECT id FROM orders WHERE a=1 --" + DEL + " trailing";
        assertThat(SQLUtils.parseStatements(dashDelWithTail, DbType.mysql))
                .as("Druid 判定：这一条能解析（分歧在此显形）")
                .hasSize(1);
        assertThat(SQLUtils.parseStatements(dashDelWithTail, DbType.mysql).get(0).toString())
                .as("Druid 把 --+DEL 解析成两个减号；MySQL 服务器按手册则把它当注释——两者的分歧被钉在这里")
                .contains("- -trailing");
    }

    /**
     * {@code --} 后面必须跟空白才是行注释，否则是减号减号。
     *
     * <p>这条守的是判定口径本身：MySQL 里 {@code SELECT a--b} 是「a 减 (-b)」，
     * 不是注释。按「看到 -- 就是注释」的粗口径去判，会把这种形态误报成
     * 「标记被吞」，让已知缺陷的边界被夸大。</p>
     */
    @Test
    @DisplayName("MySQL 的 -- 后须跟空白才算行注释（--x 是减号减号）")
    void mysqlDashDashRequiresTrailingWhitespace() {
        assertThat(markerIsInsideLineComment("SELECT a--b " + MARK))
                .as("-- 后紧跟非空白，不是行注释，标记没被吞")
                .isFalse();
        assertThat(markerIsInsideLineComment("SELECT a-- b " + MARK))
                .as("-- 后跟空白，是行注释，标记被吞")
                .isTrue();
    }

    @Test
    @DisplayName("MySQL 侧染色不改变指纹（带参数形态：参数化输出重打时尾注释被丢弃）")
    void mysqlMarkingKeepsFingerprint() {
        for (Row row : matrix()) {
            if (!row.marked) {
                continue; // 不染色的形态没有「染色后指纹」可言（见 Row.marked）
            }
            String marked = mysqlMarking().apply(row.paramSql, DAO, DbType.mysql);
            String markedFingerprint = SqlFingerprints.parameterize(marked, DbType.mysql);
            String plainFingerprint = SqlFingerprints.parameterize(row.paramSql, DbType.mysql);
            // 两份指纹都必须是非 null：null == null 的比较恒成立，
            // 指纹计算失败会被这条断言静默放过（假绿路径）。
            assertThat(markedFingerprint)
                    .as("染色后的参数化指纹不得为 null（形态：%s）", row.shape)
                    .isNotNull();
            assertThat(plainFingerprint)
                    .as("原始 SQL 的参数化指纹不得为 null（形态：%s）", row.shape)
                    .isNotNull();
            assertThat(stripWhitespace(markedFingerprint))
                    .as("MySQL 染色后指纹不变（形态：%s）", row.shape)
                    .isEqualTo(stripWhitespace(plainFingerprint));
        }
    }

    /**
     * 无参数 SQL 的参数化输出是原文；染色后的 SQL 也必须回到同一原文。
     *
     * <p>1.2.25 时代参数化会丢弃注释，因此「染色后指纹含标记」只是无参数形态的旁证；
     * 1.2.28 起参数化保留注释，若不处理，染色结果会进入指纹。真实链路虽然
     * 指纹<b>先于</b>染色计算，但缓存键与审计判定共用同一入口，
     * 任何把染色结果回流到审计的改动都会让同一 SQL 在染色后换键。
     * 因此 {@code SqlParser.normalizeForDialect} 统一剥离<b>自有标记</b>，
     * 本断言把「染色前后指纹一致」固定下来：一旦剥离被移除，这里立即变红。</p>
     */
    @Test
    @DisplayName("无参数 SQL 的指纹是原文（染色后剥离自有标记，指纹不变）")
    void fingerprintOfUnparameterizedSqlIsTheRawText() {
        String sql = "SELECT id FROM orders";
        String marked = mysqlMarking().apply(sql, DAO, DbType.mysql);

        assertThat(SqlFingerprints.parameterize(sql, DbType.mysql))
                .as("无参数 SQL 的参数化输出就是原文")
                .isEqualTo(sql);
        assertThat(SqlFingerprints.parameterize(marked, DbType.mysql))
                .as("染色后经归一化剥离自有标记，指纹仍为原文")
                .isEqualTo(sql);
        assertThat(marked)
                .as("染色本身仍必须带上标记（剥离只发生在指纹归一化，不改写下发 SQL）")
                .contains(MARK);
    }

    /**
     * 去掉所有空白，用于比较指纹的语义等价性（Druid 的 parameterize 输出带格式化换行）。
     *
     * <p>入参为 null 时直接抛错：指纹为 null 意味着「指纹没算出来」，
     * 那是个必须暴露的缺陷，不该被一句 {@code null == null} 静默放过。</p>
     */
    private static String stripWhitespace(String s) {
        return Objects.requireNonNull(s, "指纹不得为 null").replaceAll("\\s+", "");
    }

    /**
     * 矩阵的一行。
     *
     * <p>{@code expected} 是<b>字面量</b>，不是公式：MySQL 的期望输出恒为「原文 + 标记」，
     * 但把它写成公式就等于让实现自己证明实现——公式写错时，期望值跟着错，断言照样绿。</p>
     *
     * <p>{@code paramSql} 是<b>同一种尾部形态</b>但带参数占位符的版本。
     * 指纹断言只在它上面做，原因见
     * {@link #fingerprintOfUnparameterizedSqlIsTheRawText()}。</p>
     */
    private static final class Row {
        /** 形态名（用于断言失败时定位）。 */
        final String shape;
        /** 原始 SQL（真实下游形态）。 */
        final String sql;
        /** 同一尾部形态、额外带参数占位符的 SQL（指纹断言用）。 */
        final String paramSql;
        /** MySQL 侧的逐字期望输出。 */
        final String expected;
        /** PG 的锚点规则是否会把标记放到别处（false=两者落点相同）。 */
        final boolean anchorMoves;
        /** 标记是否落在尾部行注释内部（数据库侧看不到归因）。 */
        final boolean swallowedByLineComment;

        /**
         * 该形态是否应当被染色。
         *
         * <p>大多数形态都会染色；<b>多语句</b>与<b>未闭合块注释</b>是刻意不染的
         * （前者只给一条加注释会改语义，后者解析不了）。这直接决定了下游几条断言
         * 是否适用：不染色的行既不该被要求「染色后仍是单条语句」，也不该被要求
         * 「染色后指纹不变」——它们根本没有染色。</p>
         */
        final boolean marked;

        Row(String shape, String sql, String paramSql, String expected,
                boolean anchorMoves, boolean swallowedByLineComment) {
            this(shape, sql, paramSql, expected, anchorMoves, swallowedByLineComment, true);
        }

        Row(String shape, String sql, String paramSql, String expected,
                boolean anchorMoves, boolean swallowedByLineComment, boolean marked) {
            this.shape = shape;
            this.sql = sql;
            this.paramSql = paramSql;
            this.expected = expected;
            this.anchorMoves = anchorMoves;
            this.swallowedByLineComment = swallowedByLineComment;
            this.marked = marked;
        }
    }

    // ------------------------------------------------------------------
    // issue #41：反引号分支的转义判定（此前零覆盖）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("issue #41：反引号内反斜杠不是转义符（MySQL 语义）")
    void backslashIsNotAnEscapeInsideBackticks() {
        // MySQL：反引号标识符里没有反斜杠转义。`a\` 是「标识符 a\」后跟一个结束反引号，
        // 不是「被转义的反引号」。旧实现若把 \ 当转义，会越过结束反引号、吞掉后续文本。
        String sql = "SELECT `a\\` FROM t";
        int start = sql.indexOf('`');
        int end = skipQuoted(sql, start, '`', oracleMode());
        assertThat(sql.substring(start, end))
                .as("反引号段应在第一个未双写的 ` 处结束，不被 \\ 越过")
                .isEqualTo("`a\\`");
    }

    @Test
    @DisplayName("issue #41：反引号双写 `` 才是一个字面反引号（不结束引号段）")
    void doubleBacktickIsAnEscapedBacktick() {
        // `a``b` 是一个标识符 a`b；中间的 `` 不结束段
        String sql = "SELECT `a``b` FROM t";
        int start = sql.indexOf('`');
        int end = skipQuoted(sql, start, '`', oracleMode());
        assertThat(sql.substring(start, end))
                .as("双写反引号是转义，不是结束")
                .isEqualTo("`a``b`");
    }

    @Test
    @DisplayName("issue #41：单引号侧反斜杠仍是转义（与反引号侧形成对照）")
    void backslashStillEscapesInsideSingleQuotes() {
        // 'a\'b' —— \' 是被转义的引号，段应延续到下一个 '
        String sql = "SELECT 'a\\'b' FROM t";
        int start = sql.indexOf('\'');
        int end = skipQuoted(sql, start, '\'', oracleMode());
        assertThat(sql.substring(start, end))
                .as("单引号内 \\ 是转义，段延续到第二个未转义的 '")
                .isEqualTo("'a\\'b'");
    }

    @Test
    @DisplayName("issue #41：未闭合的反引号吞到文本末尾（不越界、不抛异常）")
    void unclosedBacktickSwallowsToEnd() {
        String sql = "SELECT `unclosed";
        assertThat(skipQuoted(sql, sql.indexOf('`'), '`', oracleMode()))
                .as("未闭合时返回长度本身，调用方据此停止扫描")
                .isEqualTo(sql.length());
    }

    // ------------------------------------------------------------------
    // issue #37：NO_BACKSLASH_ESCAPES 下的引号段语义
    // ------------------------------------------------------------------

    @Test
    @DisplayName("issue #37：默认 sql_mode 下 \\' 是转义，引号段越过收尾引号")
    void defaultModeTreatsBackslashQuoteAsEscaped() {
        // 'a\' 里 ' 被转义 → 串未闭合 → 一直吞到文本末尾。
        String sql = "'a\\'";
        assertThat(skipQuoted(sql, 0, '\'', BackslashMode.ESCAPES))
                .as("默认模式：\\ 转义了收尾引号，段未闭合，吞到末尾")
                .isEqualTo(sql.length());
    }

    @Test
    @DisplayName("issue #37：NO_BACKSLASH_ESCAPES 下 \\' 不转义，引号段在收尾引号处结束")
    void noBackslashEscapesModeEndsAtClosingQuote() {
        // 同一段文本，NO_BACKSLASH_ESCAPES 下 \ 只是普通字符 → 第一个 ' 就结束串。
        String sql = "'a\\'";
        // 下标：0=' 1=a 2=\\ 3=' —— 段结束于下标 3 的引号之后，即 4（返回值为「不含」）。
        assertThat(skipQuoted(sql, 0, '\'', BackslashMode.NO_BACKSLASH_ESCAPES))
                .as("NO_BACKSLASH_ESCAPES：\\ 不是转义符，段在收尾引号处结束")
                .isEqualTo(4);
    }

    @Test
    @DisplayName("issue #37：同一段 SQL 在两种模式下得到相反的行注释判定")
    void lineCommentVerdictFlipsBetweenModes() {
        // 整段：'a\' -- x
        //   默认模式：\' 被转义 → 串未闭合 → -- 在串内 → 标记未被行注释吞掉（false）
        //   NO_BACKSLASH_ESCAPES：串在 \' 的 ' 处结束 → -- x 是行注释 → 被吞掉（true）
        //
        // 这条用例是本 issue 的**核心**：它证明两种模式给出的结论真的相反，
        // 而不是「换个写法结论恰好一样」。没有它，模式感知就只是形式上的。
        String sql = "'an escaped quote at end\\' -- marker";
        int marker = sql.indexOf("marker");

        assertThat(scanForLineComment(sql, marker, BackslashMode.ESCAPES))
                .as("默认模式：-- 落在未闭合的字符串内，不是行注释")
                .isFalse();
        assertThat(scanForLineComment(sql, marker, BackslashMode.NO_BACKSLASH_ESCAPES))
                .as("NO_BACKSLASH_ESCAPES：字符串在 \\' 的引号处结束，-- x 是行注释")
                .isTrue();
    }

    @Test
    @DisplayName("issue #37：现有全部语料在两种模式下结论相同（模式不敏感）")
    void existingCorpusIsModeInsensitive() {
        // 当且仅当语料里不含「字符串中的反斜杠」时，两种模式才等价。
        // 这是本 issue 被降级为「只影响预言机、当前无假红」的**依据**，
        // 而不是一句断言：一旦有人往任何一张表里加含反斜杠的形态，
        // 这里会先红，提示必须为该形态显式指定预言机模式。
        List<Row> all = new ArrayList<Row>();
        all.addAll(matrix());
        all.addAll(issue40GapCases());
        all.addAll(trailingDecorationCases());
        all.addAll(combinedOrMultilineCases());
        all.addAll(semicolonInsideLiteralOrCommentCases());

        int checked = 0;
        for (Row row : all) {
            // 与被测路径一致：先做 MySQL 染色，再取标记所在的最后一行。
            String marked = mysqlMarking().apply(row.sql, DAO, DbType.mysql);
            String lastLine = marked.substring(marked.lastIndexOf('\n') + 1);
            int marker = lastLine.indexOf(MARK);
            if (marker < 0) {
                continue;
            }
            checked++;
            assertThat(scanForLineComment(lastLine, marker, BackslashMode.NO_BACKSLASH_ESCAPES))
                    .as("形态「%s」在 NO_BACKSLASH_ESCAPES 下的判定必须与原口径一致，"
                            + "否则该形态的结论依赖 sql_mode，必须在矩阵里显式标注", row.shape)
                    .isEqualTo(row.swallowedByLineComment);
        }
        assertThat(checked)
                .as("必须真的比过若干条——0 条说明语料取错，这个守卫会静默空跑")
                .isPositive();
    }
}

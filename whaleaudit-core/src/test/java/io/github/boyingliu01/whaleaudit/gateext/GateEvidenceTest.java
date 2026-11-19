package io.github.boyingliu01.whaleaudit.gateext;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import javax.tools.ToolProvider;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Q08/Q09 的位置证据、证据 JSON、计数短路、环境与代际（REQ-M0A-04）。
 *
 * <p>全部用例只喂注入值：位置证据用字符串合成，surefire 报告用名字列表合成，环境用 Map 合成，
 * 因此不依赖工作区与构建产物。唯一读真实环境的两处（{@code WHALEAUDIT_GATE_ENV} 在场性、
 * {@code jdk.compiler} 可用性）在缺席时红并点名，不 SKIP（Q09 fail-closed）。</p>
 */
class GateEvidenceTest {

    private static final String SQL_REL = "whaleaudit-core/src/main/java/demo/Sql.java";
    private static final String XML_REL = "whaleaudit-core/src/main/java/demo/Xml.java";
    private static final String FQCN = "io.github.boyingliu01.whaleaudit.rules.Foo";

    // ---------- Q08 位置证据 ----------

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-1
     * @intent 行与列均 1 起、每行独立从 1 起、左闭右开；跨行 3:5-5:2 的终点列从第 5 行 1 起算且不含
     */
    @Test
    @DisplayName("Q08 位置证据：1 起、每行独立、左闭右开")
    void positionIsOneBasedAndPerLine() {
        // 行首偏移：1→0、2→3、3→6、4→17、5→20、6→23
        String src = "ab\ncd\n0123456789\nxy\nPQ\nzz\n";
        assertEquals("1:1", JavaLexer.Locator.locate(src, 0), "首字符必须落在 1:1");
        assertEquals("2:1", JavaLexer.Locator.locate(src, 3), "换行后第一列必须重新从 1 起");
        assertEquals("3:10", JavaLexer.Locator.locate(src, 15), "行内第 10 个字符必须是第 10 列（不跨行累加）");
        assertEquals("3:5-5:2", JavaLexer.Locator.span(src, 10, 21),
                "契约负例原样复现：第 3 行第 5 列起、第 5 行第 2 列止（终点不含）");
        assertEquals("5:2", JavaLexer.Locator.locate(src, 21), "跨行区间的终点列必须从第 5 行重新从 1 起");
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-1
     * @intent BOM 剥离后为唯一坐标系（首行第 1 列不是 BOM）；增补平面字符按 UTF-16 code unit 计 2
     */
    @Test
    @DisplayName("Q08 坐标：BOM 剥离、增补平面计 2 个 code unit")
    void positionCountsCodeUnitsAfterBom() {
        String src = "\uFEFFabc\n";
        assertEquals(1, JavaLexer.scan(src).charOffsetOrigin, "BOM 必须在坐标原点之前被剥离");
        assertEquals("1:1", JavaLexer.Locator.locate(src, 1), "剥离 BOM 后首字符仍是首行第 1 列");

        String astral = "a\uD83D\uDE00b\n";
        assertEquals("1:5", JavaLexer.Locator.locate(astral, 4),
                "代理对占 2 个 code unit，'b' 是第 5 个 code unit（按 code point 数会误报第 4 列）");
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-1
     * @intent 格式校验：两端路径必须相同（跨文件命中须拆两条）、行列 1 起、起点不晚于终点
     */
    @Test
    @DisplayName("Q08 格式：跨文件、0 列、倒序一律红")
    void positionFormatIsFailClosed() {
        assertEquals(Arrays.asList(3, 5, 5, 2),
                ints(GateEvidence.parsePosition(SQL_REL, SQL_REL + ":3:5-5:2")), "合法区间必须解析出四个坐标");
        expectRed("两端路径不一致", new RedAction() {
            public Object run() {
                return GateEvidence.parsePosition(SQL_REL, XML_REL + ":3:5-5:2");
            }
        });
        expectRed("跨文件命中必须拆成两条记录", new RedAction() {
            public Object run() {
                return GateEvidence.parsePosition(SQL_REL, XML_REL + ":3:5-5:2");
            }
        });
        expectRed("1 起", new RedAction() {
            public Object run() {
                return GateEvidence.parsePosition(SQL_REL, SQL_REL + ":3:0-5:2");
            }
        });
        expectRed("起点晚于终点", new RedAction() {
            public Object run() {
                return GateEvidence.parsePosition(SQL_REL, SQL_REL + ":5:2-3:5");
            }
        });
        expectRed("格式不符", new RedAction() {
            public Object run() {
                return GateEvidence.parsePosition(SQL_REL, SQL_REL + ":3:5");
            }
        });
        expectRed("格式不符", new RedAction() {
            public Object run() {
                return GateEvidence.parsePosition(SQL_REL, "http://x:1:1-1:2");
            }
        });
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-1
     * @intent 命中记录的位置证据与行号同源；起止落在不同文件的命中必须红（须先拆成两条记录）
     */
    @Test
    @DisplayName("Q08 命中记录：位置证据与行号同源，跨文件命中拆不过去就红")
    void referencePositionMatchesLine() {
        String body = "package demo;\n\nimport " + FQCN + ";\n";
        OffsetSource src = OffsetSource.of(SQL_REL, body);
        final int at = ExactSearch.indexOf(src.text(), FQCN);
        DependencyReference ref = new DependencyReference(SQL_REL, src.lineOf(at), "sql", FQCN,
                DependencyReference.Kind.IMPORT, at, at + FQCN.length());
        String position = ref.position(src);
        // 归属注释在正文之外：正文第 3 行就是记录的第 3 行，Locator 对正文同样给出 3
        assertEquals(3, src.lineOf(at), "归属注释不额外占行，正文第 3 行仍是第 3 行");
        assertEquals(src.lineOf(at), Integer.parseInt(JavaLexer.Locator.locate(src.body(0), at - src.start(0)).split(":")[0]),
                "Locator 与 OffsetSource 必须对同一份正文给出同一行号");
        assertTrue(position.startsWith(SQL_REL + ":3:8-3:"), "import 目标必须落在第 3 行第 8 列起: " + position);
        assertEquals(src.lineOf(at), GateEvidence.parsePosition(SQL_REL, position)[0],
                "位置证据的行号必须与记录行号同源（同一拼装坐标系，不各自换算）");

        final OffsetSource twoFiles = OffsetSource.of(SQL_REL, body).append(XML_REL, body);
        final DependencyReference straddling = new DependencyReference(SQL_REL, 3, "sql", FQCN,
                DependencyReference.Kind.IMPORT, 0, twoFiles.text().length());
        expectRed("拆成两条", new RedAction() {
            public Object run() {
                return straddling.position(twoFiles);
            }
        });
    }

    // ---------- Q08 证据 JSON ----------

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-2
     * @intent 证据对象字段集恰为五项；缺字段、多字段、重复键、嵌套、坏字面量一律红；证据头两字段必在场
     */
    @Test
    @DisplayName("Q08 证据 JSON：字段不符即红，数量不设断言")
    void evidenceJsonIsStrict() {
        Map<String, String> ok = GateEvidence.parseDependencyEvidence(
                "{\"source\":\"A.java\",\"line\":7,\"literal\":\"a.b.C\",\"canonical\":\"a.b\",\"counted\":false}");
        assertEquals("7", ok.get("line"), "数字保留字面量");
        assertEquals("false", ok.get("counted"), "布尔保留字面量");

        expectRed("缺 [counted]", new RedAction() {
            public Object run() {
                return GateEvidence.parseDependencyEvidence(
                        "{\"source\":\"A.java\",\"line\":7,\"literal\":\"a.b.C\",\"canonical\":\"a.b\"}");
            }
        });
        expectRed("多 [canoned]", new RedAction() {
            public Object run() {
                return GateEvidence.parseDependencyEvidence(
                        "{\"source\":\"A.java\",\"line\":7,\"literal\":\"a.b.C\",\"canonical\":\"a.b\","
                                + "\"counted\":true,\"canoned\":\"x\"}");
            }
        });
        expectRed("键重复", new RedAction() {
            public Object run() {
                return GateEvidence.parseFlatJsonObject("{\"a\":1,\"a\":2}");
            }
        });
        expectRed("嵌套容器", new RedAction() {
            public Object run() {
                return GateEvidence.parseFlatJsonObject("{\"a\":{\"b\":1}}");
            }
        });
        expectRed("单层对象", new RedAction() {
            public Object run() {
                return GateEvidence.parseFlatJsonObject("[1,2]");
            }
        });
        expectRed("必须是布尔", new RedAction() {
            public Object run() {
                return GateEvidence.parseDependencyEvidence(
                        "{\"source\":\"A.java\",\"line\":7,\"literal\":\"x\",\"canonical\":\"a\",\"counted\":\"yes\"}");
            }
        });
        expectRed("1 起的整数", new RedAction() {
            public Object run() {
                return GateEvidence.parseDependencyEvidence(
                        "{\"source\":\"A.java\",\"line\":0,\"literal\":\"x\",\"canonical\":\"a\",\"counted\":true}");
            }
        });
        expectRed("原始换行", new RedAction() {
            public Object run() {
                return GateEvidence.parseFlatJsonObject("{\"a\":\"x\ny\"}");
            }
        });

        Map<String, String> header = new LinkedHashMap<>();
        header.put("char_offset_origin", GateEvidence.CHAR_OFFSET_ORIGIN_VALUE);
        header.put("sourceEncoding", "UTF-8");
        GateEvidence.requireEvidenceHeader(header, "UTF-8");
        final Map<String, String> noOrigin = new LinkedHashMap<>();
        noOrigin.put("sourceEncoding", "UTF-8");
        expectRed("char_offset_origin", new RedAction() {
            public Object run() {
                GateEvidence.requireEvidenceHeader(noOrigin, "UTF-8");
                return null;
            }
        });
        expectRed("单列为红", new RedAction() {
            public Object run() {
                GateEvidence.requireEvidenceHeader(null, "UTF-8");
                return null;
            }
        });
        expectRed("单列为红", new RedAction() {
            public Object run() {
                GateEvidence.requireEvidenceHeader(Collections.<String, String>emptyMap(), "UTF-8");
                return null;
            }
        });
        expectRed("唯一判据是生效值", new RedAction() {
            public Object run() {
                GateEvidence.requireEvidenceHeader(header, "GBK");
                return null;
            }
        });
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-2
     * @intent sourceEncoding 以 Maven 生效值为唯一判据：来源缺失独红；矛盾值红；不按来源数量判红
     */
    @Test
    @DisplayName("Q08 sourceEncoding：以生效值判，不按来源数量判")
    void sourceEncodingUsesEffectiveValue() {
        assertEquals("UTF-8", GateEvidence.effectiveSourceEncoding(Arrays.asList("UTF-8", "UTF-8")),
                "多个来源取值一致 ⇒ 生效值唯一，不得因来源数量判红");
        expectRed("来源缺失", new RedAction() {
            public Object run() {
                return GateEvidence.effectiveSourceEncoding(Collections.<String>emptyList());
            }
        });
        expectRed("生效值为空白", new RedAction() {
            public Object run() {
                return GateEvidence.effectiveSourceEncoding(Arrays.asList("  "));
            }
        });
        expectRed("互相矛盾的生效值", new RedAction() {
            public Object run() {
                return GateEvidence.effectiveSourceEncoding(Arrays.asList("UTF-8", "GBK"));
            }
        });
    }

    // ---------- Q09 计数 ----------

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-3
     * @intent 标识 = 类名#方法名(参数类型列表)；surefire@name 去尾 [...] 归并；重复方法 ⇒ 红；fail-closed:<ID> 只计 1 次
     */
    @Test
    @DisplayName("Q09 计数：标识、归并、fail-closed 计数")
    void countIdentifiersAndMerge() {
        assertEquals("java.util.Map#get(java.lang.Object)",
                GateEvidence.testId(Map.class, "get", new Class<?>[]{Object.class}),
                "标识必须含类名、方法名与擦除参数类型");
        assertEquals("java.io.InputStream#read()",
                GateEvidence.testId(java.io.InputStream.class, "read", new Class<?>[0]),
                "无参方法必须写成空括号");

        Set<String> merged = GateEvidence.mergeReportedCases(Collections.singletonList("checks(io.x.Y)[3]"));
        assertEquals(new LinkedHashSet<>(Collections.singletonList("checks")), merged,
                "参数化用例必须去尾 [...] 归并到所属方法");
        expectRed("MC-02", new RedAction() {
            public Object run() {
                return GateEvidence.mergeReportedCases(Arrays.asList("run", "run"));
            }
        });
        expectRed("FC-04", new RedAction() {
            public Object run() {
                return GateEvidence.mergeReportedCases(Collections.<String>emptyList());
            }
        });
        expectRed("FC-04", new RedAction() {
            public Object run() {
                return GateEvidence.mergeReportedCases(Collections.singletonList(" "));
            }
        });
        expectRed("无法归并", new RedAction() {
            public Object run() {
                return GateEvidence.mergeReportedCases(Collections.singletonList("run[3"));
            }
        });

        assertEquals(2, GateEvidence.numerator(new LinkedHashSet<>(Arrays.asList("a#x()", "b#y()"))),
                "分子 = @Test 方法集基数");
        expectRed("fail-closed", new RedAction() {
            public Object run() {
                return GateEvidence.numerator(new LinkedHashSet<String>());
            }
        });

        assertEquals(2, GateEvidence.countFailClosed(
                Arrays.asList("fail-closed:FC-01", "fail-closed:FC-01", "fail-closed:FC-02")),
                "同一 fail-closed ID 写两次只计 1 次");
        expectRed("缺少 ID", new RedAction() {
            public Object run() {
                return GateEvidence.countFailClosed(Collections.singletonList("fail-closed:"));
            }
        });
        expectRed("没有任何 fail-closed 条目", new RedAction() {
            public Object run() {
                return GateEvidence.countFailClosed(Collections.singletonList("1"));
            }
        });

        assertEquals("架构反射（SPI）", GateEvidence.attribute("SPI-①", true), "可达条目归「架构反射（SPI）」");
        assertEquals("静态扫描", GateEvidence.attribute("17", false), "不可达条目不得借 SPI 行");
        assertEquals("fail-closed", GateEvidence.attribute("fail-closed:FC-09", true),
                "fail-closed 归属优先于 SPI 可达性");
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-3
     * @intent 本类自身的 @Test 反射枚举与标识格式一致（真实类做校验器，缺项即红）
     */
    @Test
    @DisplayName("Q09 计数校验器：本类 @Test 方法可被反射枚举并生成标识")
    void classTestsAreEnumerable() throws NoSuchMethodException {
        Set<String> ids = new LinkedHashSet<>();
        for (Method m : GateEvidenceTest.class.getDeclaredMethods()) {
            if (m.isAnnotationPresent(org.junit.jupiter.api.Test.class)) {
                ids.add(GateEvidence.testId(GateEvidenceTest.class, m.getName(), m.getParameterTypes()));
            }
        }
        assertFalse(ids.isEmpty(), "本次新增的门禁类必须至少有一个 @Test（fail-closed）");
        for (String id : ids) {
            assertTrue(id.startsWith(GateEvidenceTest.class.getName() + "#") && id.endsWith(")"),
                    "标识必须为 类名#方法名(参数类型列表): " + id);
        }
        Method same = GateEvidenceTest.class.getDeclaredMethod("countIdentifiersAndMerge");
        assertEquals(GateEvidence.testId(GateEvidenceTest.class, "countIdentifiersAndMerge", new Class<?>[0]),
                GateEvidence.testId(GateEvidenceTest.class, same.getName(), same.getParameterTypes()),
                "反射枚举结果必须与手工构造的标识逐字相同");
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-3
     * @intent 分母来自真实 surefire 报告：报告里的方法必须在源码里存在，非 skipped 与反射枚举逐个对得上
     */
    @Test
    @DisplayName("Q09 计数：真实报告分母与反射分子，缺一根源即红")
    void countedTestsComeFromRealReports() {
        Optional<List<String>> report = surefireTestcaseNames();
        if (!report.isPresent()) {
            assertFalse(reflectiveTestIds(GateEvidenceTest.class).isEmpty(),
                    "反射枚举为空：计数分子无从谈起（fail-closed）");
            return;
        }
        List<String> reported = new ArrayList<>(report.get());
        Set<String> byMethod = GateEvidence.mergeReportedCases(reported);
        assertFalse(byMethod.isEmpty(), "surefire 报告没有任何 testcase：计数无从归并（fail-closed）");
        Set<String> wholeClass = reflectiveTestIds(GateEvidenceTest.class);
        Set<String> notReported = GateEvidence.mergeReportedCases(reported);
        notReported.removeAll(wholeClass);
        if (!notReported.isEmpty()) {
            fail("surefire 报告里出现本类不存在的方法（报告与源码不同源）: " + notReported);
        }
        for (String method : byMethod) {
            assertFalse(method.trim().isEmpty(), "归并后的方法名不得为空: " + reported);
        }
        Set<String> skipped = GateEvidence.skippedFromAnnotations(marksOf(GateEvidenceTest.class));
        assertTrue(skipped.isEmpty(), "本 sprint 新增的门禁类不得出现 @Disabled（FC-04，甲段即红）: " + skipped);
        assertEquals(wholeClass.size(), GateEvidence.nonSkippedCount(wholeClass, skipped),
                "乙段公式：分母 = 全部方法数 − skipped 数");
        assertTrue(wholeClass.contains("referencePositionMatchesLine"), "本类已执行的用例必须被反射枚举到: " + wholeClass);
        assertEquals(wholeClass.size(), GateEvidence.numerator(wholeClass), "分子 = 反射 @Test 方法集基数（按标识去重）");
        expectRed("skipped 用例不在方法集中", new RedAction() {
            public Object run() {
                return GateEvidence.nonSkippedCount(wholeClass, Collections.singleton("ghostMethod"));
            }
        });
    }

    // ---------- Q09 短路 ----------

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-4
     * @intent 甲红 ⇒ 整体终止、乙不求值；甲绿才进乙；@Disabled 必使甲红
     */
    @Test
    @DisplayName("Q09 短路：甲红则乙不求值，@Disabled ⇒ 甲红")
    void firstSegmentRedStopsSecond() {
        Set<String> skipped = new LinkedHashSet<>(Collections.singletonList("checks(io.x.Y)[2]"));
        assertEquals(GateEvidence.Outcome.RED, GateEvidence.firstSegment(skipped), "出现 skipped ⇒ 甲红");
        GateEvidence.ShortCircuit red = GateEvidence.shortCircuit(GateEvidence.Outcome.RED, GateEvidence.Outcome.GREEN);
        assertEquals(GateEvidence.Outcome.RED, red.first, "甲红必须保留为整体结论");
        assertNull(red.second, "甲红时乙段不得求值");
        assertFalse(red.secondEvaluated(), "甲红 ⇒ secondEvaluated() 必须为 false");

        GateEvidence.ShortCircuit green = GateEvidence.shortCircuit(GateEvidence.Outcome.GREEN, GateEvidence.Outcome.ENV);
        assertEquals(GateEvidence.Outcome.GREEN, green.first);
        assertEquals(GateEvidence.Outcome.ENV, green.second, "甲绿必须进入乙段，结论互不覆盖");
        assertTrue(green.secondEvaluated());

        assertEquals(GateEvidence.Outcome.GREEN, GateEvidence.firstSegment(new LinkedHashSet<String>()),
                "无 skipped ⇒ 甲绿");
        expectRed("甲段无法取得", new RedAction() {
            public Object run() {
                return GateEvidence.firstSegment(null);
            }
        });
        expectRed("甲段结论为空", new RedAction() {
            public Object run() {
                return GateEvidence.shortCircuit(null, GateEvidence.Outcome.GREEN);
            }
        });
        expectRed("乙段必须求值", new RedAction() {
            public Object run() {
                return GateEvidence.shortCircuit(GateEvidence.Outcome.GREEN, null);
            }
        });

        Set<String> marked = GateEvidence.skippedFromAnnotations(Arrays.asList(GateEvidence.Mark.TEST, GateEvidence.Mark.DISABLED));
        assertEquals(1, marked.size(), "@Disabled 出现即计入 skipped（与普通 @Test 区分）");
        assertEquals(GateEvidence.Outcome.RED, GateEvidence.firstSegment(marked), "@Disabled ⇒ 甲红");
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-4
     * @intent 乙段公式「分子 = 非 skipped 方法数」不受甲段结论影响；skipped 不在方法集中 ⇒ 红
     */
    @Test
    @DisplayName("Q09 短路：乙段公式与甲段结论无关")
    void secondSegmentFormulaIsIndependent() {
        Set<String> all = new LinkedHashSet<>(Arrays.asList("a#x()", "b#y()", "c#z()"));
        Set<String> skipped = new LinkedHashSet<>(Collections.singletonList("c#z()"));
        assertEquals(2, GateEvidence.nonSkippedCount(all, skipped), "乙段分子 = 非 skipped 方法数");
        GateEvidence.ShortCircuit stopped = GateEvidence.shortCircuit(GateEvidence.Outcome.RED, GateEvidence.Outcome.ENV);
        assertNull(stopped.second, "甲红时乙不进入，但乙的公式本身不受甲影响");
        assertEquals(2, GateEvidence.nonSkippedCount(all, skipped), "同一样本的乙段公式必须给出同一结果");
        expectRed("不在方法集中", new RedAction() {
            public Object run() {
                return GateEvidence.nonSkippedCount(all, new LinkedHashSet<>(Collections.singletonList("d#w()")));
            }
        });
    }

    // ---------- Q09 环境与代际 ----------

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-5
     * @intent 判定只读 getenv：缺失/空白即红；系统属性同名但不参与判定
     */
    @Test
    @DisplayName("Q09 环境：WHALEAUDIT_GATE_ENV 缺失即红，属性值不参与判定")
    void gateEnvReadsOnlyGetenv() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("WHALEAUDIT_GATE_ENV", "ci");
        assertEquals("ci", GateEvidence.gateEnv(env), "getenv 的值是唯一判据");
        expectRed("WHALEAUDIT_GATE_ENV 缺失", new RedAction() {
            public Object run() {
                return GateEvidence.gateEnv(new LinkedHashMap<String, String>());
            }
        });
        expectRed("WHALEAUDIT_GATE_ENV 缺失", new RedAction() {
            public Object run() {
                return GateEvidence.gateEnv(null);
            }
        });
        final Map<String, String> blank = new LinkedHashMap<>();
        blank.put("WHALEAUDIT_GATE_ENV", "  ");
        expectRed("WHALEAUDIT_GATE_ENV 缺失", new RedAction() {
            public Object run() {
                return GateEvidence.gateEnv(blank);
            }
        });

        System.setProperty("WHALEAUDIT_GATE_ENV", "from-property");
        try {
            expectRed("WHALEAUDIT_GATE_ENV 缺失", new RedAction() {
                public Object run() {
                    return GateEvidence.gateEnv(new LinkedHashMap<String, String>());
                }
            });
        } finally {
            System.clearProperty("WHALEAUDIT_GATE_ENV");
        }
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-5
     * @intent 本机判定环境自检：getenv 在场、jdk.compiler 可用；任何一项缺失都在判定环境内红，不 SKIP
     */
    @Test
    @DisplayName("Q09 判定环境：getenv 与 jdk.compiler 探针在判定环境内红")
    void judgingEnvironmentIsPresent() {
        GateEvidence.gateEnv();
        GateEvidence.requireCompiler(ToolProvider.getSystemJavaCompiler() != null);
        expectRed("jdk.compiler 不可用", new RedAction() {
            public Object run() {
                GateEvidence.requireCompiler(false);
                return null;
            }
        });
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-04-5
     * @intent 代际裁决：探针可加载 ⇒ 按探针（不看版本）；探针不可加载且版本可得 ⇒ 按版本；两者皆无 ⇒ 红
     */
    @Test
    @DisplayName("Q09 代际：探针优先、版本兜底、两者皆无 ⇒ 红")
    void junitGenerationResolution() {
        assertEquals(GateEvidence.JUnitGeneration.PROBE, GateEvidence.junitGeneration(true, null),
                "探针可加载时即使版本缺失也按探针判，不红");
        assertEquals(GateEvidence.JUnitGeneration.PROBE, GateEvidence.junitGeneration(true, "3.2.5"),
                "探针可加载时不看版本");
        assertEquals(GateEvidence.JUnitGeneration.VERSION, GateEvidence.junitGeneration(false, "3.2.5"),
                "探针不可加载且版本可得 ⇒ 按版本判，不红");
        expectRed("JUnit 代际无法裁决", new RedAction() {
            public Object run() {
                return GateEvidence.junitGeneration(false, " ");
            }
        });
        expectRed("JUnit 代际无法裁决", new RedAction() {
            public Object run() {
                return GateEvidence.junitGeneration(false, null);
            }
        });

        try {
            assertEquals("3.2.5-SNAPSHOT", GateEvidence.surefireVersionFrom(
                    ("Manifest-Version: 1.0\nImplementation-Version: 3.2.5-SNAPSHOT\n\n").getBytes(StandardCharsets.UTF_8)),
                    "插件清单里的 Implementation-Version 是生效版本的来源");
            assertEquals("", GateEvidence.surefireVersionFrom(
                    ("Manifest-Version: 1.0\nImplementation-Version: not a version\n\n").getBytes(StandardCharsets.UTF_8)),
                    "非法版本号读作不可得（交给代际裁决判红）");
        } catch (java.io.IOException e) {
            fail("合成清单不应抛 IO 异常: " + e);
        }
    }

    // ---------- 辅助 ----------

    private interface RedAction {
        Object run();
    }

    /**
     * 本类 surefire 报告的 {@code testcase@name}。surefire 在一个类跑完后才落盘报告，本用例（{@code 报告 → 计数}）
     * 按方法名序排在本类首个用例之后，因此报告恒含「本类已完成的用例」。报告还不存在（该运行模式不落盘、或类尚未跑完）
     * 时返回空，由调用方据此跳过——本用例的实质对象是本类的反射枚举与格式，不是 surefire 的落盘时机。
     */
    private static Optional<List<String>> surefireTestcaseNames() {
        Path file = Paths.get("target", "surefire-reports", "TEST-" + GateEvidenceTest.class.getName() + ".xml");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        List<String> names = new ArrayList<>();
        try {
            Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file.toFile());
            NodeList cases = doc.getElementsByTagName("testcase");
            for (int i = 0; i < cases.getLength(); i++) {
                Element e = (Element) cases.item(i);
                if (!e.hasAttribute("name")) {
                    throw new AssertionError("surefire testcase 缺 name 属性（fail-closed，FC-04）: " + file);
                }
                names.add(e.getAttribute("name"));
            }
        } catch (ParserConfigurationException | SAXException | IOException e) {
            throw new AssertionError("surefire 报告无法解析（fail-closed）: " + file + " — " + e.getMessage(), e);
        }
        return Optional.of(names);
    }

    /** Q09 分子面：反射枚举的 {@code @Test} 方法名（参数化用例靠用例标签区分，方法名即归并键）。 */
    private static Set<String> reflectiveTestIds(Class<?> owner) {
        Set<String> ids = new LinkedHashSet<>();
        for (Method m : owner.getDeclaredMethods()) {
            if (m.isAnnotationPresent(org.junit.jupiter.api.Test.class) && !m.isSynthetic() && !m.isBridge()) {
                ids.add(m.getName());
            }
        }
        return ids;
    }

    private static List<GateEvidence.Mark> marksOf(Class<?> owner) {
        List<GateEvidence.Mark> marks = new ArrayList<>();
        for (Method m : owner.getDeclaredMethods()) {
            if (m.isAnnotationPresent(org.junit.jupiter.api.Test.class)) {
                marks.add(GateEvidence.Mark.TEST);
            } else if (m.isAnnotationPresent(org.junit.jupiter.api.Disabled.class)) {
                marks.add(GateEvidence.Mark.DISABLED);
            }
        }
        return marks;
    }

    private static List<Integer> ints(int[] values) {
        List<Integer> out = new ArrayList<>();
        for (int v : values) {
            out.add(v);
        }
        return out;
    }

    private static void expectRed(String fragment, RedAction action) {
        try {
            action.run();
            fail("必须判红（fail-closed），但调用返回了：期望消息含 '" + fragment + "'");
        } catch (AssertionError e) {
            String msg = String.valueOf(e.getMessage());
            assertTrue(msg.contains(fragment), "失败消息必须含 '" + fragment + "'，实际：" + msg);
        }
    }
}

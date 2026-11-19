package io.github.boyingliu01.whaleaudit.gateext;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import io.github.boyingliu01.whaleaudit.api.RuleConfig;
import io.github.boyingliu01.whaleaudit.api.Violation;
import io.github.boyingliu01.whaleaudit.api.WhaleRule;
import io.github.boyingliu01.whaleaudit.rules.WhaleRules;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WhaleRule SPI 签名锁定（REQ-M0A-04 / SPI-①…⑩）。
 *
 * <p><b>锁定边界</b>：本断言锁的是 <b>public 实例方法面</b>；public 实例字段与构造器
 * <b>不在面内</b>，因此「全量公开面已被锁定」的说法不成立。契约集从 {@link WhaleRule}
 * 运行时推导（不硬编码方法名），加入新规则或新方法（若属契约集）零维护。</p>
 *
 * <p><b>静态副作用</b>：加载实现类会触发静态初始化。{@link #setUp()} 快照被测类的
 * {@code public static} 字段、{@link #restoreStaticFields()} 机械比对并恢复，因此可以断言
 * 「public static 字段未被改动」——<b>这不证明不存在其他静态副作用</b>（非 public 静态状态
 * 与 I/O 不在快照面内），PR 描述不得据此宣称「无静态状态被改动」。</p>
 */
class SpiSignatureLockTest {

    private static final Class<?> SPI = WhaleRule.class;

    private final Map<Field, Object> snapshot = new LinkedHashMap<Field, Object>();

    /** 快照范围：被测类及其外部密封类的 public static 非 final 字段（final 常量无法被反射改写）。 */
    private static boolean inSnapshotSurface(Field f) {
        return Modifier.isPublic(f.getModifiers()) && Modifier.isStatic(f.getModifiers())
                && !Modifier.isFinal(f.getModifiers());
    }

    private static List<Class<?>> snapshotClasses() {
        List<Class<?>> out = new ArrayList<Class<?>>(registryClasses());
        for (Class<?> c : registryClasses()) {
            if (c.getEnclosingClass() != null && !out.contains(c.getEnclosingClass())) {
                out.add(c.getEnclosingClass());
            }
        }
        return out;
    }

    private static List<Class<?>> registryClasses() {
        List<Class<?>> out = new ArrayList<Class<?>>();
        for (WhaleRule r : WhaleRules.defaults()) {
            if (!out.contains(r.getClass())) {
                out.add(r.getClass());
            }
        }
        return out;
    }

    @BeforeEach
    void setUp() throws IllegalAccessException {
        for (Class<?> c : snapshotClasses()) {
            for (Field f : c.getDeclaredFields()) {
                if (inSnapshotSurface(f)) {
                    f.setAccessible(true);
                    snapshot.put(f, f.get(null));
                }
            }
        }
    }

    @AfterEach
    void restoreStaticFields() throws IllegalAccessException {
        List<String> changed = new ArrayList<String>();
        for (Map.Entry<Field, Object> e : snapshot.entrySet()) {
            Object now = e.getKey().get(null);
            if (now != e.getValue()) {
                changed.add(e.getKey().getName() + ": " + e.getValue() + " → " + now);
                e.getKey().set(null, e.getValue());
            }
        }
        assertTrue(changed.isEmpty(), "被测规则的 public static 非 final 字段被反射加载改动（已恢复）：" + changed
                + "。该断言只覆盖 public static 非 final 字段，不证明无其他静态副作用");
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-1 AC-M0A-03-5
     * @intent 契约集从接口运行时推导且非空；注册表内每个实现的公开实例方法面都 ⊂ 契约集
     */
    @Test
    @DisplayName("SPI 契约：注册表内真实规则的公开实例方法面不越界")
    void realRulesMatchDerivedContract() {
        Map<String, Method> contract = SpiView.contract(SPI);
        assertFalse(contract.isEmpty(), "SPI 契约集不得为空（fail-closed）");
        List<String> problems = new ArrayList<String>();
        List<Class<?>> classes = registryClasses();
        if (classes.isEmpty()) {
            problems.add("注册表为 null 或为空（fail-closed）");
        }
        assertEquals(WhaleRules.defaults().size(), classes.size(),
                "注册表内含同一实例类的多个注册项 ⇒ 按类去重后与规则数不等（fail-closed）");
        for (Class<?> c : classes) {
            problems.addAll(SpiView.violations(c, SPI));
        }
        assertTrue(problems.isEmpty(), "真实规则公开方法面越界（不得加白名单收场）：\n  "
                + String.join("\n  ", problems));
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-3
     * @intent 注册表即权威：空注册表、id 重复、byId 不一致一律红，且不得读作「无规则即合规」
     */
    @Test
    @DisplayName("SPI 契约：注册表空/重复/查表不一致一律红")
    void registryIsAuthoritativeOrRed() {
        List<String> realIds = new ArrayList<String>();
        List<Object> realLookups = new ArrayList<Object>();
        for (WhaleRule r : WhaleRules.defaults()) {
            realIds.add(r.id());
            realLookups.add(WhaleRules.byId(r.id()));
        }
        assertTrue(SpiView.registryProblems(WhaleRules.defaults(), realLookups, realIds).isEmpty(),
                "真实注册表必须自洽");

        List<String> empty = SpiView.registryProblems(Collections.emptyList(),
                Collections.emptyList(), Collections.emptyList());
        assertEquals(1, empty.size(), "空注册表必须红: " + empty);
        assertTrue(empty.get(0).contains("fail-closed"), empty.get(0));

        List<String> dupIds = new ArrayList<String>(Arrays.asList("WH1", "WH1"));
        List<Object> dupLookups = new ArrayList<Object>(Arrays.asList("a", "b"));
        List<String> dup = SpiView.registryProblems(Arrays.asList("a", "b"), dupLookups, dupIds);
        assertTrue(containsFragment(dup, "重复"), "id 重复必须红: " + dup);

        List<String> mismatched = SpiView.registryProblems(Arrays.asList("a"), Arrays.asList("z"),
                Arrays.asList("WH1"));
        assertTrue(containsFragment(mismatched, "不一致"), "byId 与实例不一致必须红: " + mismatched);
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-4 SPI-① SPI-②
     * @intent 经基类（①）或子类（②）新增 public 方法都必须判定违规
     */
    @Test
    @DisplayName("SPI-① SPI-②：基类/子类新增 public 方法 ⇒ 违规")
    void extraPublicMethodIsViolation() {
        assertTrue(SpiView.violations(Fixture.class, Fixture.Spi.class).isEmpty(),
                "干净夹具必须合规: " + SpiView.violations(Fixture.class, Fixture.Spi.class));
        assertTrue(containsFragment(SpiView.violations(ExtraInBase.class, Fixture.Spi.class), "extraInBase"),
                "基类新增 public 方法必须违规");
        assertTrue(containsFragment(SpiView.violations(ExtraInSub.class, Fixture.Spi.class), "extraInSub"),
                "子类新增 public 方法必须违规");
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-4 SPI-③
     * @intent 协变收窄返回类型合规（返回类型按可赋值性判定，不进签名比较）
     */
    @Test
    @DisplayName("SPI-③：协变收窄返回类型 ⇒ 合规")
    void covariantNarrowingIsLegal() {
        assertTrue(SpiView.violations(Covariant.class, Fixture.Spi.class).isEmpty(),
                "协变收窄必须合规: " + SpiView.violations(Covariant.class, Fixture.Spi.class));
        Method narrow = SpiView.publicInstanceSurface(Covariant.class, Fixture.Spi.class).get("build()");
        Method wide = SpiView.contract(Fixture.Spi.class).get("build()");
        assertEquals(SpiView.signature(wide), SpiView.signature(narrow),
                "签名不含返回类型：协变收窄不改变签名");
        assertEquals(String.class, narrow.getReturnType(), "夹具必须是收窄后的返回类型");
        assertFalse(wide.getReturnType() == narrow.getReturnType(), "夹具必须真的收窄");
        assertTrue(wide.getReturnType().isAssignableFrom(narrow.getReturnType()), "契约返回类型必须接纳收窄类型");
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-4 SPI-④
     * @intent 返回类型与 SPI 声明不相容 ⇒ 编译期即被拦下（javax.tools，JDK 自带）
     */
    @Test
    @DisplayName("SPI-④：返回类型不相容 ⇒ javac 编译失败")
    void incompatibleReturnTypeFailsCompilation() {
        String src = badSrc();
        assertEquals(4, src.split("\n").length, "夹具源码必须是真的四行（避免拼接把覆写吞掉）: " + src);
        assertTrue(src.contains("public Object build()"), "夹具必须真的把返回类型写宽（SPI 声明 String，实现返回 Object）: " + src);
        List<String> ok = compile("spi.Ok",
                "package spi; public final class Ok implements spi.Base.Spi {"
                        + " public String name() { return \"ok\"; }"
                        + " public String build() { return \"b\"; } }");
        assertTrue(ok.isEmpty(), "控样必须能编译通过（否则编译面本身不可用，判红）: " + ok);
        List<String> errors = compile("spi.Bad", src);
        assertFalse(errors.isEmpty(), "返回类型不相容的覆写必须在编译期失败（若通过，说明夹具写错）: " + errors);
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-4 SPI-⑤
     * @intent 以不同参数重载 SPI 方法名 ⇒ 违规（签名按参数序列，不按方法名）
     */
    @Test
    @DisplayName("SPI-⑤：不同参数重载 SPI 名 ⇒ 违规")
    void overloadWithDifferentParamsIsViolation() {
        List<String> v = SpiView.violations(Overload.class, Fixture.Spi.class);
        assertTrue(containsFragment(v, "name(java.lang.String)"), "重载必须按签名点名: " + v);
        assertTrue(containsFragment(v, "重载公开方法"), "重载必须判为新增公开方法: " + v);
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-4 SPI-⑥ SPI-⑦
     * @intent Object 方法（toString）不计；public static 常量与静态方法不计
     */
    @Test
    @DisplayName("SPI-⑥ SPI-⑦：Object 方法与静态成员不计")
    void objectMethodsAndStaticsAreIgnored() {
        assertTrue(SpiView.violations(WithObjectMethod.class, Fixture.Spi.class).isEmpty(),
                "覆写 toString 不得判违规: " + SpiView.violations(WithObjectMethod.class, Fixture.Spi.class));
        assertTrue(SpiView.violations(WithStatics.class, Fixture.Spi.class).isEmpty(),
                "public static 常量/方法不得判违规: " + SpiView.violations(WithStatics.class, Fixture.Spi.class));
        assertFalse(SpiView.contract(Fixture.Spi.class).containsKey("toString()"),
                "契约集必须排除 Object 已有签名");
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-4 SPI-⑧
     * @intent default 方法的合法覆写合规；未覆写也不是违规（契约集含 default）
     */
    @Test
    @DisplayName("SPI-⑧：cacheable() 合法覆写 ⇒ 合规")
    void legalDefaultOverrideIsCompliant() {
        assertTrue(SpiView.contract(Fixture.Spi.class).containsKey("cacheable()"),
                "default 方法必须进契约集");
        assertTrue(SpiView.violations(OverrideDefault.class, Fixture.Spi.class).isEmpty(),
                "合法覆写 default 必须合规: " + SpiView.violations(OverrideDefault.class, Fixture.Spi.class));
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-4 SPI-⑪
     * @intent 父类实现 SPI、子类未覆写 ⇒ 契约方法仍进实现面（签名漂移可判），且不因「未声明」判违规
     */
    @Test
    @DisplayName("SPI-⑪：父类实现 SPI、子类未覆写 ⇒ 合法且签名面完整")
    void inheritedSpiImplementationIsNotAViolation() {
        assertTrue(SpiView.publicInstanceSurface(SubOfBase.class, Fixture.Spi.class).containsKey("build()"),
                "父类一侧的 SPI 覆写必须进实现面，否则「签名漂移」无从判定: "
                        + SpiView.publicInstanceSurface(SubOfBase.class, Fixture.Spi.class).keySet());
        assertTrue(SpiView.violations(SubOfBase.class, Fixture.Spi.class).isEmpty(),
                "未覆写的契约方法既不是新增也不是签名漂移: "
                        + SpiView.violations(SubOfBase.class, Fixture.Spi.class));
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-4 SPI-⑫
     * @intent 最坏继承形态：父类实现对 SPI 的覆写，同时经非 SPI 接口带来 default ⇒ 父类覆写不判新增、外部 default 不判违规
     */
    @Test
    @DisplayName("SPI-⑫：父类 SPI 覆写 + 子类外部 default 接口 ⇒ 两侧都不判违规")
    void foreignDefaultOnSubclassDoesNotResurfaceInheritedOverrides() {
        assertTrue(SpiView.publicInstanceSurface(WithForeignDefault.class, Fixture.Spi.class).containsKey("build()"),
                "父类的 SPI 覆写必须留在实现面（否则父类侧的签名漂移无从判定）");
        assertFalse(SpiView.publicInstanceSurface(WithForeignDefault.class, Fixture.Spi.class)
                        .containsKey("foreignDefault()"),
                "外部接口 default 不属于本实现的公开面: "
                        + SpiView.publicInstanceSurface(WithForeignDefault.class, Fixture.Spi.class).keySet());
        assertTrue(SpiView.violations(WithForeignDefault.class, Fixture.Spi.class).isEmpty(),
                "两类方法都不得判违规: " + SpiView.violations(WithForeignDefault.class, Fixture.Spi.class));
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-4 SPI-⑨
     * @intent 经非 SPI 接口获得的 default 方法不计（否则顺带 Comparable 就会假红）
     */
    @Test
    @DisplayName("SPI-⑨：非 SPI 来源的接口 default 方法 ⇒ 不计")
    void foreignInterfaceDefaultIsIgnored() {
        assertTrue(SpiView.violations(WithForeignDefault.class, Fixture.Spi.class).isEmpty(),
                "非 SPI 接口 default 不得判违规: "
                        + SpiView.violations(WithForeignDefault.class, Fixture.Spi.class));
        assertFalse(SpiView.contract(Fixture.Spi.class).containsKey("foreignDefault()"),
                "契约集只能来自 SPI 及其父接口");
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-4 SPI-⑩
     * @intent 注册表为空 ⇒ 红（不是「无规则即合规」）
     */
    @Test
    @DisplayName("SPI-⑩：注册表为空 ⇒ 红")
    void emptyRegistryIsRed() {
        assertTrue(SpiView.registryProblems(null, Collections.emptyList(), Collections.emptyList())
                .get(0).contains("fail-closed"), "null 注册表必须 fail-closed");
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-8 AC-M0A-03-7
     * @intent 锁定面只含 public 实例方法：public 实例字段、构造器、包私有类都不在面内
     */
    @Test
    @DisplayName("SPI 边界：字段/构造器/包私有类不在锁定面内")
    void lockSurfaceIsPublicInstanceMethodsOnly() {
        Map<String, Method> surface = SpiView.publicInstanceSurface(WithFieldAndCtor.class, Fixture.Spi.class);
        for (String sig : surface.keySet()) {
            assertFalse(sig.contains("<init>"), "构造器不得进方法面");
        }
        assertTrue(surface.containsKey("name()"), "public 实例方法必须在面内: " + surface.keySet());
        boolean sawPublicField = false;
        for (Field f : WithFieldAndCtor.class.getDeclaredFields()) {
            sawPublicField |= Modifier.isPublic(f.getModifiers()) && !Modifier.isStatic(f.getModifiers());
        }
        assertTrue(sawPublicField, "夹具必须含 public 实例字段，才能证明它不在方法面内");
    }

    /**
     * @test REQ-M0A-04
     * @covers AC-M0A-03-5
     * @intent 零维护：契约集与实现面都不出现具体规则类名，新增规则无需改断言
     */
    @Test
    @DisplayName("SPI 零维护：契约与判定面不含任何具体规则类名")
    void contractHasNoHardCodedRuleNames() {
        for (String sig : SpiView.contract(SPI).keySet()) {
            for (String starter : GuardInvariantsTest.RULES_STARTERS) {
                assertFalse(sig.contains(starter), "契约集不得硬编码规则类名：" + sig);
            }
        }
        Set<String> ids = new LinkedHashSet<String>();
        for (WhaleRule r : WhaleRules.defaults()) {
            ids.add(r.id());
        }
        assertEquals(GuardInvariantsTest.RULES_STARTERS.size(), ids.size(),
                "启动清单与注册表逐条相等（缺项或多项都红）: " + ids);
    }

    // ---------- 夹具：不进注册表，只作为 checker 的输入 ----------

    private static boolean containsFragment(List<String> lines, String fragment) {
        for (String l : lines) {
            if (l.contains(fragment)) {
                return true;
            }
        }
        return false;
    }

    /** SPI-④ 的被测源：SPI 声明 {@code String build()}，实现把返回类型写宽成 {@code Object}。 */
    private static String badSrc() {
        return "package spi; public final class Bad implements spi.Base.Spi {\n"
                + " public String name() { return \"x\"; }\n"
                + " public Object build() { return \"b\"; }\n"
                + "}\n";
    }

    /** 用内存文件系统编译，返回 ERROR 诊断（空 = 编译通过）。 */
    private static List<String> compile(final String className, String src) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return Collections.singletonList("javax.tools 编译器不可用（fail-closed）");
        }
        String baseSrc = "package spi; public class Base {"
                + " public interface Spi { String name(); String build();"
                + " default String cacheable() { return \"yes\"; } } }";
        DiagnosticCollector<JavaFileObject> diag = new DiagnosticCollector<JavaFileObject>();
        StandardJavaFileManager fm = compiler.getStandardFileManager(diag, null, StandardCharsets.UTF_8);
        List<JavaFileObject> units = new ArrayList<JavaFileObject>();
        units.add(new Source("spi.Base", baseSrc));
        units.add(new Source(className, src));
        Path out = null;
        try {
            out = Files.createTempDirectory("spi-④");
            List<String> opts = Arrays.asList("-d", out.toString(), "-proc:none");
            boolean ok = compiler.getTask(null, fm, diag, opts, null, units).call();
            List<String> errors = new ArrayList<String>();
            for (Diagnostic<? extends JavaFileObject> d : diag.getDiagnostics()) {
                if (d.getKind() == Diagnostic.Kind.ERROR) {
                    errors.add(d.getSource() == null ? d.getMessage(null) : d.getSource().getName()
                            + ":" + d.getLineNumber() + " " + d.getMessage(null));
                }
            }
            if (ok && errors.isEmpty()) {
                return errors;
            }
            return errors.isEmpty() ? Collections.singletonList("编译失败但无 ERROR 诊断（fail-closed）") : errors;
        } catch (Exception e) {
            return Collections.singletonList("内存编译异常（fail-closed）: " + e);
        } finally {
            try {
                fm.close();
            } catch (Exception ignored) {
                // 关闭失败不影响判定结论
            }
            deleteQuietly(out);
        }
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        File[] files = dir.toFile().listFiles();
        if (files != null) {
            for (File f : files) {
                f.delete();
            }
        }
        dir.toFile().delete();
    }

    /** 内存源文件（Q08 无关，仅为 javax.tools 提供单位）。 */
    private static final class Source extends SimpleJavaFileObject {
        private final String code;

        Source(String name, String code) {
            super(URI.create("string:///" + name.replace('.', '/') + Kind.SOURCE.extension), Kind.SOURCE);
            this.code = code;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return code;
        }
    }

    /** 与 {@link WhaleRule} 同形的两方法接口，避免夹具依赖 Druid 类型。 */
    public interface FixtureSpi {
        String name();

        Object build();

        default String cacheable() {
            return "yes";
        }
    }

    public static class Fixture {
        /** 与 {@link WhaleRule} 同形的两方法接口。 */
        public interface Spi extends FixtureSpi {
            @Override
            String name();
        }

        static String describe(Object unused) {
            return "clean";
        }

        public static class Base implements Fixture.Spi {
            @Override
            public String name() {
                return "n";
            }

            @Override
            public Object build() {
                return "b";
            }
        }
    }

    public static class ExtraInBase extends Fixture.Base {
        public String extraInBase() {
            return "x";
        }
    }

    /** 只继承 {@link Fixture.Base} 对 SPI 的实现，一条都不覆写。 */
    public static class SubOfBase extends Fixture.Base {
    }

    public static class ExtraInSub extends ExtraInBase {
        public String extraInSub() {
            return "x";
        }
    }

    public static class Covariant extends Fixture.Base {
        @Override
        public String build() {
            return "narrow";
        }
    }

    public static class Overload extends Fixture.Base {
        public String name(String arg) {
            return arg;
        }
    }

    public static class WithObjectMethod extends Fixture.Base {
        @Override
        public String toString() {
            return name();
        }
    }

    public static class WithStatics extends Fixture.Base {
        public static final String ID = "WH-X";

        public static String helper() {
            return ID;
        }
    }

    public static class OverrideDefault extends Fixture.Base {
        @Override
        public String cacheable() {
            return "no";
        }
    }

    public interface Foreign {
        default String foreignDefault() {
            return "f";
        }
    }

    /** 只继承 {@link Foreign} 的 default，不自行声明——否则它就是「实现类新增的 public 方法」。 */
    public static class WithForeignDefault extends Fixture.Base implements Foreign {
    }

    public static class WithFieldAndCtor extends Fixture.Base {
        public String exposed;

        public WithFieldAndCtor() {
            this.exposed = "e";
        }
    }
}

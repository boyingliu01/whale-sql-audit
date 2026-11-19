package io.github.boyingliu01.whaleaudit.gateext;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Q08/Q09 的 SPI 签名面判定内核（REQ-M0A-04）：契约集从 {@code WhaleRule.class} 运行时推导，
 * 实现面沿继承链收集「声明的 public 实例方法」，链上遇到 SPI 接口或 {@code Object} 即停。
 *
 * <p>推导侧与校验侧共用 {@link #signature}，因此「父接口为子类做的声明」不会被判违规；
 * 返回类型单独按可赋值性判定（允许协变收窄）。</p>
 */
final class SpiView {

    private SpiView() {
    }

    /** 签名 = 方法名 + 擦除后的参数类型序列（JLS 定义，不含返回类型）。 */
    static String signature(Method m) {
        StringBuilder sb = new StringBuilder(m.getName());
        sb.append('(');
        Class<?>[] ps = m.getParameterTypes();
        for (int i = 0; i < ps.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(ps[i].getName());
        }
        return sb.append(')').toString();
    }

    static boolean counted(Method m) {
        return Modifier.isPublic(m.getModifiers()) && !Modifier.isStatic(m.getModifiers())
                && !m.isBridge() && !m.isSynthetic();
    }

    /** SPI 契约集：接口自身 + 可传递父接口的 abstract 与 default 方法，排除 Object 已声明者。 */
    static Map<String, Method> contract(Class<?> spi) {
        if (!spi.isInterface()) {
            throw new AssertionError("SPI 契约权威源必须是接口（fail-closed）: " + spi.getName());
        }
        Map<String, Method> out = new LinkedHashMap<>();
        List<Class<?>> queue = new ArrayList<>();
        Set<Class<?>> seen = new LinkedHashSet<>();
        queue.add(spi);
        while (!queue.isEmpty()) {
            Class<?> c = queue.remove(0);
            if (!seen.add(c)) {
                continue;
            }
            for (Method m : c.getDeclaredMethods()) {
                if (counted(m)) {
                    out.put(signature(m), m);
                }
            }
            queue.addAll(Arrays.asList(c.getInterfaces()));
        }
        out.keySet().removeAll(objectSignatures());
        if (out.isEmpty()) {
            throw new AssertionError("SPI 契约集为空（fail-closed）: " + spi.getName());
        }
        return out;
    }

    private static Set<String> objectSignatures() {
        Set<String> out = new LinkedHashSet<>();
        for (Method m : Object.class.getDeclaredMethods()) {
            if (Modifier.isPublic(m.getModifiers()) && !Modifier.isStatic(m.getModifiers())
                    && !m.isBridge() && !m.isSynthetic()) {
                out.add(signature(m));
            }
        }
        return out;
    }

    /**
     * 沿继承链收集声明的 public 实例方法，到 SPI 接口 / {@code Object} 即停。
     * 非 SPI 来源的接口 default 方法一律丢弃（否则顺带 {@code implements Comparable} 就会假红）。
     */
    static Map<String, Method> publicInstanceSurface(Class<?> impl, Class<?> spi) {
        Map<String, Method> out = new LinkedHashMap<>();
        List<Class<?>> foreignInterfaces = new ArrayList<>();
        for (Class<?> c = impl; c != null && c != Object.class; c = c.getSuperclass()) {
            if (c == spi) {
                break;
            }
            for (Method m : c.getDeclaredMethods()) {
                if (!counted(m)) {
                    continue;
                }
                Method prev = out.get(signature(m));
                if (prev == null || prev.getReturnType().isAssignableFrom(m.getReturnType())) {
                    out.put(signature(m), m);
                }
            }
            for (Class<?> i : c.getInterfaces()) {
                if (i != spi) {
                    foreignInterfaces.add(i);
                }
            }
        }
        Set<String> objectSigs = objectSignatures();
        for (String s : new ArrayList<>(out.keySet())) {
            if (objectSigs.contains(s)) {
                out.remove(s);
            }
        }
        Set<String> foreignDeclared = new LinkedHashSet<>();
        for (Class<?> i : allInterfaces(foreignInterfaces)) {
            for (Method m : i.getDeclaredMethods()) {
                if (counted(m)) {
                    foreignDeclared.add(signature(m));
                    if (!out.containsKey(signature(m))) {
                        out.put(signature(m), m);
                    }
                }
            }
        }
        for (String s : foreignDeclared) {
            if (!Modifier.isAbstract(out.get(s).getModifiers()) && out.get(s).getDeclaringClass() != impl) {
                out.remove(s);
            }
        }
        return out;
    }

    private static Set<Class<?>> allInterfaces(List<Class<?>> roots) {
        Set<Class<?>> out = new LinkedHashSet<>();
        List<Class<?>> queue = new ArrayList<>(roots);
        while (!queue.isEmpty()) {
            Class<?> c = queue.remove(0);
            if (out.add(c)) {
                queue.addAll(Arrays.asList(c.getInterfaces()));
            }
        }
        return out;
    }

    /**
     * 违规清单（逐条点名）：公开实例方法面 ⊄ 契约集，或同名参数签名但返回类型与契约不相容。
     * 空清单 = 合规。
     */
    static List<String> violations(Class<?> impl, Class<?> spi) {
        Map<String, Method> contract = contract(spi);
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Method> e : publicInstanceSurface(impl, spi).entrySet()) {
            Method declared = contract.get(e.getKey());
            if (declared == null) {
                out.add(impl.getName() + "#" + e.getKey() + " 不在 SPI 契约集内（新增/重载公开方法）");
                continue;
            }
            if (!declared.getReturnType().isAssignableFrom(e.getValue().getReturnType())) {                out.add(impl.getName() + "#" + e.getKey() + " 返回类型 " + e.getValue().getReturnType().getName()
                        + " 不可赋值给契约返回类型 " + declared.getReturnType().getName()
                        + "（在源码侧无法通过编译，不可构造可加载类）");
            }
        }
        return Collections.unmodifiableList(out);
    }

    /** 注册表校验：null/空、id 重复、{@code byId} 不一致，一律红并点名。 */
    static List<String> registryProblems(List<?> defaults, List<Object> lookups, List<String> ids) {
        List<String> out = new ArrayList<>();
        if (defaults == null || defaults.isEmpty()) {
            out.add("注册表为 null 或为空（fail-closed）：不得据此判「无规则即合规」");
            return out;
        }
        if (ids.size() != defaults.size() || lookups.size() != defaults.size()) {
            out.add("注册表枚举无法解析：defaults=" + defaults.size() + " ids=" + ids.size()
                    + " lookups=" + lookups.size());
            return out;
        }
        Map<String, Object> byId = new LinkedHashMap<>();
        for (int i = 0; i < defaults.size(); i++) {
            Object prev = byId.put(ids.get(i), defaults.get(i));
            if (prev != null) {
                out.add("注册表 id 重复：" + ids.get(i));
            }
            if (lookups.get(i) != defaults.get(i)) {
                out.add("byId(" + ids.get(i) + ") 与注册表实例不一致");
            }
        }
        return Collections.unmodifiableList(out);
    }
}

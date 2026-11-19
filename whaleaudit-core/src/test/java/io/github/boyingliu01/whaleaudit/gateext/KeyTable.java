package io.github.boyingliu01.whaleaudit.gateext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Q06 取键表：10 行按序首命中，键集恒为 {@code K0…K9}；{@code blocked:K7c}/{@code blocked:K7d}
 * 是非键阻塞态，{@code X0}（未定义出口）不是键、只以异常表达。
 *
 * <p>阻塞出口闭合：{@code K7c} 可重取（补齐三重门后从头重取一次）；{@code K7d} 为终态，不重取，
 * 升级设计裁定并保留原始证据。</p>
 */final class KeyTable {

    /** 只列可达键：K3/K4/K5 不被任何一行产出——第 10 行之前的组合已被前 9 行穷尽。 */
    enum Key {
        K0, K1, K2, K6, K7, K8, K9
    }

    enum Blocked {
        K7C("K7c"), K7D("K7d");

        final String label;

        Blocked(String label) {
            this.label = label;
        }
    }

    /** 一次复核结论的封闭三值。 */
    enum Verdict {
        FALSE_POSITIVE("误报"),
        REAL_VIOLATION("真违规"),
        UNDER_REVIEW("存疑待决");

        final String label;

        Verdict(String label) {
            this.label = label;
        }
    }

    /** 取键输入：三重门 = 新信源命中 ∧ 修正版旧路命中 ∧ 两路差分成立。 */
    static final class Facts {
        final boolean newHit;
        final boolean fixedHit;
        /** 差分成立（三重门的第三项）。原样保留，不变式由构造器校验，不在构造时改写。 */
        final boolean diffHolds;
        final boolean codeRegion;
        final boolean crossLayer;
        final Verdict verdict;

        Facts(boolean newHit, boolean fixedHit, boolean diffHolds, boolean codeRegion,
              boolean crossLayer, Verdict verdict) {
            this.newHit = newHit;
            this.fixedHit = fixedHit;
            this.diffHolds = diffHolds;
            this.codeRegion = codeRegion;
            this.crossLayer = crossLayer;
            this.verdict = verdict;
        }

        /** 三重门三合取：差分只有两路都命中时才有意义，故在读取点求值（不是构造点硬编码）。 */
        boolean tripleGate() {
            return newHit && fixedHit && diffHolds;
        }

        /**
         * 便捷构造：差分固定为 true——调用方传两个命中位时说的就是「两路都命中过」
         * （{@code Q07}：差分非空是说明，不是触发条件）。要用非缺省差分，必须走 6 参构造器，
         * 否则会静默跳过 {@code blocked:K7c}。{@code crossLayer} 不设默认——它在代码区分支里决定 K8/K9。
         */
        static Facts of(boolean newHit, boolean fixedHit, boolean codeRegion, boolean crossLayer, Verdict v) {
            return new Facts(newHit, fixedHit, true, codeRegion, crossLayer, v);
        }
    }

    /**
     * 取键结果。{@link #blocked} 非 null 时为阻塞态（不是键）；{@link #key} 非 null 时为键。
     */
    static final class Result {
        final Key key;
        final Blocked blocked;

        private Result(Key key, Blocked blocked) {
            if ((key == null) == (blocked == null)) {
                throw new AssertionError("取键结果必须是「键 xor 阻塞态」（fail-closed）: key=" + key + " blocked=" + blocked);
            }
            this.key = key;
            this.blocked = blocked;
        }

        static Result key(Key k) {
            return new Result(k, null);
        }

        static Result blocked(Blocked b) {
            return new Result(null, b);
        }

        boolean isBlocked() {
            return blocked != null;
        }

        /** 出口标签：键名或 {@code blocked:K7c}/{@code blocked:K7d}。 */
        String label() {
            return blocked == null ? key.name() : "blocked:" + blocked.label;
        }

        @Override
        public String toString() {
            return label();
        }
    }

    private KeyTable() {
    }

    /**
     * 按 Q06 唯一表取键（按序首命中）。无一命中 ⇒ {@code X0}，以 {@link AssertionError} 表达（不是键）。
     *
     * <p>第 2 行只对「双路命中但差分不成立」生效；单路命中不经三重门，直接落 K1/K2/K6。</p>
     */
    static Result pick(Facts f) {
        if (f.verdict == null) {
            throw new AssertionError("复核结论为空（fail-closed）：结论是封闭三值之一，不得缺失");
        }
        if (!f.newHit && !f.fixedHit) {
            return Result.key(Key.K0);
        }
        if (!f.newHit || !f.fixedHit) {
            // K1/K2 只属于「仅新信源命中」这一支：两路都命中时先落三重门判定（第 2 行），永远到不了这里。
            if (f.newHit) {
                return Result.key(f.crossLayer ? Key.K1 : Key.K2);
            }
            return Result.key(Key.K6);
        }
        if (!f.tripleGate()) {
            return Result.blocked(Blocked.K7C);
        }
        if (f.verdict == Verdict.UNDER_REVIEW) {
            return Result.blocked(Blocked.K7D);
        }
        if (!f.codeRegion) {
            // K7 只认「非代码区 ∧ 误报」：非代码区不构成越层/合法之分，故不看 crossLayer（Facts.of 的缺省值不该决定取键）。
            if (f.verdict == Verdict.FALSE_POSITIVE) {
                return Result.key(Key.K7);
            }
        } else {
            return Result.key(f.crossLayer ? Key.K8 : Key.K9);
        }
        // 双路命中 ∧ 三重门成立 ∧ 非代码区 ∧ 真违规：上表无对应行 ⇒ fail-closed，不得降格成 K7。
        throw new AssertionError("未定义出口 X0（fail-closed）：" + describe(f));
    }

    /**
     * {@code K7c} 重取：补齐三重门后从头重取一次。
     *
     * <p>可达集以本表实现为准 = {@code K7/K8/K9} 与「保持 {@code blocked:K7c}」。
     * 契约把 {@code K1/K2} 也列入可达集，那是按上表字面读出的，而第 2 行先于第 4/5 行——
     * 只对新信源命中的输入会在第 2 行之前就落 {@code K1/K2}，根本不会进 {@code K7c}。
     * 故 {@code K1/K2} 在此为**不可构造**而非漏判：补上它们只会让可达集变成「除 K0/K6 外全部」，
     * 失去断言意义。</p>
     *
     * <p>重取撞上终态 {@code K7d}、或退化为 {@code K0/K6}，都说明「补齐三重门」的前提被破坏 ⇒ 红。</p>
     */
    static Result rePickAfterGateFix(Facts completed) {
        Result r = pick(completed);
        if (r.blocked == Blocked.K7C) {
            return r;
        }
        if (r.blocked == Blocked.K7D) {
            throw new AssertionError("K7c 重取撞上终态 K7d（fail-closed，不得由重取改变结论）：" + describe(completed));
        }
        if (r.key == Key.K0 || r.key == Key.K6) {
            throw new AssertionError("K7c 补齐三重门后的重取结果越界（fail-closed）：" + r + "，输入 " + describe(completed));
        }
        return r;
    }

    static List<String> allKeyNames() {
        List<String> out = new ArrayList<>();
        for (Key k : Key.values()) {
            out.add(k.name());
        }
        return Collections.unmodifiableList(out);
    }

    static String describe(Facts f) {
        return "{new=" + f.newHit + ", fixed=" + f.fixedHit + ", diff=" + f.diffHolds
                + ", triple=" + f.tripleGate() + ", code=" + f.codeRegion
                + ", crossLayer=" + f.crossLayer + ", verdict=" + f.verdict + "}";
    }
}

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
        final boolean tripleGate;
        final boolean codeRegion;
        final boolean crossLayer;
        final Verdict verdict;

        Facts(boolean newHit, boolean fixedHit, boolean tripleGate, boolean codeRegion,
              boolean crossLayer, Verdict verdict) {
            this.newHit = newHit;
            this.fixedHit = fixedHit;
            this.tripleGate = tripleGate;
            this.codeRegion = codeRegion;
            this.crossLayer = crossLayer;
            this.verdict = verdict;
        }

        static Facts of(boolean newHit, boolean fixedHit, boolean codeRegion, boolean crossLayer, Verdict v) {
            return new Facts(newHit, fixedHit, newHit && fixedHit, codeRegion, crossLayer, v);
        }
    }

    /**
     * 取键结果。{@link #blocked} 非 null 时为阻塞态（不是键）；{@link #key} 非 null 时为键。
     */
    static final class Result {
        final Key key;
        final Blocked blocked;

        private Result(Key key, Blocked blocked) {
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
     * 按 Q06 唯一表取键（按序首命中）。无敌命中 ⇒ {@code X0}，以 {@link AssertionError} 表达（不是键）。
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
            if (f.newHit) {
                return Result.key(f.crossLayer ? Key.K1 : Key.K2);
            }
            return Result.key(Key.K6);
        }
        if (!f.tripleGate) {
            return Result.blocked(Blocked.K7C);
        }
        if (f.verdict == Verdict.UNDER_REVIEW) {
            return Result.blocked(Blocked.K7D);
        }
        if (!f.codeRegion) {
            if (f.verdict == Verdict.FALSE_POSITIVE) {
                return Result.key(Key.K7);
            }
        } else {
            return Result.key(f.crossLayer ? Key.K8 : Key.K9);
        }
        throw new AssertionError("未定义出口 X0（fail-closed）：" + describe(f));
    }

    /**
     * {@code K7c} 重取：补齐三重门后从头重取一次；结果只可能是 K1/K2/K7/K8/K9。
     * 仍缺三重门 ⇒ 保持 {@code blocked:K7c}。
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
        return "{new=" + f.newHit + ", fixed=" + f.fixedHit + ", triple=" + f.tripleGate
                + ", code=" + f.codeRegion + ", crossLayer=" + f.crossLayer + ", verdict=" + f.verdict + "}";
    }
}

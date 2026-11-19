package io.github.boyingliu01.whaleaudit.gateext;

/**
 * 子串搜索的唯一实现：逐起点、逐位全等比对，不做归一化、大小写折叠或正则解释。
 *
 * <p>第二信源的判定建立在「逐位相等」这一可复核的语义上：命中即两侧字符一字不差。</p>
 */
final class ExactSearch {

    private ExactSearch() {
    }

    /** 在 {@code hay} 的 {@code [from, hay.length())} 中查找 {@code needle} 的首个起点；未命中返回 -1。 */
    static int indexOf(String hay, String needle, int from) {
        int hn = hay.length();
        int nn = needle.length();
        int last = hn - nn;
        for (int i = Math.max(from, 0); i <= last; i++) {
            if (matchesAt(hay, i, needle)) {
                return i;
            }
        }
        return -1;
    }

    static int indexOf(String hay, String needle) {
        return indexOf(hay, needle, 0);
    }

    static int indexOf(String hay, char c) {
        for (int i = 0; i < hay.length(); i++) {
            if (hay.charAt(i) == c) {
                return i;
            }
        }
        return -1;
    }

    static int indexOf(String hay, char c, int from) {
        for (int i = Math.max(from, 0); i < hay.length(); i++) {
            if (hay.charAt(i) == c) {
                return i;
            }
        }
        return -1;
    }

    static int lastIndexOf(String hay, char c) {
        for (int i = hay.length() - 1; i >= 0; i--) {
            if (hay.charAt(i) == c) {
                return i;
            }
        }
        return -1;
    }

    static boolean contains(String hay, String needle) {
        return indexOf(hay, needle, 0) >= 0;
    }

    static boolean startsWith(String hay, String prefix) {
        return hay.length() >= prefix.length() && matchesAt(hay, 0, prefix);
    }

    static boolean startsWith(String hay, String prefix, int from) {
        return from >= 0 && hay.length() - from >= prefix.length() && matchesAt(hay, from, prefix);
    }

    static boolean endsWith(String hay, String suffix) {
        int start = hay.length() - suffix.length();
        return start >= 0 && matchesAt(hay, start, suffix);
    }

    private static boolean matchesAt(String hay, int at, String needle) {
        for (int j = 0; j < needle.length(); j++) {
            if (hay.charAt(at + j) != needle.charAt(j)) {
                return false;
            }
        }
        return true;
    }
}

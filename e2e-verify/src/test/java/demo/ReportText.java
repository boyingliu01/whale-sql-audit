package demo;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 报告文本的归一化（时间戳/版本行抹平、行尾统一、幂等）。
 *
 * <p>2026-12-02 从 {@code MySqlReportBaseline} 抽出：该文件 1228 行超过 1150 行上限，
 * 而这一组是纯文本处理、与进程管理无关，抽取不触碰任何并发逻辑。</p>
 *
 * <p>归一化必须幂等：{@code normalize(normalize(x)) == normalize(x)}。
 * 基线文件就是归一化后的文本，重复应用不能继续改写。</p>
 */
final class ReportText {

    /** UTF-8 BOM 字符。 */
    static final char BOM_CODE_POINT = '\uFEFF';

    private ReportText() {
    }

    /** 去掉开头的 BOM（Windows 抓取的报告会带），null 原样返回。 */
    static String stripBom(String text) {
        return text != null && !text.isEmpty() && text.charAt(0) == BOM_CODE_POINT
                ? text.substring(1)
                : text;
    }

    static final Pattern LOG_TIMESTAMP = Pattern.compile("^\\d{2}:\\d{2}:\\d{2}\\.\\d{3} ");

    static final String VERSION_BANNER_PREFIX = "whaleAudit 真实场景验证 · 被测版本 ";

    static final Pattern VERSION_BANNER = Pattern.compile(
            "^(\\s*" + Pattern.quote(VERSION_BANNER_PREFIX) + ")(\\S+)(\\s*)$");

    static final String VERSION_PLACEHOLDER = "<VERSION>";

    static final String TIMESTAMP_PLACEHOLDER = "HH:mm:ss.SSS ";

    static String normalize(String raw) {
        if (raw == null) {
            throw new IllegalStateException("待归一化的文本为 null；"
                    + "正常路径下 stdout 不会是 null（子进程已退出且读到了 EOF），出现 null 说明取输出的环节出了问题。");
        }
        String unix = raw.replace("\r\n", "\n").replace('\r', '\n');
        boolean endsWithNewline = unix.endsWith("\n");
        String[] parts = unix.split("\n", -1);
        List<String> normalized = new ArrayList<String>();
        int versionHits = 0;
        for (int i = 0; i < contentLineCount(parts.length, endsWithNewline); i++) {
            String stamped = LOG_TIMESTAMP.matcher(parts[i])
                    .replaceFirst(Matcher.quoteReplacement(TIMESTAMP_PLACEHOLDER));
            Matcher banner = VERSION_BANNER.matcher(stamped);
            if (banner.matches()) {
                versionHits++;
                normalized.add(banner.group(1) + VERSION_PLACEHOLDER + banner.group(3));
            } else {
                normalized.add(stamped);
            }
        }
        if (versionHits != 1) {
            throw new IllegalStateException(versionBannerError(versionHits));
        }
        return joinLines(normalized, endsWithNewline);
    }

    static int contentLineCount(int partsLength, boolean endsWithNewline) {
        return endsWithNewline ? partsLength - 1 : partsLength;
    }

    static String joinLines(List<String> lines, boolean endsWithNewline) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(lines.get(i));
        }
        if (endsWithNewline) {
            sb.append('\n');
        }
        return sb.toString();
    }

    static String versionBannerError(int hits) {
        return "版本标识行命中数必须恰好为 1（实际 " + hits
                + "）。命中 0 次说明 banner 被删或改名；命中多次说明豁免范围被放宽——"
                + "两者都必须判失败，不能默默放过。";
    }
}

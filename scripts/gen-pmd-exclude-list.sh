#!/usr/bin/env bash
#
# 从实际 PMD 扫描输出生成排除清单（.pmd-exclude-list）。
#
# 为什么用「实际输出」而不是写死的 glob：
#   PMD 7 的 --exclude-file-list 只认**精确路径**（`**/target/**` 这种 glob 不生效，
#   实测 2026-12-15：加 glob 后仍是 1195 条）。而构建产物文件名带哈希/版本，
#   无法预先枚举。因此按「PMD 报出来的文件里，哪些落在构建目录下」来生成——
#   这样清单与真实工作树一致，不依赖对 naming 的猜测。
#
# 为什么排除的是「构建产物」而不是「规则」：
#   target/ 已被 .gitignore 忽略，里面的 .java 是注解处理器产物（JMH 的 *_jmhTest.java），
#   改不了也不该改。对它们跑 PMD 只会产生无法修复的噪声，而噪声会让真违规淹没。
#
# 与 .wc-java-lint.yaml 同源：那份文件是本仓库对 Java 静态检查排除什么的声明，
# 但只有 wc-java-lint 会读它；本机未装 wc-java-lint 时走 legacy 臂，legacy 臂不读仓库配置。
# 本脚本产出的清单是同一口径在 PMD 侧的可执行落地。
#
# 用法：bash scripts/gen-pmd-exclude-list.sh
set -uo pipefail

OUT=".pmd-exclude-list"
RULESET="category/java/errorprone.xml"
TMP="$(mktemp)"
trap 'rm -f "$TMP"' EXIT

if ! command -v pmd >/dev/null 2>&1; then
    echo "错误：需要 pmd（未安装）" >&2
    exit 2
fi

pmd check -d . -R "$RULESET" -f csv > "$TMP" 2>/dev/null || true
if [ ! -s "$TMP" ]; then
    echo "错误：PMD 未产生任何输出（fail-closed，不写空清单）" >&2
    exit 2
fi

{
    echo "# 构建产物与 JMH 注解处理器生成代码（非手写源码，PMD 命中无法修复）"
    echo "# 由 scripts/gen-pmd-exclude-list.sh 从实际扫描输出生成，勿手改"
    python3 - "$TMP" <<'PY'
import csv, sys
rows = list(csv.reader(open(sys.argv[1])))[1:]
files = sorted({r[2] for r in rows if len(r) > 2 and ('/target/' in r[2] or '/jmh_generated/' in r[2])})
for f in files:
    print(f)
PY
} > "$OUT"

COUNT=$(grep -vc '^#' "$OUT" || true)
echo "已写出 $OUT：排除 $COUNT 个构建产物文件"

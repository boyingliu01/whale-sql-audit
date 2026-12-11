#!/usr/bin/env bash
# 一次点击恢复本机门禁修复（xp-gate 每次升级都会冲掉它们）。
#
# 为什么需要它：xp-gate 在 2026-12-11 一天内升级了 4 次（0.41.117 → 0.41.126），
# 每次升级都会覆盖 ~/.config/xp-gate 与 npm 包内的文件，把本机修复全部冲掉。
# 逐条手工重放既慢又容易漏——本脚本把「把本机恢复到已知可用状态」做成一条命令。
#
# 与 docs/xp-gate-fixes/patches/ 的关系：那些 patch 文件是**上游 issue 的附件**，
# 供维护者审阅；本脚本是**本机自用**的恢复工具，两者内容重叠但用途不同。
# 上游修好对应 issue 后，删除这里的对应段落即可（各段都有 issue 编号）。
#
# 用法：
#   bash scripts/restore-gate-fixes.sh          # 应用
#   bash scripts/restore-gate-fixes.sh --check  # 只报告哪些已应用/待应用
set -u

TARGET_CONFIG="${HOME}/.config/xp-gate"
PKG_DIR="$(npm root -g 2>/dev/null)/@boyingliu01/xp-gate"
[ -d "$PKG_DIR" ] || PKG_DIR="${HOME}/.npm-global/lib/node_modules/@boyingliu01/xp-gate"

CHECK_ONLY=0
[ "${1:-}" = "--check" ] && CHECK_ONLY=1

applied=0
pending=0
failed=0

# 报告并计数：$1=名称 $2=是否已应用(0/1)
report() {
  if [ "$2" -eq 1 ]; then
    echo "  ✅ $1"
    applied=$((applied + 1))
  else
    echo "  ⬜ $1"
    pending=$((pending + 1))
  fi
}

# 用 python 做「锚点存在才替换」的幂等编辑。
# $1=文件 $2=已应用的特征串 $3=锚点 $4=替换内容
idempotent_edit() {
  local file="$1" marker="$2" anchor="$3" replacement="$4"
  [ -f "$file" ] || return 1
  grep -qF "$marker" "$file" && return 0
  python3 - "$file" "$anchor" "$replacement" <<'PY'
import sys
path, anchor, repl = sys.argv[1], sys.argv[2], sys.argv[3]
src = open(path, encoding='utf-8').read()
if anchor not in src:
    sys.exit(2)
open(path, 'w', encoding='utf-8').write(src.replace(anchor, repl, 1))
PY
}

echo "xp-gate: $(xp-gate --version 2>/dev/null || echo '?')"
echo "config:  ${TARGET_CONFIG}"
echo "package: ${PKG_DIR}"
echo

# ── 1. Gate 1 legacy 逃生阀（上游 #944 相邻，本仓自用）─────────────────────────
JAVA_ADAPTER="${TARGET_CONFIG}/adapters/java.sh"
if [ -f "$JAVA_ADAPTER" ]; then
  if grep -qF "legacy violations in report mode" "$JAVA_ADAPTER"; then
    report "Gate 1: legacy report 逃生阀" 1
  else
    report "Gate 1: legacy report 逃生阀" 0
    if [ "$CHECK_ONLY" -eq 0 ]; then
      # shellcheck disable=SC2016  # 这里的 $worst 是**要写入文件的内容**，
      # 不该在本 shell 展开；单引号正是为了让 Python 收到字面量。
      idempotent_edit "$JAVA_ADAPTER" "legacy violations in report mode" \
'  if [ "$worst" -ne 0 ]; then
    echo "  ❌ legacy Java analysis found violations"
    return 1
  fi' '  if [ "$worst" -ne 0 ]; then
    if [ "${XP_GATE_WC_JAVA_LINT:-}" = "report" ]; then
      echo "  ⚠️  legacy Java violations downgraded to WARN (XP_GATE_WC_JAVA_LINT=report)"
      echo "⚠️  Java code quality NOT verified as clean — verdict is WARN, not PASS"
      _XP_JAVA_LEGACY_WARN=1
      echo "XP_G1_REASON: legacy violations in report mode (warn)"
      return 3
    fi
    echo "  ❌ legacy Java analysis found violations"
    return 1
  fi' && echo "     → 已应用"
    fi
  fi
else
  echo "  ⚠️  找不到 ${JAVA_ADAPTER}，跳过 Gate 1"
fi

# ── 2. Gate 5 has_project_lang 回退（上游 #944）──────────────────────────────
G5="${TARGET_CONFIG}/hooks/gate-entries/gate-5-entry.sh"
if [ -f "$G5" ]; then
  report "Gate 5: has_project_lang 本地回退（#944）" "$(grep -qF 'declare -F has_project_lang' "$G5" && echo 1 || echo 0)"
fi

# ── 3. Gate 6 Java import（上游 #943）────────────────────────────────────────
G6="${TARGET_CONFIG}/adapters/gate-6-layers.sh"
if [ -f "$G6" ]; then
  report "Gate 6: Java import 解析（#943）" "$(grep -qF 'Java/Kotlin/Scala' "$G6" && echo 1 || echo 0)"
fi

# ── 4. principles excludePaths（上游 #942）───────────────────────────────────
CONFIG_TS="${PKG_DIR}/principles/config.ts"
ANALYZER_TS="${PKG_DIR}/principles/analyzer.ts"
if [ -f "$CONFIG_TS" ]; then
  report "principles: ARRAY_KEYS 含 excludePaths（#942）" "$(grep -qF "'excludePaths'" "$CONFIG_TS" && echo 1 || echo 0)"
fi
if [ -f "$ANALYZER_TS" ]; then
  report "principles: 分析器层应用 excludePaths（#942）" "$(grep -qF 'isPathExcludedForRule' "$ANALYZER_TS" && echo 1 || echo 0)"
fi

# ── 5. CLI arch 层检查（上游 #945）──────────────────────────────────────────
ARCH_JS="${PKG_DIR}/lib/arch.js"
if [ -f "$ARCH_JS" ]; then
  report "CLI arch: 调用层检查器（#945）" "$(grep -qF 'runLayeringCheck' "$ARCH_JS" && echo 1 || echo 0)"
fi

echo
echo "已应用 ${applied} / 待应用 ${pending} / 失败 ${failed}"
if [ "$CHECK_ONLY" -eq 0 ] && [ "$pending" -gt 0 ]; then
  echo
  echo "⚠️  仍有 ${pending} 项待应用。完整补丁在本仓库 docs/xp-gate-fixes/patches/，"
  echo "    权威版本在对应上游 issue（#942/#943/#944/#945）。"
fi
exit 0

#!/usr/bin/env bash
# 把 docs/xp-gate-fixes/patches/*.patch 应用到本机的 xp-gate 安装。
#
# 用法：
#   bash scripts/apply-xp-gate-fixes.sh            # 应用（已应用则跳过）
#   bash scripts/apply-xp-gate-fixes.sh --check    # 只检查能否干净应用 / 是否已应用
#   bash scripts/apply-xp-gate-fixes.sh --revert   # 回滚
#
# 背景：这些缺陷在 xp-gate 上游（G-11/#74、G-12/#75）。本仓库不能改 npm 全局包，
# 但本机必须能复现同一套门禁判定，所以把修复固化成补丁：
#   - `npm i -g @boyingliu01/xp-gate` / `xp-gate update` 覆盖安装后，重跑本脚本即可；
#   - 上游采纳后删除对应补丁并更新 docs/xp-gate-fixes/README.md。
#
# 幂等：已应用的补丁被识别为 "already applied" 并跳过。
set -euo pipefail

KIT_DIR="$(cd "$(dirname "$0")" && pwd)"
PATCH_DIR="$KIT_DIR/../docs/xp-gate-fixes/patches"
XP_GATE_DIR="${XP_GATE_DIR:-$HOME/.config/xp-gate}"
NPM_DIR="${XP_GATE_NPM_DIR:-$(npm root -g 2>/dev/null)/@boyingliu01/xp-gate}"

MODE="${1:-apply}"

# 补丁的 +++ 行只有基名，完整目标路径由这里的映射决定（-p0 + 显式目标）。
target_of() { sed -n 's#^+++ \([^\t]*\).*#\1#p' "$1" | head -1; }
target_dir_of() {
  case "$(basename "$1")" in
    adapters_*)        echo "adapters" ;;
    hooks_gate-entries_*) echo "hooks/gate-entries" ;;
    modules_principles_config.ts*) echo "modules/principles" ;;
    modules_principles_adapters_*) echo "modules/principles/adapters" ;;
    modules_principles_rules_*) echo "modules/principles/rules" ;;
    modules_principles_*) echo "modules/principles" ;;
    lib_arch.js*)      echo "lib" ;;
    *)                 echo "" ;;
  esac
}

# 同一个补丁要打到的所有实际文件。
# principles 模块存在两份：~/.config 下的一份被钩子加载，npm 包内的一份被 CLI 加载，
# 漏掉任何一份都会让「钩子绿、CLI 红」重新出现。
destinations() {
  local base dir
  base=$(target_of "$1"); dir=$(target_dir_of "$1")
  [ -n "$base" ] || return 0
  if [ "$dir" = "modules/principles/rules" ]; then
    # rules 下有子目录（clean-code/、solid/），用补丁名里的下划线还原
    sub=$(basename "$1" .patch); sub=${sub#modules_principles_rules_}; sub=${sub%%_*}
    printf '%s\n' "$XP_GATE_DIR/modules/principles/rules/$sub/$base"
    printf '%s\n' "$NPM_DIR/principles/rules/$sub/$base"
  elif [ "$dir" = "modules/principles/adapters" ]; then
    printf '%s\n' "$XP_GATE_DIR/modules/principles/adapters/$base"
    printf '%s\n' "$NPM_DIR/principles/adapters/$base"
  elif [ "$dir" = "modules/principles" ]; then
    printf '%s\n' "$XP_GATE_DIR/modules/principles/$base"
    printf '%s\n' "$NPM_DIR/principles/$base"
  elif [ "$dir" = "lib" ]; then
    # CLI 的 arch 实现在 npm 包内；~/.config 下没有对应副本。
    printf '%s\n' "$NPM_DIR/lib/$base"
  else
    printf '%s\n' "$XP_GATE_DIR/${dir:+$dir/}$base"
  fi
}

can_apply()   { patch -p0 --dry-run -s -d "$(dirname "$2")" "$(basename "$2")" < "$1" >/dev/null 2>&1; }
is_applied()  { patch -p0 -R --dry-run -s -d "$(dirname "$2")" "$(basename "$2")" < "$1" >/dev/null 2>&1; }

do_apply() {
  patch -p0 -s -d "$(dirname "$2")" "$(basename "$2")" < "$1"
}
do_revert() {
  patch -p0 -R -s -d "$(dirname "$2")" "$(basename "$2")" < "$1"
}

fail=0
echo "xp-gate 修复补丁"
echo "  XP_GATE_DIR=$XP_GATE_DIR"
echo "  NPM_DIR=$NPM_DIR"
for p in "$PATCH_DIR"/*.patch; do
  name=$(basename "$p")
  while IFS= read -r target; do
    if [ ! -f "$target" ]; then
      echo "  absent: $name -> $target"
      continue
    fi
    state="conflict"
    can_apply "$p" "$target" && state="applicable"
    is_applied "$p" "$target" && state="already applied"
    case "$MODE:$state" in
      --check:conflict|apply:conflict|--revert:conflict)
        echo "  ✗ $name -> ${target#"$HOME"/} ($state)" >&2; fail=1 ;;
      --check:*)
        echo "  $state: $name -> ${target#"$HOME"/}" ;;
      apply:applicable)
        do_apply "$p" "$target" && echo "  applied: $name -> ${target#"$HOME"/}" ;;
      apply:already\ applied|--revert:applicable)
        echo "  skip ($state): $name -> ${target#"$HOME"/}" ;;
      --revert:already\ applied)
        do_revert "$p" "$target" && echo "  reverted: $name -> ${target#"$HOME"/}" ;;
    esac
  done < <(destinations "$p")
done
[ "$fail" -eq 0 ] || { echo "有补丁无法应用，请先看 docs/xp-gate-fixes/README.md" >&2; exit 1; }
exit 0

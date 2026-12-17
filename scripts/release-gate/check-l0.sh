#!/usr/bin/env bash
#
# whaleAudit L0 发布门禁
#
# 目的：证明「生产发布制品里根本没有 whaleAudit」。
# 语义：fail-closed —— 六项检查全部 PASS 才返回 0；缺证据、工具缺失、无法判定
#       一律按失败处理。本脚本不提供 --skip，跳过检查等于放弃这层保证。
#
# 用法与证据生成方式见同目录 README.md。
# 退出码：0 = 全部通过；1 = 至少一项失败/缺证据；2 = 参数错误。

set -uo pipefail

TOKEN="whaleaudit"
# Hikari adapter must be absent even when its class is relocated or stripped of
# the whaleAudit package name; the pool package is also a release-time signal.
ARTIFACT_PATTERN="${TOKEN}|HikariAuditDataSource|com[./]zaxxer[./]hikari"
FORBIDDEN_PATTERN="${ARTIFACT_PATTERN}|com\.zaxxer:HikariCP"
PROJECT_ROOT="."
DEP_TREE=""
FILTERS_FILE=""
STARTUP_LOG=""
THREAD_DUMP=""
JMX_LIST=""
SBOM_PROD=""
SBOM_DEV=""
JSON_OUT=""
ARTIFACTS=()
IMAGE_TARS=()

FAILED=0
RESULT_IDS=()
RESULT_STATUSES=()
RESULT_DETAILS=()

usage() {
    cat <<'EOF'
whaleAudit L0 发布门禁（fail-closed）

必需证据（全部提供；缺任何一项都会导致对应检查失败）：
  --dep-tree FILE         prod 依赖树文本（mvn dependency:tree 的输出）
  --artifact PATH         待发布制品（.jar/.war/.zip/.tar 或解包目录），可重复
  --image-tar FILE        容器镜像 tar（docker save 的产物），可重复；与 --artifact 至少给一个
  --filters-file FILE     生效配置快照，必须包含 filters / druid.filters 键
  --startup-log FILE      prod 启动日志（非空）
  --thread-dump FILE      prod 运行进程的完整线程转储（jcmd <pid> Thread.print）
  --jmx-list FILE         prod 运行进程的完整 MBean 列表（不可只查 whale.audit:*）
  --sbom-prod FILE        prod 制品 SBOM（CycloneDX/SPDX）
  --sbom-dev FILE         dev 制品 SBOM（必须含组件，用于证明对照有效）

可选：
  --project-root DIR      仅用于报告展示，默认 .
  --forbidden-token STR   禁用标识，默认 whaleaudit（大小写不敏感）
  --json FILE             额外输出机器可读结果
  -h, --help              显示本帮助

退出码：0 通过 / 1 失败 / 2 参数错误
EOF
}

die_usage() {
    echo "参数错误：$1" >&2
    echo >&2
    usage >&2
    exit 2
}

need_value() {
    # $1 = option name, $2 = remaining count, $3 = value
    if [ "$2" -lt 2 ] || [ -z "${3:-}" ]; then
        die_usage "$1 需要一个值"
    fi
}

parse_args() {
    while [ $# -gt 0 ]; do
        case "$1" in
            --dep-tree)        need_value "$1" $# "${2:-}"; DEP_TREE="$2"; shift 2 ;;
            --artifact)        need_value "$1" $# "${2:-}"; ARTIFACTS+=("$2"); shift 2 ;;
            --image-tar)       need_value "$1" $# "${2:-}"; IMAGE_TARS+=("$2"); shift 2 ;;
            --filters-file)    need_value "$1" $# "${2:-}"; FILTERS_FILE="$2"; shift 2 ;;
            --startup-log)     need_value "$1" $# "${2:-}"; STARTUP_LOG="$2"; shift 2 ;;
            --thread-dump)     need_value "$1" $# "${2:-}"; THREAD_DUMP="$2"; shift 2 ;;
            --jmx-list)        need_value "$1" $# "${2:-}"; JMX_LIST="$2"; shift 2 ;;
            --sbom-prod)       need_value "$1" $# "${2:-}"; SBOM_PROD="$2"; shift 2 ;;
            --sbom-dev)        need_value "$1" $# "${2:-}"; SBOM_DEV="$2"; shift 2 ;;
            --project-root)    need_value "$1" $# "${2:-}"; PROJECT_ROOT="$2"; shift 2 ;;
            --forbidden-token) need_value "$1" $# "${2:-}"; TOKEN="$2"; shift 2 ;;
            --json)            need_value "$1" $# "${2:-}"; JSON_OUT="$2"; shift 2 ;;
            -h|--help)         usage; exit 0 ;;
            *)                 die_usage "未知参数：$1" ;;
        esac
    done
}

record() {
    local id="$1" status="$2" detail="$3"
    RESULT_IDS+=("$id")
    RESULT_STATUSES+=("$status")
    RESULT_DETAILS+=("$detail")
    if [ "$status" != "PASS" ]; then
        FAILED=1
    fi
}

is_nonempty_file() {
    [ -f "$1" ] && [ -s "$1" ]
}

# 把 jar/war/zip/tar/目录 展开成条目列表（一行一个）
list_artifact_entries() {
    local path="$1"
    case "$path" in
        *.jar|*.war|*.zip)
            if command -v unzip >/dev/null 2>&1; then
                unzip -Z1 "$path" 2>/dev/null
            elif command -v jar >/dev/null 2>&1; then
                jar tf "$path" 2>/dev/null
            else
                return 3
            fi
            ;;
        *.tar)
            tar -tf "$path" 2>/dev/null
            ;;
        *)
            if [ -d "$path" ]; then
                ( cd "$path" && find . -print ) 2>/dev/null
            else
                return 4
            fi
            ;;
    esac
}

check_dep_tree() {
    local id="L0-DEP-TREE"
    if [ -z "$DEP_TREE" ]; then
        record "$id" MISSING "未提供 --dep-tree"
        return
    fi
    if ! is_nonempty_file "$DEP_TREE"; then
        record "$id" MISSING "依赖树文件不存在或为空：$DEP_TREE"
        return
    fi
    if grep -Eiq "$FORBIDDEN_PATTERN" "$DEP_TREE"; then
        local hit
        hit="$(grep -Ei "$FORBIDDEN_PATTERN" "$DEP_TREE" | head -n 1)"
        record "$id" FAIL "依赖树含组件：$hit"
    else
        record "$id" PASS "依赖树未命中 $TOKEN"
    fi
}

check_artifact() {
    local id="L0-ARTIFACT"
    if [ "${#ARTIFACTS[@]}" -eq 0 ] && [ "${#IMAGE_TARS[@]}" -eq 0 ]; then
        record "$id" MISSING "未提供 --artifact 或 --image-tar"
        return
    fi

    local hit="" scanned=0 path entries rc layer
    for path in "${ARTIFACTS[@]}"; do
        if [ ! -e "$path" ]; then
            record "$id" MISSING "制品不存在：$path"
            return
        fi
        entries="$(list_artifact_entries "$path")"
        rc=$?
        if [ "$rc" -eq 3 ]; then
            record "$id" MISSING "缺少 unzip/jar，无法展开制品：$path"
            return
        fi
        if [ "$rc" -ne 0 ]; then
            record "$id" MISSING "无法识别制品类型：$path"
            return
        fi
        scanned=$((scanned + 1))
        hit="$(printf '%s\n' "$entries" | grep -Ei "$ARTIFACT_PATTERN" | head -n 1)"
        if [ -n "$hit" ]; then
            record "$id" FAIL "制品 $path 含组件条目：$hit"
            return
        fi
    done

    for path in "${IMAGE_TARS[@]}"; do
        if ! is_nonempty_file "$path"; then
            record "$id" MISSING "镜像 tar 不存在或为空：$path"
            return
        fi
        scanned=$((scanned + 1))
        # 镜像 tar 的外层只列出 layer.tar，必须逐层展开后再匹配组件文件名。
        # OCI 布局（blobs/sha256/...）不按 layer.tar 命名；识别不到层时必须失败，
        # 否则「没扫到」会被误当成「没有组件」。
        local layers=0
        while IFS= read -r layer; do
            [ -n "$layer" ] || continue
            layers=$((layers + 1))
            hit="$(tar -xOf "$path" "$layer" 2>/dev/null | tar -tf - 2>/dev/null | grep -Ei "$ARTIFACT_PATTERN" | head -n 1)"
            if [ -n "$hit" ]; then
                record "$id" FAIL "镜像 $path 的层 $layer 含组件条目：$hit"
                return
            fi
        done < <(tar -tf "$path" 2>/dev/null | grep -E '(^|/)layer\.tar$')
        if [ "$layers" -eq 0 ]; then
            record "$id" MISSING "镜像 $path 未找到 layer.tar（可能是 OCI 布局）；请改用传统 docker save 格式或同时提供制品扫描"
            return
        fi
    done

    if [ "$scanned" -eq 0 ]; then
        record "$id" MISSING "没有可扫描的制品"
    else
        record "$id" PASS "扫描 $scanned 个制品/镜像，未命中 $TOKEN"
    fi
}

check_filters() {
    local id="L0-FILTERS"
    if [ -z "$FILTERS_FILE" ]; then
        record "$id" MISSING "未提供 --filters-file"
        return
    fi
    if ! is_nonempty_file "$FILTERS_FILE"; then
        record "$id" MISSING "配置快照不存在或为空：$FILTERS_FILE"
        return
    fi
    # 只认真正的配置键，避免注释/文档正文误判
    local key_lines
    key_lines="$(grep -Eiv '^[[:space:]]*(#|!)' "$FILTERS_FILE" \
        | grep -Ei '(^|[^a-zA-Z0-9_.-])(druid\.)?filters[[:space:]]*[=:]' || true)"
    if [ -z "$key_lines" ]; then
        record "$id" MISSING "快照中未出现 filters/druid.filters 键，无法证明生效配置"
        return
    fi
    if printf '%s\n' "$key_lines" | grep -Eiq "$TOKEN"; then
        local hit
        hit="$(printf '%s\n' "$key_lines" | grep -Ei "$TOKEN" | head -n 1)"
        record "$id" FAIL "生效 filters 含组件：$hit"
    else
        record "$id" PASS "生效 filters 不含 $TOKEN"
    fi
}

check_startup_log() {
    local id="L0-STARTUP-LOG"
    if [ -z "$STARTUP_LOG" ]; then
        record "$id" MISSING "未提供 --startup-log"
        return
    fi
    if ! is_nonempty_file "$STARTUP_LOG"; then
        record "$id" MISSING "启动日志不存在或为空：$STARTUP_LOG"
        return
    fi
    local hit
    hit="$(grep -Ei "$TOKEN|whale[._-]audit" "$STARTUP_LOG" | head -n 1)"
    if [ -n "$hit" ]; then
        record "$id" FAIL "启动日志出现组件痕迹：$hit"
    else
        record "$id" PASS "启动日志无组件痕迹"
    fi
}

check_runtime() {
    local id="L0-RUNTIME"
    local failed=0
    local hit

    if [ -z "$THREAD_DUMP" ]; then
        record "$id" MISSING "未提供 --thread-dump"
        failed=1
    elif ! is_nonempty_file "$THREAD_DUMP"; then
        record "$id" MISSING "线程转储不存在或为空：$THREAD_DUMP"
        failed=1
    else
        hit="$(grep -Ei "$TOKEN|whale[._-]audit" "$THREAD_DUMP" | head -n 1)"
        if [ -n "$hit" ]; then
            record "$id" FAIL "线程转储出现组件线程/栈帧：$hit"
            failed=1
        fi
    fi

    if [ -z "$JMX_LIST" ]; then
        [ "$failed" -eq 1 ] || record "$id" MISSING "未提供 --jmx-list"
        failed=1
    elif ! is_nonempty_file "$JMX_LIST"; then
        [ "$failed" -eq 1 ] || record "$id" MISSING "MBean 列表不存在或为空：$JMX_LIST"
        failed=1
    else
        hit="$(grep -Ei "$TOKEN|whale[._-]audit" "$JMX_LIST" | head -n 1)"
        if [ -n "$hit" ]; then
            [ "$failed" -eq 1 ] || record "$id" FAIL "MBean 列表出现组件对象：$hit"
            failed=1
        fi
    fi

    if [ "$failed" -eq 0 ]; then
        record "$id" PASS "无线程名/栈帧/MBean 命中"
    fi
}

check_sbom() {
    local id="L0-SBOM"
    if ! is_nonempty_file "$SBOM_PROD"; then
        record "$id" MISSING "prod SBOM 不存在或为空：${SBOM_PROD:-<未提供>}"
        return
    fi
    if ! is_nonempty_file "$SBOM_DEV"; then
        record "$id" MISSING "dev SBOM 不存在或为空：${SBOM_DEV:-<未提供>}"
        return
    fi
    if grep -Eiq "$TOKEN" "$SBOM_PROD"; then
        record "$id" FAIL "prod SBOM 含组件"
        return
    fi
    if ! grep -Eiq "$TOKEN" "$SBOM_DEV"; then
        record "$id" FAIL "dev SBOM 不含组件，对照组无效，无法证明两份制品不同"
        return
    fi
    record "$id" PASS "prod SBOM 无组件、dev SBOM 有组件"
}

json_escape() {
    printf '%s' "$1" | sed -e 's/\\/\\\\/g' -e 's/"/\\"/g' -e 's/\r//g' -e 's/\n/ /g'
}

write_json() {
    local out="$1" overall="PASS" i sep=""
    [ "$FAILED" -eq 0 ] || overall="FAIL"
    {
        printf '{\n'
        printf '  "gate": "L0",\n'
        printf '  "version": 1,\n'
        printf '  "projectRoot": "%s",\n' "$(json_escape "$PROJECT_ROOT")"
        printf '  "generatedAt": "%s",\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
        printf '  "overall": "%s",\n' "$overall"
        printf '  "checks": [\n'
        for i in "${!RESULT_IDS[@]}"; do
            printf '%s    {"id": "%s", "status": "%s", "detail": "%s"}' \
                "$sep" "$(json_escape "${RESULT_IDS[$i]}")" \
                "$(json_escape "${RESULT_STATUSES[$i]}")" \
                "$(json_escape "${RESULT_DETAILS[$i]}")"
            sep=$',\n'
        done
        printf '\n  ]\n'
        printf '}\n'
    } > "$out"
}

render() {
    local i
    echo "=============================================================="
    echo " whaleAudit L0 发布门禁（fail-closed）"
    echo " project: $PROJECT_ROOT"
    echo " time:    $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "=============================================================="
    for i in "${!RESULT_IDS[@]}"; do
        printf ' %-6s %-16s %s\n' \
            "[${RESULT_STATUSES[$i]}]" "${RESULT_IDS[$i]}" "${RESULT_DETAILS[$i]}"
    done
    echo "--------------------------------------------------------------"
    if [ "$FAILED" -eq 0 ]; then
        echo " 结论：PASS —— 允许发布"
        return 0
    fi
    echo " 结论：FAIL —— 禁止发布（缺证据按失败处理，不存在跳过）"
    return 1
}

main() {
    parse_args "$@"
    check_dep_tree
    check_artifact
    check_filters
    check_startup_log
    check_runtime
    check_sbom
    render
    local rc=$?
    if [ -n "$JSON_OUT" ]; then
        if ! write_json "$JSON_OUT"; then
            echo "错误：无法写入 JSON：$JSON_OUT" >&2
            rc=1
        fi
    fi
    exit "$rc"
}

main "$@"

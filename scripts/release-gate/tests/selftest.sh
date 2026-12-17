#!/usr/bin/env bash
#
# check-l0.sh 的反向自测。
#
# 反向自测的意义：门禁最容易的失效方式不是「漏报某个文件」，而是
# 「无论输入什么都返回 0」。本脚本为六项检查各构造一个违规样本，
# 断言门禁必须失败；同时给一份全绿样本，断言不许误报。
# 任何一条断言失败，门禁视为不可信，不能用于发布。

set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
GATE="$(cd "$HERE/.." && pwd)/check-l0.sh"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/wa-l0-selftest.XXXXXX")"
FAILS=0
CASES=0

trap 'rm -rf "$TMP"' EXIT

if [ ! -r "$GATE" ]; then
    echo "错误：门禁脚本不可读：$GATE" >&2
    exit 2
fi

ok()   { CASES=$((CASES + 1)); echo "  [PASS] $1"; }
bad()  { CASES=$((CASES + 1)); FAILS=$((FAILS + 1)); echo "  [FAIL] $1"; }

# ---------------------------------------------------------------------------
# 全绿样本
# ---------------------------------------------------------------------------
ROOT="$TMP/good"
mkdir -p "$ROOT/artifact/lib" "$ROOT/artifact/com/example"

cat > "$ROOT/dep-tree.txt" <<'EOF'
[INFO] com.example:demo-app:jar:1.0.0
[INFO] +- com.alibaba:druid:jar:1.2.25:compile
[INFO] +- org.slf4j:slf4j-api:jar:1.7.36:compile
[INFO] \- com.h2database:h2:jar:2.2.224:runtime
EOF

: > "$ROOT/artifact/lib/druid-1.2.25.jar"
: > "$ROOT/artifact/lib/slf4j-api-1.7.36.jar"
: > "$ROOT/artifact/com/example/App.class"

cat > "$ROOT/filters.properties" <<'EOF'
# prod effective config snapshot
# whaleAudit must not be registered here
druid.filters=stat,wall
druid.stat.mergeSql=true
EOF

cat > "$ROOT/startup.log" <<'EOF'
2026-11-02 10:00:00 INFO  c.a.d.p.DruidDataSource - {dataSource-1} inited
2026-11-02 10:00:01 INFO  c.e.App - started on port 8080
EOF

cat > "$ROOT/thread-dump.txt" <<'EOF'
2026-11-02 10:05:00
"main" #1 prio=5 os_prio=0 tid=0x000000000001 nid=0x1 runnable
   java.lang.Thread.State: RUNNABLE
	at com.example.App.main(App.java:10)
"http-nio-8080-exec-1" #20 daemon prio=5 os_prio=0 tid=0x000000000002 nid=0x2 waiting
   java.lang.Thread.State: WAITING (parking)
	at java.util.concurrent.locks.LockSupport.park(LockSupport.java:304)
EOF

cat > "$ROOT/jmx.txt" <<'EOF'
java.lang:type=Memory
java.lang:type=Runtime
java.lang:type=Threading
com.example:type=App
EOF

cat > "$ROOT/sbom-prod.json" <<'EOF'
{"bomFormat":"CycloneDX","specVersion":"1.5","components":[
  {"name":"druid","version":"1.2.25"},
  {"name":"slf4j-api","version":"1.7.36"}
]}
EOF

cat > "$ROOT/sbom-dev.json" <<'EOF'
{"bomFormat":"CycloneDX","specVersion":"1.5","components":[
  {"name":"druid","version":"1.2.25"},
  {"name":"whaleaudit-core","version":"0.7.1"}
]}
EOF

DEP_TREE="$ROOT/dep-tree.txt"
ARTIFACT="$ROOT/artifact"
FILTERS="$ROOT/filters.properties"
STARTUP="$ROOT/startup.log"
THREADS="$ROOT/thread-dump.txt"
JMX="$ROOT/jmx.txt"
SBOM_PROD="$ROOT/sbom-prod.json"
SBOM_DEV="$ROOT/sbom-dev.json"

GATE_ARGS=()

build_args() {
    GATE_ARGS=(--project-root "$ROOT")
    [ -n "$DEP_TREE" ]  && GATE_ARGS+=(--dep-tree "$DEP_TREE")
    [ -n "$ARTIFACT" ]  && GATE_ARGS+=(--artifact "$ARTIFACT")
    [ -n "$FILTERS" ]   && GATE_ARGS+=(--filters-file "$FILTERS")
    [ -n "$STARTUP" ]   && GATE_ARGS+=(--startup-log "$STARTUP")
    [ -n "$THREADS" ]   && GATE_ARGS+=(--thread-dump "$THREADS")
    [ -n "$JMX" ]       && GATE_ARGS+=(--jmx-list "$JMX")
    [ -n "$SBOM_PROD" ] && GATE_ARGS+=(--sbom-prod "$SBOM_PROD")
    [ -n "$SBOM_DEV" ]  && GATE_ARGS+=(--sbom-dev "$SBOM_DEV")
}

reset_good() {
    DEP_TREE="$ROOT/dep-tree.txt"
    ARTIFACT="$ROOT/artifact"
    FILTERS="$ROOT/filters.properties"
    STARTUP="$ROOT/startup.log"
    THREADS="$ROOT/thread-dump.txt"
    JMX="$ROOT/jmx.txt"
    SBOM_PROD="$ROOT/sbom-prod.json"
    SBOM_DEV="$ROOT/sbom-dev.json"
}

OUT=""
RC=0
run_gate() {
    OUT="$(bash "$GATE" "$@" 2>&1)"
    RC=$?
}

expect_rc() {
    local name="$1" want="$2"
    if [ "$RC" -eq "$want" ]; then ok "$name（exit=$RC）"; else
        bad "$name：期望 exit=$want，实际 exit=$RC"
        printf '%s\n' "$OUT" | sed 's/^/      /'
    fi
}

expect_result() {
    local name="$1" id="$2" status="$3"
    if printf '%s\n' "$OUT" | grep -Eq "\[$status\][[:space:]]+$id([[:space:]]|$)"; then
        ok "$name（$id=$status）"
    else
        bad "$name：未看到 $id=$status"
        printf '%s\n' "$OUT" | sed 's/^/      /'
    fi
}

echo "== 1. 全绿样本 =="
reset_good; build_args
run_gate "${GATE_ARGS[@]}"
expect_rc "全绿样本通过" 0
if printf '%s\n' "$OUT" | grep -Eq '\[(FAIL|MISSING)\]'; then
    bad "全绿样本出现 FAIL/MISSING"
    printf '%s\n' "$OUT" | sed 's/^/      /'
else
    ok "全绿样本无 FAIL/MISSING"
fi

echo "== 2. 依赖树含组件 =="
cat > "$TMP/bad-dep.txt" <<'EOF'
[INFO] com.example:demo-app:jar:1.0.0
[INFO] +- io.github.boyingliu01:whaleaudit-core:jar:0.7.1:compile
EOF
reset_good; DEP_TREE="$TMP/bad-dep.txt"; build_args
run_gate "${GATE_ARGS[@]}"
expect_rc "依赖树违规必须失败" 1
expect_result "依赖树违规定位正确" L0-DEP-TREE FAIL

echo "== 3. 制品含组件 =="
mkdir -p "$TMP/bad-artifact/lib"
: > "$TMP/bad-artifact/lib/whaleaudit-core-0.7.1.jar"
reset_good; ARTIFACT="$TMP/bad-artifact"; build_args
run_gate "${GATE_ARGS[@]}"
expect_rc "制品违规必须失败" 1
expect_result "制品违规定位正确" L0-ARTIFACT FAIL

echo "== 4. 制品含 Hikari adapter 类名（无包路径） =="
mkdir -p "$TMP/bad-hikari-class"
: > "$TMP/bad-hikari-class/HikariAuditDataSource.class"
reset_good; ARTIFACT="$TMP/bad-hikari-class"; build_args
run_gate "${GATE_ARGS[@]}"
expect_rc "独立 Hikari adapter 类名必须失败" 1
expect_result "Hikari adapter 类名违规定位正确" L0-ARTIFACT FAIL

echo "== 4b. 制品含 Hikari pool 包 =="
mkdir -p "$TMP/bad-hikari-pool/com/zaxxer/hikari"
: > "$TMP/bad-hikari-pool/com/zaxxer/hikari/HikariDataSource.class"
reset_good; ARTIFACT="$TMP/bad-hikari-pool"; build_args
run_gate "${GATE_ARGS[@]}"
expect_rc "Hikari pool 包必须失败" 1
expect_result "Hikari pool 包违规定位正确" L0-ARTIFACT FAIL

echo "== 4c. 依赖树含 Hikari pool =="
printf '%s\n' '[INFO] +- com.zaxxer:HikariCP:jar:5.1.0:compile' > "$TMP/bad-hikari-dep.txt"
reset_good; DEP_TREE="$TMP/bad-hikari-dep.txt"; build_args
run_gate "${GATE_ARGS[@]}"
expect_rc "Hikari pool 依赖必须失败" 1
expect_result "Hikari pool 依赖定位正确" L0-DEP-TREE FAIL

echo "== 5. 生效 filters 含组件 =="
cat > "$TMP/bad-filters.properties" <<'EOF'
druid.filters=stat,whaleAudit,wall
EOF
reset_good; FILTERS="$TMP/bad-filters.properties"; build_args
run_gate "${GATE_ARGS[@]}"
expect_rc "filters 违规必须失败" 1
expect_result "filters 违规定位正确" L0-FILTERS FAIL

echo "== 5. 启动日志有痕迹 =="
cat > "$TMP/bad-startup.log" <<'EOF'
2026-11-02 10:00:00 INFO  c.a.d.p.DruidDataSource - {dataSource-1} inited
2026-11-02 10:00:00 INFO  i.g.b.w.filter.WhaleAuditFilter - whaleAudit filter 初始化完成
EOF
reset_good; STARTUP="$TMP/bad-startup.log"; build_args
run_gate "${GATE_ARGS[@]}"
expect_rc "启动日志违规必须失败" 1
expect_result "启动日志违规定位正确" L0-STARTUP-LOG FAIL

echo "== 6. 线程转储有组件线程 =="
cat > "$TMP/bad-threads.txt" <<'EOF'
"main" #1 prio=5 os_prio=0 tid=0x1 nid=0x1 runnable
"whale-audit-scheduler" #12 daemon prio=5 os_prio=0 tid=0x2 nid=0x2 waiting
EOF
reset_good; THREADS="$TMP/bad-threads.txt"; build_args
run_gate "${GATE_ARGS[@]}"
expect_rc "线程残留必须失败" 1
expect_result "线程残留定位正确" L0-RUNTIME FAIL

echo "== 7. MBean 有组件对象 =="
cat > "$TMP/bad-jmx.txt" <<'EOF'
java.lang:type=Memory
whale.audit:type=Metrics,ds="app"
EOF
reset_good; JMX="$TMP/bad-jmx.txt"; build_args
run_gate "${GATE_ARGS[@]}"
expect_rc "MBean 残留必须失败" 1
expect_result "MBean 残留定位正确" L0-RUNTIME FAIL

echo "== 8. prod SBOM 含组件 =="
cat > "$TMP/bad-sbom-prod.json" <<'EOF'
{"bomFormat":"CycloneDX","components":[{"name":"whaleaudit-core","version":"0.7.1"}]}
EOF
reset_good; SBOM_PROD="$TMP/bad-sbom-prod.json"; build_args
run_gate "${GATE_ARGS[@]}"
expect_rc "prod SBOM 违规必须失败" 1
expect_result "prod SBOM 违规定位正确" L0-SBOM FAIL

echo "== 9. dev SBOM 未真正引入组件（对照无效） =="
reset_good; SBOM_DEV="$ROOT/sbom-prod.json"; build_args
run_gate "${GATE_ARGS[@]}"
expect_rc "对照无效必须失败" 1
expect_result "对照无效定位正确" L0-SBOM FAIL

echo "== 10. 缺证据必须失败（fail-closed） =="
reset_good; THREADS=""; build_args
run_gate "${GATE_ARGS[@]}"
expect_rc "缺线程转储必须失败" 1
expect_result "缺证据标记为 MISSING" L0-RUNTIME MISSING

echo "== 11. 不存在跳过开关 =="
run_gate --skip-check L0-DEP-TREE
expect_rc "未知参数返回 2" 2

echo "== 12. 无参数 / 参数缺值 =="
run_gate
expect_rc "无参数按缺证据失败（exit=1）" 1
if printf '%s\n' "$OUT" | grep -Eq '\[MISSING\][[:space:]]+L0-DEP-TREE'; then
    ok "无参数时逐项标记 MISSING"
else
    bad "无参数时应逐项标记 MISSING"
fi
run_gate --dep-tree
expect_rc "选项缺值返回 2" 2

echo "== 13. JSON 输出 =="
reset_good; build_args
run_gate "${GATE_ARGS[@]}" --json "$TMP/good.json"
expect_rc "带 JSON 输出仍通过" 0
if grep -q '"overall": "PASS"' "$TMP/good.json"; then
    ok "JSON overall=PASS"
else
    bad "JSON overall 不是 PASS"
    sed 's/^/      /' "$TMP/good.json"
fi

reset_good; DEP_TREE="$TMP/bad-dep.txt"; build_args
run_gate "${GATE_ARGS[@]}" --json "$TMP/bad.json"
if grep -q '"overall": "FAIL"' "$TMP/bad.json"; then
    ok "JSON overall=FAIL"
else
    bad "JSON overall 不是 FAIL"
    sed 's/^/      /' "$TMP/bad.json"
fi

echo "== 14. jar 形态扫描（可用时） =="
if command -v jar >/dev/null 2>&1; then
    jar cf "$TMP/bad.jar" -C "$TMP/bad-artifact" . >/dev/null 2>&1
    reset_good; ARTIFACT="$TMP/bad.jar"; build_args
    run_gate "${GATE_ARGS[@]}"
    expect_rc "jar 内违规必须失败" 1
    expect_result "jar 内违规定位正确" L0-ARTIFACT FAIL

    jar cf "$TMP/good.jar" -C "$ROOT/artifact" . >/dev/null 2>&1
    reset_good; ARTIFACT="$TMP/good.jar"; build_args
    run_gate "${GATE_ARGS[@]}"
    expect_rc "干净 jar 应通过" 0
else
    echo "  [SKIP] 未找到 jar 命令，跳过 jar 形态扫描"
fi

echo
echo "=============================================================="
if [ "$FAILS" -eq 0 ]; then
    echo " 反向自测通过：$CASES 条断言全部成立"
    echo "=============================================================="
    exit 0
fi
echo " 反向自测失败：$FAILS / $CASES 条断言不成立"
echo "=============================================================="
exit 1

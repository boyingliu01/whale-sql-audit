#!/usr/bin/env bash
#
# 用「样本接入工程」真实跑一次 L0 门禁，并做反向自测。
#
# 正向：prod profile 构建的制品（不含 whaleaudit-core）→ 门禁必须返回 0；
# 反向：把同一工程的 dev 证据填进 prod 槽位 → 门禁必须返回 1。
#
# 与 tests/selftest.sh 的分工：
#   selftest.sh 用手工构造的样本验证门禁逻辑；
#   本脚本验证门禁面对真实 mvn 构建、真实 jar、真实启动日志与运行时转储时是否仍可信。
#
# 用法：
#   bash scripts/release-gate/fixtures/run-real-gate.sh
# 前置：本地仓库已有 whaleaudit-core:0.8.2；MySQL bench 实例在 127.0.0.1:3308。

set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../.." && pwd)"
FIXTURE="$HERE/consumer-app"
EVID="$REPO/docs/nfr/data/phase-b/2026-11-02/l0"
GATE="$REPO/scripts/release-gate/check-l0.sh"
JAVA_BIN="${JAVA_BIN:-java}"
MVN="${MVN:-mvn}"

FAILS=0
fail() { echo "  [FAIL] $1" >&2; FAILS=$((FAILS + 1)); }
ok()   { echo "  [PASS] $1"; }

rm -rf "$EVID"
mkdir -p "$EVID/prod" "$EVID/dev"

echo "== build prod (no whaleaudit-core) =="
( cd "$FIXTURE" && "$MVN" -B -ntp -Pprod -DskipTests package ) || { fail "prod 构建失败"; exit 1; }
cp "$FIXTURE/target/gate-app.jar" "$EVID/prod/gate-app.jar"
cp "$FIXTURE/target/sbom/sbom.json" "$EVID/prod/sbom.json"
( cd "$FIXTURE" && "$MVN" -B -ntp -Pprod dependency:tree \
    -DoutputFile="$EVID/prod/dep-tree.txt" -DappendOutput=false ) || fail "prod 依赖树生成失败"

echo "== build dev (contains whaleaudit-core) =="
( cd "$FIXTURE" && "$MVN" -B -ntp -Pdev -DskipTests package ) || { fail "dev 构建失败"; exit 1; }
cp "$FIXTURE/target/gate-app.jar" "$EVID/dev/gate-app.jar"
cp "$FIXTURE/target/sbom/sbom.json" "$EVID/dev/sbom.json"
( cd "$FIXTURE" && "$MVN" -B -ntp -Pdev dependency:tree \
    -DoutputFile="$EVID/dev/dep-tree.txt" -DappendOutput=false ) || fail "dev 依赖树生成失败"

run_app() {
    local dir="$1"
    shift
    "$JAVA_BIN" -Dgate.out="$dir/runtime" "$@" -jar "$dir/gate-app.jar" > "$dir/startup.log" 2>&1
    local code=$?
    cp "$dir/runtime/effective-config.properties" "$dir/effective-config.properties"
    cp "$dir/runtime/thread-dump.txt" "$dir/thread-dump.txt"
    cp "$dir/runtime/jmx-mbeans.txt" "$dir/jmx-mbeans.txt"
    rm -rf "$dir/runtime"
    return $code
}

echo "== run prod artifact =="
run_app "$EVID/prod" -Dgate.filters=stat,wall || fail "prod 运行失败"

echo "== run dev artifact =="
run_app "$EVID/dev" \
    -Dgate.filters=whaleAudit \
    -Dwhale.audit.enabled=true \
    -Dwhale.audit.env=dev \
    -Dwhale.audit.dbtype=mysql \
    -Dwhale.audit.dataSourceId=gate \
    -Dwhale.audit.shadow=false \
    -Dwhale.audit.rule.WH001.level=error || fail "dev 运行失败"

echo "== gate: 正向（prod 证据）应 PASS =="
bash "$GATE" \
    --project-root "$FIXTURE" \
    --dep-tree "$EVID/prod/dep-tree.txt" \
    --artifact "$EVID/prod/gate-app.jar" \
    --filters-file "$EVID/prod/effective-config.properties" \
    --startup-log "$EVID/prod/startup.log" \
    --thread-dump "$EVID/prod/thread-dump.txt" \
    --jmx-list "$EVID/prod/jmx-mbeans.txt" \
    --sbom-prod "$EVID/prod/sbom.json" \
    --sbom-dev "$EVID/dev/sbom.json" \
    --json "$EVID/l0-result.json" > "$EVID/gate-positive.log" 2>&1
POSITIVE=$?
if [ "$POSITIVE" -eq 0 ]; then ok "正向门禁返回 0"; else fail "正向门禁返回 $POSITIVE（期望 0）"; fi

echo "== gate: 反向（dev 证据冒充 prod）应 FAIL =="
bash "$GATE" \
    --project-root "$FIXTURE" \
    --dep-tree "$EVID/dev/dep-tree.txt" \
    --artifact "$EVID/dev/gate-app.jar" \
    --filters-file "$EVID/dev/effective-config.properties" \
    --startup-log "$EVID/dev/startup.log" \
    --thread-dump "$EVID/dev/thread-dump.txt" \
    --jmx-list "$EVID/dev/jmx-mbeans.txt" \
    --sbom-prod "$EVID/dev/sbom.json" \
    --sbom-dev "$EVID/dev/sbom.json" \
    --json "$EVID/l0-negative-result.json" > "$EVID/gate-negative.log" 2>&1
NEGATIVE=$?
if [ "$NEGATIVE" -eq 1 ]; then ok "反向门禁返回 1（6 项检查拒绝误发布）"; else fail "反向门禁返回 $NEGATIVE（期望 1）"; fi

echo "== gate: 脚本自测 =="
bash "$REPO/scripts/release-gate/tests/selftest.sh" > "$EVID/gate-selftest.log" 2>&1
SELFTEST=$?
if [ "$SELFTEST" -eq 0 ]; then ok "selftest 通过"; else fail "selftest 返回 $SELFTEST"; fi

{
    echo "positiveExit=$POSITIVE"
    echo "negativeExit=$NEGATIVE"
    echo "selftestExit=$SELFTEST"
    echo "recordedAt=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
} > "$EVID/summary.txt"

echo "== done: failures=$FAILS =="
cat "$EVID/summary.txt"
exit $((FAILS > 0))

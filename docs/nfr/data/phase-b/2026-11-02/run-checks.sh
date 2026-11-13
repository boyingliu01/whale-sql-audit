#!/usr/bin/env bash
# Phase B 的 fail-open / JDBC 契约 / 资源生命周期证据。
# 与 run-campaign.sh 使用同一容器镜像、同一 jar、同一指纹口径。

set -euo pipefail

REPO=/mnt/d/projects/SQL审计工具
JAR="$REPO/whaleaudit-bench/target/whaleaudit-bench.jar"
OUT="$REPO/docs/nfr/data/phase-b/2026-11-02"
IMG=docker.m.daocloud.io/library/eclipse-temurin:17-jre
COMMIT=$(git -C "$REPO" rev-parse HEAD)
DIRTY=false
if [ -n "$(git -C "$REPO" status --porcelain)" ]; then DIRTY=true; fi

run_check() {
  local subcommand=$1 db=$2 out=$3
  shift 3
  docker run --rm --network host \
    -v "$JAR:/work/bench.jar:ro" \
    -v "$OUT:/out" \
    "$IMG" \
    java -Xms1g -Xmx1g -XX:+AlwaysPreTouch -jar /work/bench.jar "$subcommand" \
    --db="$db" --commit="$COMMIT" --git-dirty="$DIRTY" --out="/out/$out" "$@"
}

for db in mysql postgresql; do
  echo "== fault $db =="
  run_check fault "$db" "fault-$db.json"
  echo "== contract $db =="
  run_check contract "$db" "contract-$db.json"
  echo "== lifecycle $db =="
  run_check lifecycle "$db" "lifecycle-$db.json" --cycles=10 --steady=30
done

echo "done"

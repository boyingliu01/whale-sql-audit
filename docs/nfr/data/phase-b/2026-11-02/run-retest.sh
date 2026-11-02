#!/usr/bin/env bash
# 异常条件复测：当某条件的首轮 3 轮中位数超出硬限时，追加 r4–r6。
#
# 复测目的不是"再试到通过"，而是判断该增量能否复现；报告必须同时列出首测与复测，
# 判定仍以预登记的首轮 3 轮为准。
#
# 用法：
#   bash run-retest.sh [db] [rtt]      # 默认 mysql 2
#   例：bash run-retest.sh postgresql 2

set -euo pipefail

DB=${1:-mysql}
RTT=${2:-2}

REPO=/mnt/d/projects/SQL审计工具
JAR="$REPO/whaleaudit-bench/target/whaleaudit-bench.jar"
OUT="$REPO/docs/nfr/data/phase-b/2026-11-02"
IMG=docker.m.daocloud.io/library/eclipse-temurin:17-jre
COMMIT=$(git -C "$REPO" rev-parse HEAD)
DIRTY=false
if [ -n "$(git -C "$REPO" status --porcelain)" ]; then DIRTY=true; fi

run_bench() {
  local out_file=$1
  shift
  docker run --rm --network host \
    -v "$JAR:/work/bench.jar:ro" \
    -v "$OUT:/out" \
    "$IMG" \
    java -Xms1g -Xmx1g -XX:+AlwaysPreTouch -jar /work/bench.jar bench \
    --commit="$COMMIT" --git-dirty="$DIRTY" --out="/out/$out_file" "$@"
}

echo "== retest $DB-rtt$RTT (3 extra rounds) =="
for round in 4 5 6; do
  # 奇偶轮交换顺序，避免固定「先 baseline 后 L2」
  if [ $((round % 2)) -eq 0 ]; then order="l2 baseline"; else order="baseline l2"; fi
  for mode in $order; do
    echo "-- retest round $round $DB-rtt$RTT-$mode"
    run_bench "latency-${DB}-rtt${RTT}-${mode}-r${round}.json" \
      --db="$DB" --mode="$mode" --threads=8 --rate=200 \
      --rtt-ms="$RTT" --warmup=60 --duration=60 --reset
  done
done

echo "done"

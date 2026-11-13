#!/usr/bin/env bash
# Phase B 真库 A/B 跑批脚本（Reference Environment: WSL2 + 容器内 Temurin 17）
#
# 为什么在容器里跑：Windows 计时器粒度 ~15.6ms 会让开环节拍出现毫秒级迟到，
# 迟到会被计入延迟尾部（防 coordinated omission）。Linux 容器里 lateOps=0，
# 才满足 nfr-budgets.yaml §methodology.load 的「开环恒定速率」要求。
#
# 用法：
#   ./run-campaign.sh            # 全量：2 库 × 2 RTT × 2 模式 × 3 轮 + 饱和吞吐 + A 模式
#   ./run-campaign.sh smoke      # 冒烟：缩短到 5s/5s，只跑 1 轮
#
# 产物：同目录下的 latency-*.json / saturation-*.json / a-mode-*.json，以及
#       environment.txt（宿主机与镜像指纹）。所有 JSON 内嵌 NfrEnv 指纹。

set -euo pipefail

REPO=/mnt/d/projects/SQL审计工具
JAR="$REPO/whaleaudit-bench/target/whaleaudit-bench.jar"
OUT="$REPO/docs/nfr/data/phase-b/2026-11-02"
IMG=docker.m.daocloud.io/library/eclipse-temurin:17-jre
COMMIT=$(git -C "$REPO" rev-parse HEAD)
DIRTY=false
if [ -n "$(git -C "$REPO" status --porcelain)" ]; then DIRTY=true; fi

SMOKE=false
[ "${1:-}" = "smoke" ] && SMOKE=true

if $SMOKE; then
  WARMUP=5; DURATION=5; SAT_WARMUP=3; SAT_DURATION=5; ROUNDS=1
else
  WARMUP=60; DURATION=60; SAT_WARMUP=60; SAT_DURATION=30; ROUNDS=3
fi

mkdir -p "$OUT"

if ! $SMOKE; then
  {
    echo "commit=$COMMIT"
    echo "gitDirty=$DIRTY"
    echo "jarSha256=$(sha256sum "$JAR" | cut -d' ' -f1)"
    echo "image=$IMG"
    echo "imageDigest=$(docker image inspect --format '{{index .RepoDigests 0}}' "$IMG" 2>/dev/null || echo unknown)"
    echo "hostKernel=$(uname -srmo)"
    echo "cpu=$(lscpu | grep 'Model name' | sed 's/.*: *//')"
    echo "cpus=$(nproc)"
    echo "memory=$(free -b | awk '/Mem:/{print $2}')"
    echo "jvmFlags=-Xms1g -Xmx1g -XX:+AlwaysPreTouch"
    echo "capturedAt=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  } > "$OUT/environment.txt"
fi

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

# 用固定种子打乱每轮的 A/B 顺序并记录，满足 methodology.ab.randomized_order
order_for_round() {
  python3 - "$1" <<'PY'
import random, sys
seed = int(sys.argv[1])
cond = [f"{db}-rtt{rtt}-{mode}"
        for db in ("mysql", "postgresql")
        for rtt in (0, 2)
        for mode in ("baseline", "l2")]
random.Random(seed).shuffle(cond)
print(" ".join(cond))
PY
}

echo "== A/B latency + throughput (warmup=${WARMUP}s duration=${DURATION}s) =="
for round in $(seq 1 "$ROUNDS"); do
  order=$(order_for_round $((20261102 + round)))
  echo "round $round order: $order"
  for cond in $order; do
    db=${cond%%-rtt*}; rest=${cond#*-rtt}
    rtt=${rest%%-*}; mode=${rest#*-}
    echo "-- round $round $cond"
    run_bench "latency-${db}-rtt${rtt}-${mode}-r${round}.json" \
      --db="$db" --mode="$mode" --threads=8 --rate=200 \
      --rtt-ms="$rtt" --warmup="$WARMUP" --duration="$DURATION" --reset
  done
done

echo "== saturation (unpaced, warmup=${SAT_WARMUP}s duration=${SAT_DURATION}s) =="
for round in $(seq 1 "$ROUNDS"); do
  for db in mysql postgresql; do
    for rtt in 0 2; do
      for mode in baseline l2; do
        echo "-- sat round $round $db rtt$rtt $mode"
        run_bench "saturation-${db}-rtt${rtt}-${mode}-r${round}.json" \
          --db="$db" --mode="$mode" --threads=8 --rate=0 \
          --rtt-ms="$rtt" --warmup="$SAT_WARMUP" --duration="$SAT_DURATION" --reset
      done
    done
  done
done

echo "== A mode reference (blocking enabled, loopback only) =="
for round in $(seq 1 "$ROUNDS"); do
  for db in mysql postgresql; do
    echo "-- A round $round $db"
    run_bench "a-mode-${db}-r${round}.json" \
      --db="$db" --mode=a --threads=8 --rate=200 \
      --warmup="$WARMUP" --duration="$DURATION" --reset
  done
done

echo "done"

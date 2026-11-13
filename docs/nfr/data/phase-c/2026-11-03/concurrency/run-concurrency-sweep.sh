#!/usr/bin/env bash
# 并发扫描跑批脚本（Phase C / R03 / NFR-02）。
#
# 设计：
#   - 闭环饱和（--rate=0），每档 1/8/32/64/128 线程；
#   - 池容量显式 = threads + 4，避免默认 2×threads 在 128 线程时撞上
#     MySQL 151 / PostgreSQL 100 的连接上限；
#   - baseline 与 l2 各跑一遍，用于看吞吐随并发的扩展是否被审计缓存拖住；
#   - 每组独立 JVM，避免上一级的 JIT/缓存/连接池状态污染下一级。
#
# 失败不中断：每组退出码写入 .rc，全部跑完后只要有一组非 0 就整体非 0。
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../../../../../.." && pwd)"
JAR="${JAR:-$ROOT/whaleaudit-bench/target/whaleaudit-bench.jar}"
JAVA_BIN="${JAVA_BIN:-java}"
THREADS="${THREADS:-1 8 32 64 128}"
DURATION="${DURATION:-30}"
WARMUP="${WARMUP:-10}"
SEED="${SEED:-20261103}"
DBS="${DBS:-mysql postgresql}"
MODES="${MODES:-baseline l2}"

if [ ! -f "$JAR" ]; then
  echo "missing bench jar: $JAR" >&2
  exit 64
fi

{
  echo "--- group $(date -u +%Y-%m-%dT%H:%M:%SZ) ---"
  echo "jar=$JAR"
  echo "jar_sha256=$(sha256sum "$JAR" | cut -d' ' -f1)"
  echo "java=$("$JAVA_BIN" -version 2>&1 | head -1)"
  echo "threads=$THREADS"
  echo "duration=$DURATION warmup=$WARMUP seed=$SEED"
  echo "dbs=$DBS modes=$MODES"
} >> "$HERE/environment.txt"

rc_all=0
for db in $DBS; do
  for mode in $MODES; do
    for t in $THREADS; do
      out="$HERE/bench-${mode}-${db}-t${t}.json"
      log="$HERE/bench-${mode}-${db}-t${t}.log"
      echo "[$(date +%H:%M:%S)] $mode $db threads=$t -> $(basename "$out")"
      "$JAVA_BIN" -jar "$JAR" bench \
        --db="$db" --threads="$t" --rate=0 \
        --warmup="$WARMUP" --duration="$DURATION" --seed="$SEED" \
        --pool-max="$((t + 4))" --pool-initial="$t" --rows=10000 \
        --mode="$mode" --out="$out" > "$log" 2>&1
      rc=$?
      echo "$rc" > "$out.rc"
      if [ "$rc" -ne 0 ]; then
        rc_all=1
        echo "  !! exit=$rc (see $(basename "$log"))"
      fi
    done
  done
done

exit "$rc_all"

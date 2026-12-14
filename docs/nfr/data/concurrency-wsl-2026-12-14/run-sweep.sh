#!/usr/bin/env bash
# 并发扫描复测（issue #55 / R03 / NFR-02）——WSL2 Linux 环境。
#
# 与 Phase C 原脚本的差别：
#   1. **多轮**：同一档位重复 ROUNDS 次，用于算轮间极差（A/A 噪声带）。
#      单轮数据无法回答「分层增量是否大于噪声」。
#   2. 显式传 --url 而非依赖默认端口，避免连到机器上其他项目的库。
#   3. 每轮独立 JVM（原脚本已如此，保留）。
#
# 失败不中断：每组退出码写入 .rc，全部跑完后只要有一组非 0 就整体非 0。
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../../../.." && pwd)"
JAR="${JAR:-$ROOT/whaleaudit-bench/target/whaleaudit-bench.jar}"
JAVA_BIN="${JAVA_BIN:-java}"
THREADS="${THREADS:-1 8 32 64 128}"
DURATION="${DURATION:-30}"
WARMUP="${WARMUP:-10}"
SEED="${SEED:-20261214}"
ROUNDS="${ROUNDS:-3}"
DBS="${DBS:-mysql postgresql}"
MODES="${MODES:-baseline l2}"
MYSQL_PORT="${MYSQL_PORT:-13306}"
PG_PORT="${PG_PORT:-15432}"
ROWS="${ROWS:-10000}"

if [ ! -f "$JAR" ]; then
  echo "missing bench jar: $JAR" >&2
  exit 64
fi

{
  echo "--- sweep $(date -u +%Y-%m-%dT%H:%M:%SZ) ---"
  echo "jar_sha256=$(sha256sum "$JAR" | cut -d' ' -f1)"
  echo "java=$("$JAVA_BIN" -version 2>&1 | head -1)"
  echo "kernel=$(uname -r)  nproc=$(nproc)"
  echo "rounds=$ROUNDS threads=$THREADS duration=$DURATION warmup=$WARMUP seed=$SEED"
  echo "mysql_port=$MYSQL_PORT pg_port=$PG_PORT rows=$ROWS"
} >> "$HERE/environment.txt"

rc_all=0
for round in $(seq 1 "$ROUNDS"); do
  for db in $DBS; do
    if [ "$db" = "mysql" ]; then port="$MYSQL_PORT"; else port="$PG_PORT"; fi
    for mode in $MODES; do
      for t in $THREADS; do
        base="r${round}-${mode}-${db}-t${t}"
        out="$HERE/$base.json"
        log="$HERE/$base.log"
        echo "[$(date +%H:%M:%S)] round=$round $mode $db threads=$t"
        "$JAVA_BIN" -jar "$JAR" bench \
          --db="$db" --threads="$t" --rate=0 \
          --warmup="$WARMUP" --duration="$DURATION" --seed="$SEED" \
          --pool-max="$((t + 4))" --pool-initial="$t" --rows="$ROWS" \
          --mode="$mode" --out="$out" \
          --host=127.0.0.1 --port="$port" --database=bench > "$log" 2>&1
        rc=$?
        echo "$rc" > "$out.rc"
        if [ "$rc" -ne 0 ]; then
          rc_all=1
          echo "  !! exit=$rc (see $base.log)"
        fi
      done
    done
  done
done

exit "$rc_all"

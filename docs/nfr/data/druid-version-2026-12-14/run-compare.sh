#!/usr/bin/env bash
# Druid 版本对比（issue #56 判据 4 / R17）。
#
# 目的：量化 Druid < 1.2.28 的开销差距，为「DruidVersionGuard 是否从告警升级为阻断」
# 提供数据。R16 曾记录 1.2.25 的 SQLDialect.of 每次重读资源约 100–130µs/句，
# 但那是 Phase A 的方法学数据，不是本仓当前代码上的实测。
#
# 做法：同一份 bench jar（original 非 shaded），classpath 里只换 druid jar。
# 每版本 3 轮，用轮间极差作为噪声带——单轮无法区分「版本差异」与「运行波动」。
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../../../.." && pwd)"
BENCH_JAR="${BENCH_JAR:-$ROOT/whaleaudit-bench/target/original-whaleaudit-bench.jar}"
JAVA_BIN="${JAVA_BIN:-java}"
ROUNDS="${ROUNDS:-3}"
THREADS="${THREADS:-8}"
DURATION="${DURATION:-20}"
WARMUP="${WARMUP:-5}"
MYSQL_PORT="${MYSQL_PORT:-13306}"

M2="${HOME}/.m2/repository"
CP_BASE="$BENCH_JAR:$(find "$M2" -name 'slf4j-api-*.jar' | head -1):$(find "$M2" -name 'logback-classic-*.jar' | head -1):$(find "$M2" -name 'logback-core-*.jar' | head -1):$(find "$M2" -name 'h2-*.jar' | head -1):$(find "$M2" -name 'mysql-connector-j-*.jar' | head -1)"

{
  echo "--- druid compare $(date -u +%Y-%m-%dT%H:%M:%SZ) ---"
  echo "bench_jar_sha256=$(sha256sum "$BENCH_JAR" | cut -d' ' -f1)"
  echo "java=$("$JAVA_BIN" -version 2>&1 | head -1)"
  echo "rounds=$ROUNDS threads=$THREADS duration=$DURATION"
} >> "$HERE/environment.txt"

rc_all=0
for ver in 1.2.25 1.2.28; do
  jar="$M2/com/alibaba/druid/$ver/druid-$ver.jar"
  if [ ! -f "$jar" ]; then
    echo "missing druid $ver: $jar（先 mvn dependency:get）" >&2
    rc_all=1
    continue
  fi
  for round in $(seq 1 "$ROUNDS"); do
    base="r${round}-druid${ver}"
    echo "[$(date +%H:%M:%S)] druid $ver round $round"
    "$JAVA_BIN" -cp "$CP_BASE:$jar" \
      io.github.boyingliu01.whaleaudit.bench.nfr.NfrMain bench \
      --db=mysql --threads="$THREADS" --rate=0 \
      --warmup="$WARMUP" --duration="$DURATION" --seed=20261214 \
      --pool-max="$((THREADS + 4))" --pool-initial="$THREADS" --rows=5000 \
      --mode=l2 --host=127.0.0.1 --port="$MYSQL_PORT" --database=bench \
      --out="$HERE/$base.json" > "$HERE/$base.log" 2>&1
    rc=$?
    echo "$rc" > "$HERE/$base.json.rc"
    [ "$rc" -ne 0 ] && rc_all=1
  done
done

exit "$rc_all"

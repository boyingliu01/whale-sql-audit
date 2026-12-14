#!/usr/bin/env bash
# DB 版本矩阵冒烟（issue #56 判据 3）。
#
# 功能与性能分开判：功能失败 = 该版本不可用；性能偏离 = 该版本可用但更慢。
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../../../.." && pwd)"
JAR="${JAR:-$ROOT/whaleaudit-bench/target/whaleaudit-bench.jar}"
JAVA_BIN="${JAVA_BIN:-java}"

declare -A IMAGES=(
  [mysql80]="docker.1ms.run/library/mysql:8.0"
  [mysql84]="mysql:8.4"
  [pg13]="postgres:13"
  [pg14]="docker.m.daocloud.io/library/postgres:14-alpine"
  [pg15]="postgres:15"
  [pg16]="postgres:16"
)
declare -A PORTS=(
  [mysql80]=23306 [mysql84]=23307
  [pg13]=25413 [pg14]=25414 [pg15]=25415 [pg16]=25416
)

rc_all=0
for key in mysql80 mysql84 pg13 pg14 pg15 pg16; do
  img="${IMAGES[$key]}"; port="${PORTS[$key]}"; name="wa-compat-$key"
  docker rm -f "$name" >/dev/null 2>&1
  case "$key" in
    mysql*) docker run -d --name "$name" -p "$port:3306" \
        -e MYSQL_ROOT_PASSWORD=compat -e MYSQL_DATABASE=bench \
        -e MYSQL_USER=bench -e MYSQL_PASSWORD=bench "$img" >/dev/null 2>&1 ;;
    pg*) docker run -d --name "$name" -p "$port:5432" \
        -e POSTGRES_DB=bench -e POSTGRES_USER=bench -e POSTGRES_PASSWORD=bench \
        "$img" >/dev/null 2>&1 ;;
  esac
  ready=0
  for _ in $(seq 1 45); do
    if [ "${key#mysql}" != "$key" ]; then
      mysql -h 127.0.0.1 -P "$port" -ubench -pbench bench -N -e "SELECT 1" >/dev/null 2>&1 && { ready=1; break; }
    else
      PGPASSWORD=bench psql -h 127.0.0.1 -p "$port" -U bench -d bench -tAc "SELECT 1" >/dev/null 2>&1 && { ready=1; break; }
    fi
    sleep 2
  done
  if [ "$ready" -ne 1 ]; then
    echo "$key: 容器未就绪（跳过）"; rc_all=1; docker rm -f "$name" >/dev/null 2>&1; continue
  fi
  case "$key" in mysql*) db=mysql ;; *) db=postgresql ;; esac
  echo "[$(date +%H:%M:%S)] $key 冒烟中..."
  "$JAVA_BIN" -jar "$JAR" bench \
    --db="$db" --threads=8 --rate=0 --warmup=5 --duration=15 --seed=20261214 \
    --pool-max=12 --pool-initial=8 --rows=5000 --mode=l2 \
    --host=127.0.0.1 --port="$port" --database=bench \
    --out="$HERE/bench-$key.json" > "$HERE/bench-$key.log" 2>&1
  rc=$?; echo "$rc" > "$HERE/bench-$key.json.rc"
  [ "$rc" -ne 0 ] && rc_all=1
  docker rm -f "$name" >/dev/null 2>&1
done
exit "$rc_all"

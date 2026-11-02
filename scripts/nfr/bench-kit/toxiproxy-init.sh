#!/usr/bin/env bash
#
# 初始化 Toxiproxy 代理（幂等）。
#
# 默认拓扑：
#   localhost:13306 -> mysql:3306
#   localhost:15432 -> postgres:5432
#
# 可选：设置 WHALE_BENCH_RTT_MS 后，为两个代理添加 latency toxic。
# 注意 Toxiproxy 的 latency 是「单向」延迟，因此每方向取 RTT/2。
# 只接受偶数毫秒；奇数毫秒会向下取整并在 stderr 说明。
set -euo pipefail

API="${TOXIPROXY_API:-http://127.0.0.1:8474}"

create_proxy() {
    local name="$1" listen="$2" upstream="$3"
    local code
    code="$(curl -sS -o /dev/null -w '%{http_code}' \
        -X POST "$API/proxies" \
        -H 'Content-Type: application/json' \
        -d "{\"name\":\"$name\",\"listen\":\"$listen\",\"upstream\":\"$upstream\"}")"
    case "$code" in
        201) echo "created proxy $name ($listen -> $upstream)" ;;
        409) echo "proxy $name already exists" ;;
        *)   echo "failed to create proxy $name: HTTP $code" >&2; exit 1 ;;
    esac
}

add_latency() {
    local name="$1" half_ms="$2"
    # 先删后建，保证脚本可重复执行
    curl -sS -o /dev/null -X DELETE "$API/proxies/$name/toxics/rtt" || true
    curl -sS -o /dev/null -X POST "$API/proxies/$name/toxics" \
        -H 'Content-Type: application/json' \
        -d "{\"name\":\"rtt\",\"type\":\"latency\",\"stream\":\"downstream\",\"attributes\":{\"latency\":$half_ms,\"jitter\":0}}"
    echo "latency toxic on $name: ${half_ms}ms/direction (approx $((half_ms * 2))ms RTT)"
}

create_proxy mysql 0.0.0.0:13306 mysql:3306
create_proxy postgres 0.0.0.0:15432 postgres:5432

if [ -n "${WHALE_BENCH_RTT_MS:-}" ]; then
    rtt="${WHALE_BENCH_RTT_MS}"
    if ! printf '%s' "$rtt" | grep -Eq '^[0-9]+$'; then
        echo "WHALE_BENCH_RTT_MS must be a non-negative integer, got: $rtt" >&2
        exit 2
    fi
    half=$((rtt / 2))
    if [ $((rtt % 2)) -ne 0 ]; then
        echo "WHALE_BENCH_RTT_MS=$rtt is odd; using ${half}ms/direction" >&2
    fi
    add_latency mysql "$half"
    add_latency postgres "$half"
fi

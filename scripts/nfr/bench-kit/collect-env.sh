#!/usr/bin/env bash
#
# 采集压测环境指纹（stdout，key=value）。
#
# 用法：
#   ./collect-env.sh > env.txt
#   ./collect-env.sh | tee env.txt
#
# 设计约束：
#   - 工具缺失不报错，记录为 unavailable，避免「为了跑指纹先装一堆工具」；
#   - 不打印密码；
#   - 所有输出可直接贴进报告的环境指纹表。
set -uo pipefail

kv() { printf '%s=%s\n' "$1" "$2"; }
section() { printf '\n# %s\n' "$1"; }
have() { command -v "$1" >/dev/null 2>&1; }

section "identity"
kv timestamp "$(date -Iseconds)"
if have git && git rev-parse --git-dir >/dev/null 2>&1; then
    kv commit "$(git rev-parse HEAD)"
    kv dirty_paths "$(git status --porcelain | wc -l | tr -d ' ')"
else
    kv commit "unavailable"
    kv dirty_paths "unavailable"
fi

section "os"
kv kernel "$(uname -srm)"
if [ -r /etc/os-release ]; then
    kv os "$(sed -n 's/^PRETTY_NAME=//p' /etc/os-release | tr -d '"')"
else
    kv os "unavailable"
fi
kernel_name="$(uname -s)"
case "$kernel_name" in
    MINGW*|MSYS*|CYGWIN*)
        kv environment_label "Windows shell (not a valid Linux reference)"
        ;;
    *)
        if grep -qi microsoft /proc/version 2>/dev/null; then
            kv environment_label "Reference (WSL2)"
        else
            kv environment_label "Linux (verify: dedicated machine / target env)"
        fi
        ;;
esac

section "cpu_memory"
if [ -r /proc/cpuinfo ]; then
    kv cpu_model "$(awk -F': ' '/model name/{print $2; exit}' /proc/cpuinfo)"
    kv cpu_logical "$(grep -c '^processor' /proc/cpuinfo)"
else
    kv cpu_model "unavailable"
    kv cpu_logical "unavailable"
fi
if [ -r /proc/meminfo ]; then
    kv memory_total "$(awk '/MemTotal/{print $2" kB"; exit}' /proc/meminfo)"
fi
if have nproc; then
    kv nproc "$(nproc)"
fi

section "toolchain"
java_bin=""
if [ -n "${JAVA_HOME:-}" ] && [ -x "${JAVA_HOME}/bin/java" ]; then
    java_bin="${JAVA_HOME}/bin/java"
elif have java; then
    java_bin="java"
fi
if [ -n "$java_bin" ]; then
    kv java_version "$("$java_bin" -version 2>&1 | head -1)"
    kv java_home "${JAVA_HOME:-unset}"
else
    kv java_version "unavailable"
    kv java_home "${JAVA_HOME:-unset}"
fi
if have mvn; then
    kv maven_version "$(mvn -v 2>&1 | head -1)"
else
    kv maven_version "unavailable"
fi

section "container"
if have docker; then
    kv docker_client "$(docker version --format '{{.Client.Version}}' 2>/dev/null || echo unavailable)"
    kv docker_server "$(docker version --format '{{.Server.Version}}' 2>/dev/null || echo unavailable)"
    kv docker_compose "$(docker compose version --short 2>/dev/null || echo unavailable)"
else
    kv docker_client "unavailable"
fi

section "database_versions"
if have docker; then
    kv mysql_version "$(docker compose exec -T mysql mysql -uroot -pbench_root -N -e 'SELECT VERSION()' 2>/dev/null | tr -d '\r' || echo unavailable)"
    kv postgres_version "$(docker compose exec -T postgres psql -U bench -d bench -tAc 'SHOW server_version' 2>/dev/null | tr -d '\r' || echo unavailable)"
else
    kv mysql_version "unavailable"
    kv postgres_version "unavailable"
fi

section "load_parameters"
kv WHALE_BENCH_DB "${WHALE_BENCH_DB:-unset}"
kv WHALE_BENCH_RTT_MS "${WHALE_BENCH_RTT_MS:-unset}"
kv WHALE_BENCH_DURATION "${WHALE_BENCH_DURATION:-unset}"
kv WHALE_BENCH_RATE "${WHALE_BENCH_RATE:-unset}"
kv WHALE_BENCH_THREADS "${WHALE_BENCH_THREADS:-unset}"
kv WHALE_BENCH_SEED "${WHALE_BENCH_SEED:-unset}"

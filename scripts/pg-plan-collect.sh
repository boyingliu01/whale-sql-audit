#!/usr/bin/env bash
#
# 采集真实 PG 的 EXPLAIN 计划并做跨版本字节口径校验（issue #36）。
#
# ## 为什么需要这个脚本
#
# issue #36 指出：跨大版本字节数一致性「只有文档写明的命令」，复核靠人照做。
# 本脚本把那次人工复核**固化成可重复的动作**：起四个版本的 PG 容器 →
# 用同一条 `psql` 命令采集同一 SQL → 归一化 → 四份逐字节比对。
#
# ## 为什么采集命令必须这样写（每条参数都有失效形态）
#
#   -X          忽略 ~/.psqlrc。**不加它，宿主的 psqlrc 会改写输出格式**
#               （实测：一个设了 footer on / aligned 的 psqlrc 会让 `-A` 失效，
#               输出里混入 "QUERY PLAN" 表头与边框）。
#   -q          安静模式，不打印额外的提示。
#   -t          元组模式，不打印列头与 `(1 row)` 脚注。
#   -A          非对齐输出（每个字段一行文本）。
#   -F ''       字段分隔符置空。**不加它 `-A` 默认用 `|` 分隔**，
#               多列时会在 JSON 文本里插入 `|`。
#
# 这五个参数缺任何一个，"采集"都会产出与 PG 无关的差异，
# 而这类差异在比对时看起来正好像「PG 行为变了」。
#
# ## 为什么 SQL 必须走 stdin，而不是 `-c`
#
# `-c` 会把语句当成单行命令行参数，shell 的引号与反斜杠会二次解释。
# 走 stdin 时语句与终端完全隔离，且能配合 heredoc 保住换行。
#
# ## 用法
#
#   bash scripts/pg-plan-collect.sh                 # 四版本全跑
#   bash scripts/pg-plan-collect.sh --versions 13,16 # 子集
#   bash scripts/pg-plan-collect.sh --keep           # 保留容器（默认跑完即删）
#
# 退出码：0 = 四版本逐字节相同；1 = 不一致或采集失败；2 = 参数/环境错误。

set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
OUT_DIR="${OUT_DIR:-$ROOT/docs/nfr/data/pg-bytes-$(date +%Y%m%d)}"

VERSIONS="13,14,15,16"
KEEP=0
BASE_PORT="${BASE_PORT:-25430}"

# 采集用的 SQL：刻意覆盖多种节点类型与嵌套，使「少一个字段」这类差异
# （如 PG 13 缺 Async Capable，见 §8 C-06）必然显现，而不是恰好只碰简单计划。
# 不用 now() / random()：时间相关谓词会让 Plan Rows 随服务端时区漂移（§8 C-05 的教训）。
read -r -d '' EXPLAIN_SQL <<'SQL'
EXPLAIN (FORMAT JSON)
SELECT o.id, o.created_at, sum(i.qty) AS total
FROM orders o
JOIN order_items i ON i.order_id = o.id
WHERE o.id = 42
GROUP BY o.id, o.created_at
SQL

usage() {
    sed -n '2,40p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

log() { echo "[$(date +%H:%M:%S)] $*" >&2; }

die() {
    echo "错误：$*" >&2
    exit 2
}

parse_args() {
    while [ $# -gt 0 ]; do
        case "$1" in
            --versions) VERSIONS="$2"; shift 2 ;;
            --versions=*) VERSIONS="${1#*=}"; shift ;;
            --keep) KEEP=1; shift ;;
            --out) OUT_DIR="$2"; shift 2 ;;
            --out=*) OUT_DIR="${1#*=}"; shift ;;
            -h|--help) usage; exit 0 ;;
            *) die "未知参数 $1" ;;
        esac
    done
}

require_tools() {
    command -v docker >/dev/null 2>&1 || die "需要 docker"
    command -v psql >/dev/null 2>&1 || die "需要 psql 客户端"
    command -v python3 >/dev/null 2>&1 || die "需要 python3（用于字节口径校验）"
}

wait_ready() {
    local name="$1" port="$2" attempt=0
    while [ "$attempt" -lt 60 ]; do
        attempt=$((attempt + 1))
        # -X 在这里同样重要：宿主的 psqlrc 可能设 pager 或改格式，
        # 就绪探测若输出被改写，判据会静默失真。
        if PGPASSWORD=bench psql -X -q -t -A -F '' -h 127.0.0.1 -p "$port" \
            -U bench -d bench -c 'SELECT 1' >/dev/null 2>&1; then
            return 0
        fi
        sleep 2
    done
    return 1
}

start_pg() {
    local version="$1" name="$2" port="$3"
    docker rm -f "$name" >/dev/null 2>&1
    docker run -d --name "$name" -p "$port:5432" \
        -e POSTGRES_PASSWORD=bench -e POSTGRES_USER=bench -e POSTGRES_DB=bench \
        "postgres:$version" >/dev/null 2>&1 || return 1
    wait_ready "$name" "$port"
}

seed_schema() {
    local port="$1"
    PGPASSWORD=bench psql -X -q -v ON_ERROR_STOP=1 -h 127.0.0.1 -p "$port" \
        -U bench -d bench >/dev/null 2>&1 <<'SQL'
CREATE TABLE customers (id bigint PRIMARY KEY, name text NOT NULL);
CREATE TABLE orders (id bigint PRIMARY KEY, customer_id bigint NOT NULL,
                     created_at timestamp NOT NULL);
CREATE TABLE order_items (id bigint PRIMARY KEY, order_id bigint NOT NULL, qty int NOT NULL);
INSERT INTO customers SELECT g, 'c' || g FROM generate_series(1, 200) g;
INSERT INTO orders SELECT g, (g % 200) + 1,
       timestamp '2026-01-01 00:00:00' + (g || ' minutes')::interval
FROM generate_series(1, 5000) g;
INSERT INTO order_items SELECT g, (g % 5000) + 1, (g % 7) + 1
FROM generate_series(1, 20000) g;
CREATE INDEX orders_created_at_idx ON orders (created_at);
CREATE INDEX order_items_order_id_idx ON order_items (order_id);
-- ANALYZE + VACUUM：统计信息与可见性图都置位（§5.2 的前置条件）。
-- 只做 ANALYZE 时可见性图未就位，代价估算与已登记夹具不可比（§8 C-02）。
ANALYZE;
VACUUM;
SQL
}

collect() {
    local port="$1" out="$2"
    # 命令顺序有讲究：先给 CLI 参数，再用 \pset 把 footer 显式关掉。
    # 单靠 -t 已足够，但显式 \pset 让「脚注必须没有」这件事在脚本里可见，
    # 而不是依赖读者记得 -t 包含了什么。
    printf '%s\n' "\\pset footer off" "$EXPLAIN_SQL" |
        PGPASSWORD=bench psql -X -q -t -A -F '' -h 127.0.0.1 -p "$port" \
            -U bench -d bench >"$out" 2>"$out.err"
}

main() {
    parse_args "$@"
    require_tools
    mkdir -p "$OUT_DIR"

    local port="$BASE_PORT" rc=0 v name files=()
    # 不用 `local IFS=,` 配合字面量列表：`for v in a,b,c` 里的字面量**不做 IFS 分词**，
    # 整串会当成一个版本号（实测 `postgres:13,14,15,16` 拉取失败，且四个版本只尝试了一次）。
    # 这里用参数展开显式拆分，不依赖 IFS 语义。
    for v in ${VERSIONS//,/$'\n'}; do
        name="wa-pgbytes-$v"
        log "启动 postgres:$v（端口 $port）"
        if ! start_pg "$v" "$name" "$port"; then
            log "postgres:$v 未就绪或启动失败"
            rc=1; port=$((port + 1)); continue
        fi
        local ver_actual
        ver_actual="$(PGPASSWORD=bench psql -X -q -t -A -F '' -h 127.0.0.1 -p "$port" \
            -U bench -d bench -c 'SHOW server_version' 2>/dev/null)"
        log "postgres:$v 实际版本 = $ver_actual"

        if ! seed_schema "$port"; then
            log "postgres:$v 建表/灌数失败"
            rc=1
        else
            local out="$OUT_DIR/pg$v.json"
            collect "$port" "$out"
            if [ -s "$out" ]; then
                files+=("$out")
                log "采集完成 → $out（$(wc -c <"$out") B 原始）"
            else
                log "postgres:$v 采集为空（见 $out.err）"
                rc=1
            fi
        fi

        if [ "$KEEP" -eq 1 ]; then
            log "保留容器 $name（端口 $port）"
        else
            docker rm -f "$name" >/dev/null 2>&1
        fi
        port=$((port + 1))
    done

    if [ "${#files[@]}" -lt 2 ]; then
        log "可比对的采集件不足两份（${#files[@]}）——不做一致性结论"
        return 1
    fi

    log "字节口径校验：${#files[@]} 份（按已实测登记表判定）"
    python3 "$HERE/pg-plan-bytes.py" "${files[@]}" \
        --expectations "$HERE/pg-plan-bytes.expected.json" || rc=1

    log "语义校验（逐节点契约字段）"
    local base="${files[0]}" f
    for f in "${files[@]:1}"; do
        python3 "$HERE/pg-plan-compare.py" "$base" "$f" || rc=1
    done

    echo
    if [ "$rc" -eq 0 ]; then
        echo "PASS  ${#files[@]} 个 PG 大版本：同族逐字节相同，跨族差异与登记表完全一致，且契约字段一致"
    else
        echo "FAIL  采集或比对存在不一致（详见上面的输出）"
    fi
    echo "证据目录：$OUT_DIR"
    return "$rc"
}

main "$@"

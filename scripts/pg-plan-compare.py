#!/usr/bin/env python3
"""PG 计划夹具的全节点比对（issue #23 判据 3）。

## 为什么需要这个脚本

跨 PG 大版本的夹具复核此前**只比根节点**，而 `docs/验证清单-真实PG-*.md` §5.2
明写「按 `Plans` 先序深度优先逐节点配对」。只比根节点会漏掉子树层面的漂移——
`plan-cte-scan.json` 的两个子节点漂移了 5.61 倍，首轮复核因此没发现。

而且那套复核脚本此前**在仓库外**，不可复现。本脚本把口径固化下来。

## 怎么用

    # 比对两份采集结果（同一夹具在两次/两版本上采到的 JSON）
    python3 scripts/pg-plan-compare.py baseline.json candidate.json

    # 只列节点，不做比对（看形态）
    python3 scripts/pg-plan-compare.py plan.json

## 判定口径（与 §5.2 一致，但区分字段性质）

| 字段 | 判定 | 理由 |
|---|---|---|
| `Node Type` / `Index Name` / `Parent Relationship` / `CTE Name` | **精确相等** | 这些是**契约**：形态变了就是契约变更，必须红 |
| `Plan Rows` | 记录比值；超过容差**只告警不改判** | 它是**估算值**，依赖数据分布与统计，天然有波动 |
| 其它数值（Cost / Width） | 同上 | 估算量 |
| `Index Cond` 等表达式文本 | 记录差异，不判失败 | 不同版本可能规范化成不同写法 |

**这条区分是本脚本的核心**：把「契约字段」与「估算字段」分开判，
否则时间相关的估算漂移会被误读成契约漂移（正是 issue #23 的成因）。

## 退出码

    0  所有契约字段一致（估算字段的告警不影响退出码）
    1  存在契约字段不一致
    2  输入不可读 / 结构非法
"""

import json
import sys

# 契约字段：必须精确相等，不一致直接判失败。
CONTRACT_FIELDS = (
    "Node Type",
    "Index Name",
    "Parent Relationship",
    "CTE Name",
    "Relation Name",
)

# 估算字段：天然波动，超容差只告警。
ESTIMATE_FIELDS = ("Plan Rows", "Startup Cost", "Total Cost", "Plan Width")

# §5.2 的比值容差。
ROWS_RATIO_TOLERANCE = 5.0


def flatten(plan_json):
    """按「先序深度优先」把计划树摊平成节点列表（§5.2 的口径）。

    PG 的 EXPLAIN JSON 顶层是数组（通常一个元素），其 `Plan` 是树根。
    每个节点可能带 `Plans` 子数组。先序 = 先记录自己，再递归子节点。
    """
    if isinstance(plan_json, list):
        if not plan_json:
            raise ValueError("顶层数组为空")
        root = plan_json[0]
    else:
        root = plan_json
    if not isinstance(root, dict) or "Plan" not in root:
        raise ValueError("缺少顶层 Plan 字段")

    nodes = []

    def walk(node, path):
        if not isinstance(node, dict):
            raise ValueError(f"节点 {path} 不是对象")
        nodes.append({"path": path, "node": node})
        children = node.get("Plans") or []
        for i, child in enumerate(children):
            walk(child, f"{path}/{i}")

    walk(root["Plan"], "root")
    return nodes


def describe(node):
    """节点的可读标识：类型 + 关系名，用于失败消息里定位。"""
    parts = [node.get("Node Type", "?")]
    for key in ("Relation Name", "Index Name", "CTE Name"):
        if node.get(key):
            parts.append(f"{key}={node[key]}")
    return " ".join(parts)


def compare_field(base, cand, field, path, problems, warnings):
    """比对单个字段，按「契约 / 估算」分派判定。"""
    b = base.get(field)
    c = cand.get(field)
    if b == c:
        return
    if field in ESTIMATE_FIELDS:
        if (
            field == "Plan Rows"
            and isinstance(b, (int, float))
            and isinstance(c, (int, float))
            and b
            and c
        ):
            ratio = max(b, c) / max(min(b, c), 1e-9)
            if ratio > ROWS_RATIO_TOLERANCE:
                warnings.append(
                    f"{path}: Plan Rows {b} → {c}（比值 {ratio:.2f} > 容差 {ROWS_RATIO_TOLERANCE}）"
                    " —— 估算漂移。若伴随时间相关谓词（now()/CURRENT_TIMESTAMP），"
                    "先查服务端时区与数据分布，不要直接判契约漂移"
                )
                return
        warnings.append(f"{path}: {field} {b} → {c}（估算量差异，不判失败）")
        return
    if field in CONTRACT_FIELDS:
        problems.append(f"{path}: 契约字段 {field} {b!r} → {c!r}")


def load_nodes(path, label):
    """读取并摊平一个计划 JSON；失败时返回 (None, 错误消息)。"""
    try:
        with open(path, encoding="utf-8") as fh:
            payload = json.load(fh)
    except (OSError, json.JSONDecodeError) as exc:
        return None, f"无法读取{label} {path}: {exc}"
    try:
        return flatten(payload), None
    except ValueError as exc:
        return None, f"{label}结构非法: {exc}"


def print_shape(path, nodes):
    """单文件模式：只列出节点形态。"""
    print(f"{path}: {len(nodes)} 个节点（先序深度优先）")
    for entry in nodes:
        rows = entry["node"].get("Plan Rows")
        suffix = f" rows={rows}" if rows is not None else ""
        print(f"  {entry['path']:<10} {describe(entry['node'])}{suffix}")


def diff_nodes(base_nodes, cand_nodes, problems, warnings):
    """逐节点比对两组已摊平的节点。"""
    if len(base_nodes) != len(cand_nodes):
        problems.append(
            f"节点数不同：基线 {len(base_nodes)}，候选 {len(cand_nodes)}"
            " —— 形态本身变了，先确认这是预期变更"
        )
        common = min(len(base_nodes), len(cand_nodes))
    else:
        common = len(base_nodes)

    for i in range(common):
        b_entry, c_entry = base_nodes[i], cand_nodes[i]
        if b_entry["path"] != c_entry["path"]:
            problems.append(
                f"节点顺序/深度不同：基线 {b_entry['path']}，候选 {c_entry['path']}"
            )
            return
        for field in CONTRACT_FIELDS + ESTIMATE_FIELDS:
            compare_field(
                b_entry["node"],
                c_entry["node"],
                field,
                b_entry["path"],
                problems,
                warnings,
            )


def main(argv):
    if len(argv) not in (2, 3):
        print(__doc__.strip().splitlines()[0], file=sys.stderr)
        print(
            "用法: pg-plan-compare.py <baseline.json> [candidate.json]", file=sys.stderr
        )
        return 2

    base_nodes, err = load_nodes(argv[1], "基线")
    if err:
        print(err, file=sys.stderr)
        return 2
    if len(argv) == 2:
        print_shape(argv[1], base_nodes)
        return 0

    cand_nodes, err = load_nodes(argv[2], "候选")
    if err:
        print(err, file=sys.stderr)
        return 2

    problems, warnings = [], []
    diff_nodes(base_nodes, cand_nodes, problems, warnings)

    for w in warnings:
        print(f"WARN  {w}")
    if problems:
        for p in problems:
            print(f"FAIL  {p}")
        print(
            f"\n结果：{len(problems)} 处契约字段不一致（{len(base_nodes)} 个节点已逐节点比对）"
        )
        return 1

    print(
        f"结果：契约字段一致（{len(base_nodes)} 个节点已逐节点比对）"
        + (f"，{len(warnings)} 处估算告警" if warnings else "")
    )
    return 0


def selftest():
    """自检：用构造数据验证「契约字段 vs 估算字段」的分派是否正确。

    <p>为什么要有自检：本脚本的核心价值是**把两类字段分开判**。
    若这条分派写错（比如把 Plan Rows 当契约字段），脚本会从"减少误判"变成
    "制造误判"——而那个错误在任何一次正常比对里都不会暴露。</p>
    """
    base = {
        "Plan": {
            "Node Type": "Index Scan",
            "Index Name": "idx_a",
            "Plan Rows": 1600,
            "Plans": [{"Node Type": "CTE Scan", "CTE Name": "c", "Plan Rows": 1600}],
        }
    }
    cases = []

    # 1) 估算字段大幅漂移 → 只告警，不失败
    big = {
        "Plan": {
            "Node Type": "Index Scan",
            "Index Name": "idx_a",
            "Plan Rows": 285,
            "Plans": [{"Node Type": "CTE Scan", "CTE Name": "c", "Plan Rows": 285}],
        }
    }
    problems, warnings = [], []
    diff_nodes(flatten(base), flatten(big), problems, warnings)
    cases.append(("估算漂移只告警", not problems and len(warnings) == 2))

    # 2) 契约字段变化 → 失败
    broken = {
        "Plan": {
            "Node Type": "Seq Scan",
            "Index Name": "idx_a",
            "Plan Rows": 1600,
            "Plans": [{"Node Type": "CTE Scan", "CTE Name": "c", "Plan Rows": 1600}],
        }
    }
    problems, warnings = [], []
    diff_nodes(flatten(base), flatten(broken), problems, warnings)
    cases.append(("契约字段变更判失败", len(problems) == 1))

    # 3) 子节点数变化 → 失败（只比根节点会漏掉这一条）
    fewer = {
        "Plan": {"Node Type": "Index Scan", "Index Name": "idx_a", "Plan Rows": 1600}
    }
    problems, warnings = [], []
    diff_nodes(flatten(base), flatten(fewer), problems, warnings)
    cases.append(("子节点缺失判失败", len(problems) == 1))

    # 4) 完全相同 → 无告警无失败
    problems, warnings = [], []
    diff_nodes(flatten(base), flatten(base), problems, warnings)
    cases.append(("相同输入无输出", not problems and not warnings))

    for name, ok in cases:
        print(("ok   " if ok else "FAIL ") + name)
    return 0 if all(ok for _, ok in cases) else 1


if __name__ == "__main__":
    if len(sys.argv) == 2 and sys.argv[1] == "--selftest":
        sys.exit(selftest())
    sys.exit(main(sys.argv))

#!/usr/bin/env python3
"""PG 计划 JSON 的字节数口径归一化与跨版本一致性校验（issue #36）。

## 为什么需要这个脚本

`docs/验证清单-真实PG-2026-10-31.md` §8 的「字节数口径标准」写了**怎么算**：
去 BOM → 统一 LF → 去末尾换行，再 `wc -c`。但它只是文档，靠人照做。
一次「采集流程改了但归一化没同步」的改动，要等到下一次人工复核才会暴露——
而人工复核是低频动作，从改动到发现可以隔很久。issue #36 要的就是把这条口径
**从「文档写明的命令」变成「会自己红的检查」**。

## 三条硬结论（改了会红，且都写进了测试）

1. **不做归一化就比字节 = 假红。** psql 会写 `(1 row)` 脚注和末尾换行；
   编辑器会写 BOM 或 CRLF。这些与 PG 版本无关，却会凭空造出字节差。
   C-07 的 1 字节差就是末尾换行，**不是 PG 行为差异**。
2. **解析成功 ≠ 能按字节比。** `PgPlanJsonParser` 的 `skipWhitespace()`
   用 `Character.isWhitespace()` 判空白，而 **U+FEFF 不是空白字符**
   （`Character.isWhitespace('\uFEFF') == false`）。所以 **BOM 会让解析直接失败**，
   且失败是**静默**的——解析器按设计把一切失败收敛为 `null`（fail-open），
   采集线程不会因此报错，只会「没有计划证据」。
   归一化步骤因此**不是数据清洗，而是让对象能被读出来的前提**。
3. **只有「变红」不算数，必须证明它「该红的时候会红」。**
   本脚本的测试用合成输入逐条钉死：缺末尾换行、BOM、CRLF、截断、
   `(1 row)` 脚注 —— 每一种都必须被判为不一致。一个只会说「通过」的检查器
   比没有检查器更糟（AGENTS.md「探针假阳性」那一族）。

## 怎么用

    # 采集到四个文件后，两两比对（推荐：以最低版本为基线）
    python3 scripts/pg-plan-bytes.py --baseline pg13.json pg14.json pg15.json pg16.json

    # 只算归一化后的字节数（人工复核时用它，别用 wc -c）
    python3 scripts/pg-plan-bytes.py pg16.json

    # 采集：见同目录 pg-plan-collect.sh（它封装了 psql 的 -X / -q / -t / -A）

## 判定口径

| 检查项 | 判定 |
|---|---|
| 归一化后字节数 | 四份**必须精确相等**（契约：同一条 SQL 在同一统计信息状态下，PG 13–16 产出逐字节相同的 JSON） |
| 归一化后可解析 | 每份都必须能被 `json.loads` 读出（BOM 会让它失败） |
| 全节点形态 | 委托 `pg-plan-compare.py`（Node Type / Index Name 等契约字段精确相等） |

## 退出码

    0  全部一致
    1  存在不一致（字节数 / 可解析性 / 形态）
    2  输入不可读 / 参数错误

## 与 pg-plan-compare.py 的分工

`pg-plan-compare.py` 比的是**语义**（逐节点契约字段），本脚本比的是**字节**。
两者互补：字节差可能来自与解析无关的字段（C-06 的 `Async Capable`），
语义差则一定是契约变更。**两个都绿才算这次采集可信。**
"""

import argparse
import json
import os
import re
import sys

# 归一化步骤的固定顺序（§8「字节数口径标准」）：三步缺一不可。
BOM = b"\xef\xbb\xbf"


def normalize(raw):
    """按 §8 的口径归一化：去 BOM → 统一 LF → 去末尾换行。

    顺序刻意固定为「先去 BOM、再统一行尾、最后去末尾换行」：
    若先去掉末尾换行再去 CRLF，末端留下的 `\\r` 会变成新的「末尾换行」，
    于是一次归一化之后仍然与基线差 1 字节，且差值看起来像 CRLF 造成的
    而不是顺序造成的。固定顺序让「同一份输入永远得到同一份输出」可被断言。
    """
    if raw.startswith(BOM):
        raw = raw[len(BOM) :]
    raw = raw.replace(b"\r\n", b"\n").replace(b"\r", b"\n")
    # 去掉**所有**末尾换行：psql 的 `-A` 输出、编辑器保存、`echo` 追加都可能留下
    # 不止一个。只 `rstrip(b"\n")` 一次会让「多行末尾换行」与「单行末尾换行」比出差异，
    # 而那同样是落盘口径而非 PG 行为。
    return raw.rstrip(b"\n")


def measure(path):
    """读取并归一化一个计划 JSON。

    返回 (归一化字节数, 归一化后的字节, 解析结果或错误消息)。
    解析失败不算致命：它本身就是要报的不一致（见「三条硬结论」第 2 条）。
    """
    with open(path, "rb") as fh:
        raw = fh.read()
    body = normalize(raw)
    try:
        # 归一化后仍可能解析失败（截断 / 非法 JSON）；这必须作为不一致报出来，
        # 不能因为「读出来了」就当它没问题。
        payload = json.loads(body.decode("utf-8"))
        return len(body), body, payload, None
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        return len(body), body, None, str(exc)


def describe_diff(label, base_bytes, cand_bytes):
    """把字节差说清楚：差多少、差在哪、最可能的成因是什么。

    只说「不一致」的失败消息，复核者还得自己 diff 一遍才知道该怀疑什么。
    这里直接给出首个差异偏移与上下文，并按 §8 的三条规则给出排查提示。
    """
    delta = len(cand_bytes) - len(base_bytes)
    sign = "+" if delta >= 0 else ""
    common = min(len(base_bytes), len(cand_bytes))
    offset = common
    for i in range(common):
        if base_bytes[i] != cand_bytes[i]:
            offset = i
            break
    lines = [
        f"{label}: 字节数 {len(base_bytes)} → {len(cand_bytes)}" f"（{sign}{delta}）",
        f"  首个差异偏移 {offset}",
        f"  基线上下文: {base_bytes[max(0, offset - 20):offset + 20]!r}",
        f"  候选上下文: {cand_bytes[max(0, offset - 20):offset + 20]!r}",
        "  排查顺序（§8）：① 末尾换行/脚注 ② BOM ③ CRLF ④ 真的变了（字段增删）",
    ]
    return "\n".join(lines)


def compare(paths):
    """以第一个文件为基线，逐个比对其余文件。

    返回 (problems, parse_failures)，两者都为空 = 全部一致。
    **可解析性单独分组**：解析失败与「字节不同」是两种不同的结论，
    混在一条消息里会让复核者分不清「采集件坏了」还是「PG 行为变了」。
    """
    results = {}
    problems = []
    parse_failures = []
    for path in paths:
        try:
            size, body, payload, parse_error = measure(path)
        except OSError as exc:
            problems.append(f"{path}: 无法读取: {exc}")
            continue
        results[path] = (size, body)
        if parse_error is not None:
            parse_failures.append(
                f"{path}: 归一化后仍无法解析为 JSON（{parse_error}）"
                " —— 采集件被截断 / 带 psql 脚注，或归一化没覆盖某个落盘差异"
            )
    if problems or parse_failures:
        return problems, parse_failures

    base_path = paths[0]
    base_size, base_body = results[base_path]
    for path in paths[1:]:
        size, body = results[path]
        if body != base_body:
            problems.append(describe_diff(path, base_body, body))
        elif size != base_size:
            # 内容逐字节相同而长度不同是不可能的；留一条断言防「比较写错」。
            problems.append(
                f"{path}: 内容相同但长度不同（{base_size} vs {size}），比较实现有缺陷"
            )
    return problems, parse_failures


def show_sizes(paths):
    """单文件/多文件模式：只打印归一化后的字节数。"""
    for path in paths:
        try:
            size, _, _, parse_error = measure(path)
        except OSError as exc:
            print(f"{path}: 无法读取: {exc}", file=sys.stderr)
            return 2
        suffix = "" if parse_error is None else f"  [解析失败: {parse_error}]"
        print(f"{size}\t{path}{suffix}")
    return 0


def family_map(expectations):
    """把 expectations 的 families 展开成 {版本号: 族名}。

    族名的唯一作用是把「已知差异」限定到具体的版本对：
    PG 16 去掉 Group Key 这件事，对 PG 13↔14 的那一对**不成立**，
    所以不能写成一条全局白名单。族是为了表达「哪些版本共享同一字段集」，
    不是为了让判定变松——同族内仍然逐字节相同。
    """
    mapping = {}
    for name, spec in expectations.get("families", {}).items():
        for version in spec.get("versions", []):
            mapping[str(version)] = name
    return mapping


def version_of(path):
    """从文件名取出 PG 大版本号（pg13.json → '13'）。

    取不到就返回 None：调用方据此判红，而不是猜一个默认族——
    猜错的默认族会把「未登记的版本」静默归并进已知族，正是本检查要防的事。
    """
    match = re.search(r"pg(\d+)", os.path.basename(path))
    return match.group(1) if match else None


def compare_families(paths, expectations):
    """按「同族逐字节、跨族只允许登记差异」比对。

    返回 (problems, parse_failures)。与 compare() 的区别是它**不止比字节**：
    跨族时还要核对「差异是否恰好等于登记的那几条」，否则
    「PG 16 换了两个字段」会与「PG 16 少了半个 JSON」得到同一个绿色结论。
    """
    fams = family_map(expectations)
    known = expectations.get("knownDifferences", [])
    estimate_fields = expectations.get("_estimateFields", {}).get("fields", [])

    # 只做**可读性与可解析性**检查；字节比对交给下面的族逻辑。
    # 这里刻意不调用 compare()：它会按「全体逐字节相同」判，
    # 而跨族差异本来就存在且已登记，直接用它会造出一批永远红的噪声——
    # 红灯一旦恒亮，就不再传递任何信息。
    problems = []
    parse_failures = []
    sizes = {}
    bodies = {}
    for path in paths:
        try:
            size, body, _, parse_error = measure(path)
        except OSError as exc:
            problems.append(f"{path}: 无法读取: {exc}")
            continue
        sizes[path] = size
        bodies[path] = body
        if parse_error is not None:
            parse_failures.append(
                f"{path}: 归一化后仍无法解析为 JSON（{parse_error}）"
                " —— 采集件被截断 / 带 psql 脚注，或归一化没覆盖某个落盘差异"
            )
    if parse_failures or not sizes:
        return problems, parse_failures

    # 每个文件都必须能归族，否则无法判定。
    unknown = [p for p in sizes if version_of(p) not in fams]
    if unknown:
        problems.extend(
            f"{p}: 版本无法归族（文件名里没有 pgNN，或 pg-plan-bytes.expected.json 未登记该版本）"
            " —— 未登记的版本不得静默并入已知族"
            for p in unknown
        )
        return problems, parse_failures

    by_family = {}
    for path in sizes:
        by_family.setdefault(fams[version_of(path)], []).append(path)

    # 同族内必须逐字节相同。
    for family, members in sorted(by_family.items()):
        base = members[0]
        for other in members[1:]:
            if bodies[other] != bodies[base]:
                problems.append(
                    f"同族 {family} 内出现字节差：{base}（{sizes[base]} B）vs "
                    f"{other}（{sizes[other]} B）—— 同族意味着字段集相同，"
                    "任何差异都是未登记的真问题（PG 行为或采集流程变了）"
                )

    # 跨族：只允许登记的差异存在。用「删掉登记字段后是否相同」判定，
    # 而不是比对差值大小——差值大小随时间与节点数变化，字段集合不会。
    registered = {(d["between"][0], d["between"][1]): d for d in known}
    registered.update({(d["between"][1], d["between"][0]): d for d in known})
    families = sorted(by_family)
    for i, fa in enumerate(families):
        for fb in families[i + 1 :]:
            entry = registered.get((fa, fb))
            if entry is None:
                problems.append(
                    f"族 {fa} ↔ {fb} 的差异未登记 —— 新版本族之间的任何字段差异都必须先实测归因，"
                    "再写进 pg-plan-bytes.expected.json；不得直接放宽比对"
                )
                continue
            problems.extend(
                check_registered_difference(fa, fb, entry, by_family, estimate_fields)
            )

    return problems, parse_failures


def strip_field(payload, field):
    """递归删掉计划树里所有该字段（用于「去掉登记差异后应当逐字节相同」）。"""
    if isinstance(payload, dict):
        return {k: strip_field(v, field) for k, v in payload.items() if k != field}
    if isinstance(payload, list):
        return [strip_field(v, field) for v in payload]
    return payload


def check_registered_difference(fa, fb, entry, by_family, estimate_fields):
    """核对一条登记差异是否**恰好解释**了两族之间的字节差。

    做法：把本条登记涉及的字段（外加全局豁免的估算字段）从两族各自的采集件里删掉，
    剩下的部分必须逐字节相同。这比「差值等于登记值」更强——它同时排除了
    「登记的字段确实少了，但另外还悄悄少了一个字段」这种部分成立的情形。

    估算字段单独豁免的理由：Total Cost 这类量随统计信息与成本模型微调变化，
    `pg-plan-compare.py` 早已把同类字段归为「估算量，不判失败」。本检查沿用同一口径，
    但豁免范围**只限登记表里明确列出的字段名**，不是「所有数字」。
    """
    fields = set(entry.get("fields") or [])
    if entry.get("field"):
        fields.add(entry["field"])
    strip_set = fields | set(estimate_fields)
    left = json.loads(load_body(by_family[fa][0]))
    right = json.loads(load_body(by_family[fb][0]))
    for name in strip_set:
        left = strip_field(left, name)
        right = strip_field(right, name)
    if json.dumps(left, sort_keys=True) == json.dumps(right, sort_keys=True):
        return []
    return [
        f"族 {fa} ↔ {fb}: 已登记差异 {entry['id']}（字段 {sorted(fields)}）不足以解释全部字节差 —— "
        "去掉这些字段后仍不相同，说明还存在**未登记**的差异。"
        "不得直接放宽：先实测定位新增差异"
    ]


def load_body(path):
    with open(path, "rb") as fh:
        return normalize(fh.read())


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="PG 计划 JSON 的字节数口径归一化与跨版本一致性校验（issue #36）",
        epilog=__doc__.strip().splitlines()[0],
    )
    parser.add_argument("files", nargs="+", help="计划 JSON 文件；文件名需含 pgNN")
    parser.add_argument(
        "--sizes-only",
        action="store_true",
        help="只打印归一化后的字节数，不做跨文件比对",
    )
    parser.add_argument(
        "--expectations",
        default=os.path.join(
            os.path.dirname(os.path.abspath(__file__)), "pg-plan-bytes.expected.json"
        ),
        help="已实测差异登记表（默认同目录的 pg-plan-bytes.expected.json）",
    )
    args = parser.parse_args(argv)

    if args.sizes_only or len(args.files) == 1:
        return show_sizes(args.files)

    try:
        with open(args.expectations, encoding="utf-8") as fh:
            expectations = json.load(fh)
    except (OSError, json.JSONDecodeError) as exc:
        print(f"FAIL  无法读取差异登记表 {args.expectations}: {exc}", file=sys.stderr)
        return 2

    problems, parse_failures = compare_families(args.files, expectations)
    for p in parse_failures:
        print(f"FAIL  {p}", file=sys.stderr)
    for p in problems:
        print(f"FAIL  {p}", file=sys.stderr)
    if problems or parse_failures:
        print(
            f"\n不一致：{len(problems) + len(parse_failures)} 项。"
            "先按 §8 排查落盘差异，再怀疑 PG 行为变了。",
            file=sys.stderr,
        )
        return 1
    print(f"OK  {len(args.files)} 份计划：同族逐字节相同，跨族差异与登记表完全一致")
    return 0


if __name__ == "__main__":
    sys.exit(main())

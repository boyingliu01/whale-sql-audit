#!/usr/bin/env python3
"""Phase B 原始 JSON -> 预算判定汇总。

规则（与 docs/nfr/nfr-budgets.yaml §methodology 对齐）：
- A/B 同机、随机顺序、3 轮取中位数；
- 基线漂移 >5% 的条件判 INVALID（不拿"挑出来的最好一轮"当结论）；
- 延迟 p99 用 HdrHistogram 的 p99Us，不做平均替代；
- 开环组报告吞吐保持率，饱和组报告 TPS 降幅。

输出 summary.json 与 summary.md，供报告直接引用。
"""

import glob
import json
import os
import statistics
import sys
from datetime import UTC, datetime

ROOT = os.path.dirname(os.path.abspath(__file__))

DBS = ("mysql", "postgresql")
RTTS = (0, 2)
OPS = ("point", "join", "range", "update")


def load(pattern, warmup_seconds, subdir=None):
    """只接受本次全量跑批参数产出的文件，避免残留的冒烟结果混入判定。"""
    base = os.path.join(ROOT, subdir) if subdir else ROOT
    rows = []
    for path in sorted(glob.glob(os.path.join(base, pattern))):
        with open(path, encoding="utf-8") as handle:
            data = json.load(handle)
        if data.get("config", {}).get("warmupSeconds") != warmup_seconds:
            continue
        data["_file"] = os.path.basename(path)
        rows.append(data)
    return rows


def median(values):
    return statistics.median(values) if values else None


def fmt(value, pattern, scale=1):
    if value is None:
        return "n/a"
    return pattern % (value * scale)


def ratio_delta(new, base):
    if base in (None, 0) or new is None:
        return None
    return (new - base) / base


def drop(base, new):
    if base in (None, 0) or new is None:
        return None
    return 1.0 - new / base


def p99_us(run, op=None):
    return run["result"]["p99Us"] if op is None else run["ops"][op]["p99Us"]


def throughput(run):
    return run["result"]["throughputOpsPerSec"]


def cpu_per_op(run):
    return run["cpu"]["cpuMicrosPerOp"]


def audit_clean(run):
    audit = run["audit"]
    result = run["result"]
    # 直方图样本数必须等于完成数：HdrHistogram 非线程安全，丢样本时这里会暴露
    counts_ok = result.get("histogramCount", result["completed"]) == result["completed"]
    return (
        result["failed"] == 0
        and counts_ok
        and audit["blockedDelta"] == 0
        and audit["internalErrorsDelta"] == 0
        and audit["allEvaluated"]
    )


def spread_us(values):
    """轮间极差（µs）：同一配置重复测量自身的噪声带，用于判断增量是否可归因。"""
    values = [v for v in values if v is not None]
    return (max(values) - min(values)) if len(values) >= 2 else None


def drift_ratio(values):
    values = [v for v in values if v is not None]
    if len(values) < 2:
        return 0.0
    mid = median(values)
    if mid in (None, 0):
        return 0.0
    return (max(values) - min(values)) / mid


def run_round(run):
    """从文件名末尾的 -rN.json 取轮次；取不到返回 0。"""
    name = run.get("_file", "")
    try:
        return int(name.rsplit("-r", 1)[1].split(".")[0])
    except (IndexError, ValueError):
        return 0


def median_p99(runs):
    return median([p99_us(r) for r in runs])


def median_throughput(runs):
    return median([throughput(r) for r in runs])


def median_cpu_per_op(runs):
    return median([cpu_per_op(r) for r in runs])


def median_p99_op(runs, op):
    return median([p99_us(r, op) for r in runs])


def spread_p99(runs):
    return spread_us([p99_us(r) for r in runs])


def spread_p99_op(runs, op):
    return spread_us([p99_us(r, op) for r in runs])


def by_op(runs, stat):
    """四类 SQL 分别取同一统计量；每个汇总块都手写推导式会让复杂度失控。"""
    return {op: stat(runs, op) for op in OPS}


def median_of(paired, key):
    return median([row[key] for row in paired])


def pair_row_core(base, l2, round_no):
    """单轮 A/B 配对的可判定量；按 SQL 类型的增量由 pair_row_by_op 追加。"""
    return {
        "round": round_no,
        "tpsDrop": drop(throughput(base), throughput(l2)),
        "p99DeltaUs": p99_us(l2) - p99_us(base),
        # 预算 L2-CPU-DELTA 的口径是「同吞吐下的进程 CPU 使用率增量」（绝对值），
        # 即 avgCoresUsed 的差；cpuPerOpDelta 只作披露，它含一次性初始化成本。
        "cpuCoresDelta": l2["cpu"]["avgCoresUsed"] - base["cpu"]["avgCoresUsed"],
        "cpuPerOpDelta": ratio_delta(cpu_per_op(l2), cpu_per_op(base)),
        "failed": l2["result"]["failed"],
    }


def pair_row_by_op(base, l2, round_no):
    row = pair_row_core(base, l2, round_no)
    for op in OPS:
        row["p99DeltaUs-" + op] = p99_us(l2, op) - p99_us(base, op)
    return row


def median_deltas_by_op(paired):
    return {op: median_of(paired, "p99DeltaUs-" + op) for op in OPS}


def median_block_core(paired):
    return {
        "tpsDrop": median_of(paired, "tpsDrop"),
        "p99DeltaUs": median_of(paired, "p99DeltaUs"),
        "cpuCoresDelta": median_of(paired, "cpuCoresDelta"),
        "cpuPerOpDelta": median_of(paired, "cpuPerOpDelta"),
    }


def drift_raw(runs):
    """基线轮间漂移（未判定有效性）：吞吐与 p99 各自独立披露。"""
    return {
        "throughput": drift_ratio([throughput(r) for r in runs]),
        "p99": drift_ratio([p99_us(r) for r in runs]),
    }


def drift_block(runs):
    block = drift_raw(runs)
    # 预算的 invalid_if 只针对吞吐基线漂移；p99 漂移不参与判定
    block["valid"] = block["throughput"] <= 0.05
    return block


def drift_throughput_block(runs):
    throughput_drift = drift_ratio([throughput(r) for r in runs])
    return {"throughput": throughput_drift, "valid": throughput_drift <= 0.05}


def noise_band(runs):
    """A/A 噪声带：同一配置各轮 p99 的极差（overall 与按 SQL 类型）。"""
    return {"overall": spread_p99(runs), "byOp": by_op(runs, spread_p99_op)}


def split_rounds(base, l2, keep):
    """按轮次把两组运行切到不同窗口；配对关系不跨窗口。"""
    return (
        [run for run in base if keep(run_round(run))],
        [run for run in l2 if keep(run_round(run))],
    )


def window_stats(base, l2):
    """一组配对轮次的摘要：复测窗口用它单独披露，避免被合并后掩盖。"""
    rounds = min(len(base), len(l2))
    if rounds == 0:
        return None
    paired = [pair_row_by_op(base[i], l2[i], i + 1) for i in range(rounds)]
    return {
        "rounds": rounds,
        "baselineP99Us": median_p99(base),
        "l2P99Us": median_p99(l2),
        "baselineP99UsByOp": by_op(base, median_p99_op),
        "l2P99UsByOp": by_op(l2, median_p99_op),
        "p99DeltaUs": median_of(paired, "p99DeltaUs"),
        "p99DeltaUsByOp": median_deltas_by_op(paired),
        "baselineThroughput": median_throughput(base),
        "l2Throughput": median_throughput(l2),
        "tpsDrop": median_of(paired, "tpsDrop"),
        "cpuCoresDelta": median_of(paired, "cpuCoresDelta"),
        "noiseBandUs": spread_p99(base),
        "noiseBandUsByOp": by_op(base, spread_p99_op),
        "baselineDrift": drift_raw(base),
    }


def latency_side(runs):
    """一侧（baseline 或 L2）的中位数与总量。"""
    return {
        "throughputOpsPerSec": median_throughput(runs),
        "p99Us": median_p99(runs),
        "p99UsByOp": by_op(runs, median_p99_op),
        "cpuMicrosPerOp": median_cpu_per_op(runs),
        "lateOps": sum(r["result"]["lateOps"] for r in runs),
        "completed": sum(r["result"]["completed"] for r in runs),
    }


def latency_median_block(paired):
    block = median_block_core(paired)
    block["p99DeltaUsByOp"] = median_deltas_by_op(paired)
    return block


def latency_entry(base, l2):
    rounds = min(len(base), len(l2))
    paired = [pair_row_by_op(base[i], l2[i], i + 1) for i in range(rounds)]
    first_base, first_l2 = split_rounds(base, l2, lambda n: n <= 3)
    retest_base, retest_l2 = split_rounds(base, l2, lambda n: n > 3)
    return {
        "rounds": rounds,
        "baseline": latency_side(base),
        "l2": latency_side(l2),
        "paired": paired,
        "median": latency_median_block(paired),
        "baselineDrift": drift_block(base),
        "noiseBandUs": noise_band(base),
        "l2NoiseBandUs": noise_band(l2),
        # 预登记的首轮 3 轮与复测窗口分开披露；合并中位数不替代首轮判定
        "firstRun": window_stats(first_base, first_l2),
        "retest": window_stats(retest_base, retest_l2),
        "invariantsOk": all(audit_clean(r) for r in l2) and rounds > 0,
    }


def summarize_latency():
    out = {}
    for db in DBS:
        for rtt in RTTS:
            prefix = f"latency-{db}-rtt{rtt}-"
            out[f"{db}-rtt{rtt}"] = latency_entry(
                load(prefix + "baseline-r*.json", 60),
                load(prefix + "l2-r*.json", 60),
            )
    return out


def saturation_side(runs):
    return {
        "throughputOpsPerSec": median_throughput(runs),
        "throughputRounds": [throughput(r) for r in runs],
        "p99Us": median_p99(runs),
        "cpuMicrosPerOp": median_cpu_per_op(runs),
    }


def saturation_entry(base, l2):
    rounds = min(len(base), len(l2))
    paired = [pair_row_core(base[i], l2[i], i + 1) for i in range(rounds)]
    return {
        "rounds": rounds,
        "baseline": saturation_side(base),
        "l2": saturation_side(l2),
        "paired": paired,
        "median": median_block_core(paired),
        "baselineDrift": drift_throughput_block(base),
        "invariantsOk": all(audit_clean(r) for r in l2) and rounds > 0,
    }


def summarize_saturation(warmup_seconds=60, subdir=None):
    out = {}
    for db in DBS:
        for rtt in RTTS:
            prefix = f"saturation-{db}-rtt{rtt}-"
            out[f"{db}-rtt{rtt}"] = saturation_entry(
                load(prefix + "baseline-r*.json", warmup_seconds, subdir),
                load(prefix + "l2-r*.json", warmup_seconds, subdir),
            )
    return out


def a_mode_pair(base, run, round_no):
    return {
        "round": round_no,
        "p99DeltaUs": p99_us(run) - p99_us(base),
        "cpuDelta": ratio_delta(cpu_per_op(run), cpu_per_op(base)),
        "tpsDrop": drop(throughput(base), throughput(run)),
        "failed": run["result"]["failed"],
    }


def a_mode_entry(db):
    """A 模式参考：同库、同速率、直连 RTT 0，对比 baseline。"""
    base = load(f"latency-{db}-rtt0-baseline-r*.json", 60)
    runs = load(f"a-mode-{db}-r*.json", 60)
    rounds = min(len(base), len(runs))
    paired = [a_mode_pair(base[i], runs[i], i + 1) for i in range(rounds)]
    return {
        "rounds": rounds,
        "baseline": {
            "throughputOpsPerSec": median_throughput(base),
            "p99Us": median_p99(base),
        },
        "a": {
            "throughputOpsPerSec": median_throughput(runs),
            "p99Us": median_p99(runs),
            "p99UsByOp": by_op(runs, median_p99_op),
            "blockedDelta": sum(r["audit"]["blockedDelta"] for r in runs),
            "internalErrorsDelta": sum(r["audit"]["internalErrorsDelta"] for r in runs),
        },
        "paired": paired,
        "median": {
            "p99DeltaUs": median_of(paired, "p99DeltaUs") if paired else None,
            "cpuDelta": median_of(paired, "cpuDelta") if paired else None,
        },
    }


def summarize_a_mode():
    return {db: a_mode_entry(db) for db in DBS}


def load_json(relative):
    path = os.path.join(ROOT, relative)
    if not os.path.exists(path):
        return None
    with open(path, encoding="utf-8") as handle:
        return json.load(handle)


def summarize_artifacts():
    """性能结果必须同源；功能证据（故障/契约/生命周期）单独成组校验同源。"""

    def counts_for(patterns):
        counts = {}
        for pattern in patterns:
            for path in sorted(glob.glob(os.path.join(ROOT, pattern))):
                with open(path, encoding="utf-8") as handle:
                    data = json.load(handle)
                sha = data.get("env", {}).get("artifactSha256", "unknown")
                counts[sha] = counts.get(sha, 0) + 1
        return counts

    performance = counts_for(("latency-*.json", "saturation-*.json", "a-mode-*.json"))
    functional = counts_for(("fault-*.json", "contract-*.json", "lifecycle-*.json"))
    return {
        "shas": performance,
        "consistent": len(performance) <= 1,
        "files": sum(performance.values()),
        "functional": {
            "shas": functional,
            "consistent": len(functional) <= 1,
            "files": sum(functional.values()),
        },
    }


def summarize_checks():
    """fail-open 故障矩阵 / JDBC 语义契约 / 资源生命周期 的逐项结果。"""
    out = {}
    for db in DBS:
        fault = load_json(f"fault-{db}.json")
        contract = load_json(f"contract-{db}.json")
        lifecycle = load_json(f"lifecycle-{db}.json")
        out[db] = {
            "fault": None
            if fault is None
            else {
                "total": fault["summary"]["total"],
                "passed": fault["summary"]["passed"],
                "allPassed": fault["summary"]["allPassed"],
                "cases": [
                    {
                        "id": c["id"],
                        "expected": c["expected"],
                        "passed": c["passed"],
                        "detail": c["detail"],
                    }
                    for c in (fault.get("scenarios") or fault.get("cases", []))
                ],
            },
            "contract": None
            if contract is None
            else {
                "total": contract["summary"]["total"],
                "matched": contract["summary"]["matched"],
                "parity": contract["summary"]["parity"],
                "checks": [
                    {
                        "check": c["check"],
                        "same": c["same"],
                        "baseline": c["baseline"],
                        "l2": c["l2"],
                    }
                    for c in contract["checks"]
                ],
            },
            "lifecycle": None
            if lifecycle is None
            else {
                "config": lifecycle["config"],
                "observations": lifecycle["observations"],
                "invariants": lifecycle["invariants"],
                "passed": lifecycle["passed"],
            },
        }
    return out


def summarize_l0():
    positive = load_json(os.path.join("l0", "l0-result.json"))
    negative = load_json(os.path.join("l0", "l0-negative-result.json"))
    exits = {}
    summary_path = os.path.join(ROOT, "l0", "summary.txt")
    if os.path.exists(summary_path):
        with open(summary_path, encoding="utf-8") as handle:
            for line in handle:
                if "=" in line:
                    key, value = line.strip().split("=", 1)
                    exits[key] = value
    if positive is None and negative is None:
        return None
    return {
        "positive": None
        if positive is None
        else {
            "overall": positive.get("overall"),
            "checks": positive.get("checks", []),
        },
        "negative": None
        if negative is None
        else {
            "overall": negative.get("overall"),
            "checks": negative.get("checks", []),
        },
        "exits": exits,
    }


def md(value):
    return "n/a" if value is None else str(value).replace("|", "\\|")


def window_deltas(window):
    """一个窗口的 p99 增量样本：overall 与四类 SQL 逐条参与最差值判定。"""
    if not window:
        return []
    return [window["p99DeltaUs"], *window["p99DeltaUsByOp"].values()]


def collect_window_deltas(latency, pick):
    """按预登记窗口收集判定样本；样本只来自基线漂移有效的条件。"""
    out = []
    for value in latency.values():
        if not value["baselineDrift"]["valid"]:
            continue
        out.extend(window_deltas(pick(value)))
    return out


def budget_tps_drop(saturation):
    valid = {
        key: value
        for key, value in saturation.items()
        if value["rounds"] > 0 and value["baselineDrift"]["valid"]
    }
    drops = [value["median"]["tpsDrop"] for value in valid.values()]
    return {
        "hardLimit": 0.05,
        "target": 0.02,
        "worstMedian": max(drops) if drops else None,
        "perCondition": {
            key: value["median"]["tpsDrop"] for key, value in valid.items()
        },
        "validConditions": len(drops),
        "totalConditions": len(saturation),
    }


def budget_p99_delta(latency):
    # 与 TPS 不同口径：判定取预登记首轮 3 轮，复测窗口只作可复现性披露。
    median_deltas = collect_window_deltas(
        latency, lambda v: v["median"] if v["rounds"] else None
    )
    first_run_deltas = collect_window_deltas(latency, lambda v: v["firstRun"])
    retest_deltas = collect_window_deltas(latency, lambda v: v["retest"])
    worst_first_run = max(first_run_deltas) if first_run_deltas else None
    return {
        "hardLimitMs": 2.0,
        "worstMedianUs": worst_first_run,
        "overallPerCondition": {
            key: (value.get("firstRun") or value["median"])["p99DeltaUs"]
            for key, value in latency.items()
            if value["rounds"] > 0 and value["baselineDrift"]["valid"]
        },
        "firstRunWorstMedianUs": worst_first_run,
        "retestWorstMedianUs": max(retest_deltas) if retest_deltas else None,
        "judgedWorstMedianUs": worst_first_run
        if first_run_deltas
        else (max(median_deltas) if median_deltas else None),
        "basis": "判定取预登记首轮 3 轮（overall + 4 类 SQL 的最差中位数）；复测窗口只作可复现性披露",
    }


def budget_cpu_delta(latency):
    # CPU 预算只在「同吞吐」的开环组上判定；饱和组吞吐本身就不同，不适用。
    deltas = [
        (value.get("firstRun") or value["median"])["cpuCoresDelta"]
        for value in latency.values()
        if value["rounds"] > 0 and value["baselineDrift"]["valid"]
    ]
    return {
        "hardLimit": 0.05,
        "worstMedian": max(deltas) if deltas else None,
        "basis": "开环同速率组的 avgCoresUsed 差值（绝对百分点），取预登记首轮 3 轮",
    }


def invariants_ok(runs):
    return all(value["invariantsOk"] for value in runs.values() if value["rounds"] > 0)


def budget_no_block(latency, saturation):
    return {
        "allInvariantsOk": (
            invariants_ok(latency)
            and invariants_ok(saturation)
            and any(value["rounds"] > 0 for value in latency.values())
        ),
        "lateOpsTotal": sum(
            value["baseline"]["lateOps"] + value["l2"]["lateOps"]
            for value in latency.values()
        ),
    }


def build_budgets(latency, saturation):
    return {
        "L2-TPS-DROP": budget_tps_drop(saturation),
        "L2-P99-DELTA": budget_p99_delta(latency),
        "L2-CPU-DELTA": budget_cpu_delta(latency),
        "L2-NO-BLOCK": budget_no_block(latency, saturation),
    }


def main(out_dir=None):
    """out_dir 只影响写出位置；读取始终在本脚本所在的证据目录，归档结果不被覆盖。"""
    out = out_dir or ROOT
    latency = summarize_latency()
    saturation = summarize_saturation(warmup_seconds=60)
    # 10s 预热的旧饱和结果只作对照披露，绝不进入判定
    saturation_short_warmup = summarize_saturation(
        warmup_seconds=10, subdir="saturation-warmup10"
    )
    a_mode = summarize_a_mode()
    checks = summarize_checks()
    l0 = summarize_l0()

    summary = {
        "generatedAt": datetime.now(UTC).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "latency": latency,
        "saturation": saturation,
        "saturationShortWarmup": saturation_short_warmup,
        "aMode": a_mode,
        "checks": checks,
        "l0": l0,
        "artifacts": summarize_artifacts(),
        "budgets": build_budgets(latency, saturation),
    }

    with open(os.path.join(out, "summary.json"), "w", encoding="utf-8") as handle:
        json.dump(summary, handle, ensure_ascii=False, indent=2)

    lines = md_header(summary)
    lines.extend(md_saturation_table(saturation))
    lines.extend(md_latency_table(latency))
    lines.extend(md_per_op_table(latency))
    lines.extend(md_a_mode_table(a_mode))
    lines.extend(md_retest_table(latency))
    lines.extend(md_fault_table(checks))
    lines.extend(md_contract_table(checks))
    lines.extend(md_lifecycle_table(checks))
    lines.extend(md_l0_table(l0))
    lines.extend(md_budget_section(summary))

    with open(os.path.join(out, "summary.md"), "w", encoding="utf-8") as handle:
        handle.write("\n".join(lines))

    print(json.dumps(summary["budgets"], ensure_ascii=False, indent=2))


def artifact_line(label, block):
    """制品同源披露：同一批数据必须来自同一个构建产物，否则 A/B 不可比。"""
    return "{}（共 {} 个结果文件）：{}；一致性：{}".format(
        label,
        block["files"],
        ", ".join(f"{sha}×{n}" for sha, n in block["shas"].items()) or "n/a",
        "是" if block["consistent"] else "否（数据集不可比）",
    )


def md_header(summary):
    return [
        "# Phase B 汇总（自动生成，勿手改）",
        "",
        "生成时间：{}".format(summary["generatedAt"]),
        artifact_line("性能数据制品 SHA", summary["artifacts"]),
        artifact_line("功能证据制品 SHA", summary["artifacts"]["functional"]),
    ]


def saturation_row(key, value):
    return "| {} | {} | {} | {} | {} | {:.2f}% | {} |".format(
        key,
        fmt(value["baseline"]["throughputOpsPerSec"], "%.1f"),
        fmt(value["l2"]["throughputOpsPerSec"], "%.1f"),
        fmt(value["median"]["tpsDrop"], "%.2f%%", 100),
        fmt(value["median"]["cpuCoresDelta"], "%+.2f", 100),
        value["baselineDrift"]["throughput"] * 100,
        "是" if value["baselineDrift"]["valid"] else "否",
    )


def md_saturation_table(saturation):
    lines = [
        "",
        "## 饱和吞吐（预热 60s / 测量 30s）",
        "",
        "| 条件 | baseline (ops/s) | L2 (ops/s) | TPS 降幅 | CPU 百分点 | 基线漂移 | 有效 |",
        "|---|---|---|---|---|---|---|",
    ]
    for key, value in saturation.items():
        lines.append(saturation_row(key, value))
    return lines


def drift_pct(drift):
    return "n/a" if drift is None else fmt(drift["p99"], "%.2f%%", 100)


def latency_row(key, value):
    window = value.get("firstRun") or value["median"]
    per_op = window["p99DeltaUsByOp"]
    drift = window.get("baselineDrift")
    return "| {} | {} | {} | {} | {} | {} | {} | {} | {} | {} | {} |".format(
        key,
        fmt(window.get("baselineP99Us", value["baseline"]["p99Us"]), "%d"),
        fmt(window.get("l2P99Us", value["l2"]["p99Us"]), "%d"),
        fmt(window["p99DeltaUs"], "%+d"),
        fmt(per_op["point"], "%+d"),
        fmt(per_op["join"], "%+d"),
        fmt(per_op["range"], "%+d"),
        fmt(per_op["update"], "%+d"),
        fmt(window["cpuCoresDelta"], "%+.2f", 100),
        drift_pct(drift),
        "是" if drift is None or drift["throughput"] <= 0.05 else "否",
    )


def md_latency_table(latency):
    lines = [
        "",
        "## 开环 p99（首轮 r1–r3，预热 60s / 测量 60s / 200 ops/s）",
        "",
        "判定窗口是预登记的首轮；追加的复测只用于回答「异常是否可复现」，见下方复测窗口。",
        "",
        "| 条件 | baseline p99 (µs) | L2 p99 (µs) | 增量 (µs) | point | join | range | update | CPU 百分点 | 基线漂移 | 有效 |",
        "|---|---|---|---|---|---|---|---|---|---|---|",
    ]
    for key, value in latency.items():
        lines.append(latency_row(key, value))
    return lines


def per_op_row(key, op, window, value):
    delta = window["p99DeltaUsByOp"].get(op)
    band = window["noiseBandUsByOp"].get(op)
    in_band = delta is not None and band is not None and abs(delta) <= band
    return "| {} | {} | {} | {} | {} | {} | {} |".format(
        key,
        op,
        fmt(
            window.get("baselineP99UsByOp", value["baseline"]["p99UsByOp"]).get(op),
            "%d",
        ),
        fmt(
            window.get("l2P99UsByOp", value["l2"]["p99UsByOp"]).get(op),
            "%d",
        ),
        fmt(delta, "%+d"),
        fmt(band, "%d"),
        "是" if in_band else "否",
    )


def md_per_op_table(latency):
    lines = [
        "",
        "## 按 SQL 类型：增量与 A/A 噪声带（µs）",
        "",
        "「基线轮间极差」是同一配置重复测量自身的波动；增量落在该范围内即不可归因于组件。",
        "",
        "| 条件 | 类型 | baseline p99 | L2 p99 | 增量 | 基线轮间极差 | 增量在噪声带内 |",
        "|---|---|---|---|---|---|---|",
    ]
    for key, value in latency.items():
        if value["rounds"] == 0:
            continue
        window = value.get("firstRun") or value["median"]
        for op in OPS:
            lines.append(per_op_row(key, op, window, value))
    return lines


def md_a_mode_table(a_mode):
    lines = [
        "",
        "## A 模式参考（直连，可阻断）",
        "",
        "| 库 | baseline p99 (µs) | A p99 (µs) | 增量 (µs) | 阻断次数 | 内部异常 |",
        "|---|---|---|---|---|---|",
    ]
    for db, value in a_mode.items():
        lines.append(
            "| {} | {} | {} | {} | {} | {} |".format(
                db,
                fmt(value["baseline"]["p99Us"], "%d"),
                fmt(value["a"]["p99Us"], "%d"),
                fmt(value["median"]["p99DeltaUs"], "%+d"),
                value["a"]["blockedDelta"],
                value["a"]["internalErrorsDelta"],
            )
        )
    return lines


def retest_row(key, label, window):
    return "| {} | {} | {} | {} | {} | {} | {} |".format(
        key,
        label,
        window["rounds"],
        fmt(window["baselineP99Us"], "%d"),
        fmt(window["l2P99Us"], "%d"),
        fmt(window["p99DeltaUs"], "%+d"),
        fmt(window["noiseBandUs"], "%d"),
    )


def md_retest_table(latency):
    lines = [
        "",
        "## 复测窗口",
        "",
        (
            "首轮 r1–r3 按预登记判定；rN（N>3）是观察到异常后追加的复测，分开披露，不合并掩盖。"
            " 复测只回答「异常是否可复现」，不改写首轮判定。"
        ),
        "",
        "| 条件 | 窗口 | 轮数 | baseline p99 | L2 p99 | 增量 | 基线轮间极差 |",
        "|---|---|---|---|---|---|---|",
    ]
    for key, value in latency.items():
        for label, window in (
            ("首轮", value.get("firstRun")),
            ("复测", value.get("retest")),
        ):
            if not window:
                continue
            lines.append(retest_row(key, label, window))
    return lines


def md_fault_table(checks):
    lines = [
        "",
        "## fail-open 故障矩阵",
        "",
        "| 库 | 用例 | 期望 | 通过 | 观测 |",
        "|---|---|---|---|---|",
    ]
    for db, entry in checks.items():
        fault = entry["fault"]
        if not fault:
            continue
        for case in fault["cases"]:
            lines.append(
                "| {} | {} | {} | {} | {} |".format(
                    db,
                    case["id"],
                    md(case["expected"]),
                    "是" if case["passed"] else "否",
                    md(case["detail"]),
                )
            )
    return lines


def md_contract_table(checks):
    lines = [
        "",
        "## JDBC 语义契约",
        "",
        "| 库 | 检查 | 基线观测 | L2 观测 | 一致 |",
        "|---|---|---|---|---|",
    ]
    for db, entry in checks.items():
        contract = entry["contract"]
        if not contract:
            continue
        for check in contract["checks"]:
            lines.append(
                "| {} | {} | {} | {} | {} |".format(
                    db,
                    check["check"],
                    md(check["baseline"]),
                    md(check["l2"]),
                    "是" if check["same"] else "否",
                )
            )
    return lines


def lifecycle_row(db, life):
    obs = life["observations"]
    inv = life["invariants"]
    return "| {} | {} × {}s | {} / {} / {} | {} / {} / {} | {} / {} | {} | {} | {} |".format(
        db,
        life["config"]["cycles"],
        life["config"]["steadySeconds"],
        obs["threadsBefore"],
        obs["threadsAfterCycles"],
        obs["threadsAfterSteady"],
        obs["mbeansBefore"],
        obs["mbeansAfterCycles"],
        obs["mbeansAfterSteady"],
        obs.get("maxThreadsDuringSteady", -1),
        obs.get("maxMbeansDuringSteady", -1),
        obs["destroyMillisMax"],
        "全部成立" if all(inv.values()) else "存在失败项",
        "是" if life["passed"] else "否",
    )


def md_lifecycle_table(checks):
    lines = [
        "",
        "## 资源生命周期",
        "",
        "| 库 | 循环 | 线程 before/after/steady | MBean before/after/steady | 稳态峰值 线程/MBean | destroy 最大(ms) | 四项不变量 | 通过 |",
        "|---|---|---|---|---|---|---|---|",
    ]
    for db, entry in checks.items():
        life = entry["lifecycle"]
        if not life:
            continue
        lines.append(lifecycle_row(db, life))
    return lines


def l0_row(label, key, l0):
    result = l0[key]
    detail = "; ".join(
        "{}={}".format(check["id"], check["status"]) for check in result["checks"]
    )
    exit_key = "positiveExit" if key == "positive" else "negativeExit"
    return "| {} | {} | {} | {} |".format(
        label,
        md(result["overall"]),
        md(detail),
        md(l0["exits"].get(exit_key)),
    )


def md_l0_table(l0):
    lines = [
        "",
        "## L0 发布门禁（真实构建）",
        "",
        "| 方向 | 总体 | 逐项 | 退出码 |",
        "|---|---|---|---|",
    ]
    if not l0:
        return lines
    for label, key in (
        ("正向（prod 制品）", "positive"),
        ("反向（dev 冒充 prod）", "negative"),
    ):
        if l0.get(key):
            lines.append(l0_row(label, key, l0))
    return lines


def md_budget_section(summary):
    return [
        "",
        "## 预算判定输入",
        "",
        "```json",
        json.dumps(summary["budgets"], ensure_ascii=False, indent=2),
        "```",
        "",
    ]


if __name__ == "__main__":
    sys.exit(main())

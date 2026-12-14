#!/usr/bin/env python3
"""并发扫描复测（WSL2 / issue #55 / R03 / NFR-02）→ 验收汇总。

与 Phase C 原脚本（`docs/nfr/data/phase-c/2026-11-03/concurrency/analyze-concurrency.py`）的差别：

1. **多轮**：同一档位跑 ROUNDS 轮，用它算 **A/A 轮间极差**——
   这是判「分层增量是否大于噪声」的前提。单轮数据只能描述，不能判定。
2. baseline/l2 的吞吐比要**与同档位的轮间极差比较**，而不是与一个拍脑袋的百分比比较。

验收口径（`docs/nfr/nfr-budgets.yaml` 的 NFR-02 / R03）：
- L2 下每个并发档：0 失败、0 阻断、0 内部异常、每条 SQL 都被审计、池借出归零、退出码 0；
- 吞吐：给出 L2/baseline 比随并发的曲线，并把该比值与 A/A 噪声带并列呈现。

输出 `summary.json` 与 `summary.md`。
"""

import json
import os
import sys
from datetime import datetime, timezone

ROOT = os.path.dirname(os.path.abspath(__file__))
DBS = ("mysql", "postgresql")
MODES = ("baseline", "l2")
THREADS = (1, 8, 32, 64, 128)

# 与同批证据脚本共用 I/O 工具（见 docs/nfr/data/nfr_io.py）。
# 本目录是 docs/nfr/data/<this>，所以 nfr_io 在上一级。
sys.path.insert(0, os.path.abspath(os.path.join(ROOT, os.pardir)))
from nfr_io import read_json, read_text  # noqa: E402


def run_path(round_no, db, mode, threads):
    return os.path.join(ROOT, f"r{round_no}-{mode}-{db}-t{threads}.json")


def discover_rounds():
    """从磁盘发现实际跑了几轮，而不是写死——半途失败的批次不应被当成完整批次。"""
    rounds = set()
    for name in os.listdir(ROOT):
        if name.startswith("r") and "-" in name and name.endswith(".json.rc"):
            try:
                rounds.add(int(name[1:].split("-", 1)[0]))
            except ValueError:
                continue
    return sorted(rounds)


def load_runs(rounds):
    runs = []
    missing = []
    for round_no in rounds:
        for db in DBS:
            for mode in MODES:
                for threads in THREADS:
                    path = run_path(round_no, db, mode, threads)
                    if not os.path.isfile(path):
                        missing.append(os.path.basename(path))
                        continue
                    batch = read_json(path)
                    if batch.get("kind") != "l2-ab":
                        raise AssertionError(f"{path} 的 kind 不是 l2-ab")
                    rc_path = path + ".rc"
                    if not os.path.isfile(rc_path):
                        raise AssertionError(f"{path} 缺少退出码文件")
                    runs.append(
                        {
                            "round": round_no,
                            "db": db,
                            "mode": mode,
                            "threads": threads,
                            "batch": batch,
                            "rc": int(read_text(rc_path).strip()),
                        }
                    )
    if missing:
        raise AssertionError(f"缺少 {len(missing)} 份原始 JSON，首批: {missing[:5]}")
    return runs


def run_row(run):
    batch = run["batch"]
    result = batch["result"]
    audit = batch["audit"]
    pool = batch["pool"]
    return {
        "round": run["round"],
        "db": run["db"],
        "mode": run["mode"],
        "threads": run["threads"],
        "exitCode": run["rc"],
        "completed": result["completed"],
        "failed": result["failed"],
        "throughputOpsPerSec": round(result["throughputOpsPerSec"], 3),
        "p99Ms": round(result["p99Us"] / 1000.0, 3),
        "lateOps": result["lateOps"],
        "blockedDelta": audit["blockedDelta"],
        "internalErrorsDelta": audit["internalErrorsDelta"],
        "allEvaluated": audit["allEvaluated"],
        "poolActive": pool["active"],
        "poolWaiting": pool["waitingThreads"],
        "drained": pool["drained"],
    }


def drained(row):
    return row["poolActive"] == 0 and row["poolWaiting"] == 0 and row["drained"]


def acceptance_problems(row):
    """单组验收：返回不满足的判据名列表（空=通过）。"""
    problems = []
    if row["exitCode"] != 0:
        problems.append("exitCode")
    if row["failed"] != 0:
        problems.append("failed")
    if row["lateOps"] != 0:
        problems.append("lateOps")
    if not drained(row):
        problems.append("drained")
    if row["mode"] == "l2":
        # L2 独有的三条：不阻断、不内部异常、每条 SQL 都被审计
        if row["blockedDelta"] != 0:
            problems.append("blockedDelta")
        if row["internalErrorsDelta"] != 0:
            problems.append("internalErrorsDelta")
        if not row["allEvaluated"]:
            problems.append("allEvaluated")
    return problems


def ratio_and_noise(rows, db, threads, skip_first_round=False):
    """同档位的 L2/baseline 吞吐比 + A/A 轮间极差。

    为什么必须把两者并列：如果一个比值是 0.95，而同一配置下重复运行之间
    本身就有 ±10% 的波动，那 0.95 说明不了"审计拖慢了 5%"。
    """
    by_mode = {}
    for mode in MODES:
        values = [
            r["throughputOpsPerSec"]
            for r in rows
            if r["db"] == db
            and r["threads"] == threads
            and r["mode"] == mode
            and not (skip_first_round and r["round"] == 1)
        ]
        if not values:
            continue
        by_mode[mode] = {
            "values": values,
            "min": min(values),
            "max": max(values),
            "mean": sum(values) / len(values),
            # A/A 噪声带：同一配置重复跑之间的极差相对均值
            "spreadPct": round(
                (max(values) - min(values)) / (sum(values) / len(values)) * 100, 2
            ),
        }
    if "baseline" not in by_mode or "l2" not in by_mode:
        return None
    ratio = by_mode["l2"]["mean"] / by_mode["baseline"]["mean"]
    noise = max(by_mode["baseline"]["spreadPct"], by_mode["l2"]["spreadPct"])
    return {
        "threads": threads,
        "l2OverBaseline": round(ratio, 4),
        "aaNoisePct": noise,
        "baseline": by_mode["baseline"],
        "l2": by_mode["l2"],
        # 增量是否落在噪声带内
        "withinNoise": abs(1.0 - ratio) * 100 <= noise,
    }


def build_summary(rounds, runs, rows, failures):
    """组装汇总字典（拆出 main 以压低圈复杂度：main 只负责编排）。"""
    curves = {}
    steady = {}
    for db in DBS:
        curves[db] = []
        steady[db] = []
        for threads in THREADS:
            point = ratio_and_noise(rows, db, threads)
            if point is not None:
                curves[db].append(point)
            # 排除首轮：首轮含 JIT 预热与冷页缓存，纳入噪声带会人为放大它，
            # 让「落在噪声内」变得太容易成立。两套并列，由读者判断。
            warm = ratio_and_noise(rows, db, threads, skip_first_round=True)
            if warm is not None:
                steady[db].append(warm)

    env0 = runs[0]["batch"]["env"]
    return {
        "generatedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "issue": 55,
        "scope": "WSL2 Linux（非共享核的目标环境近似）",
        "rounds": rounds,
        "roundCount": len(rounds),
        "environment": {
            "commit": env0.get("commit"),
            "gitDirty": env0.get("gitDirty"),
            "os": env0.get("os"),
            "processors": env0.get("processors"),
            "jdk": env0.get("jdkVersion"),
            "druid": env0.get("druidVersion"),
            "dbVersions": sorted({r["batch"]["env"].get("dbVersion") for r in runs}),
        },
        "acceptance": {
            "total": len(rows),
            "passed": len(rows) - len(failures),
            "failed": len(failures),
            "failures": failures,
        },
        "throughputCurves": curves,
        "throughputCurvesExcludingFirstRound": steady,
        "conclusion": {
            "allAcceptancePassed": not failures,
            "anyRatioOutsideNoise": any(
                not point["withinNoise"] for db in DBS for point in curves[db]
            ),
        },
    }


def collect_failures(rows):
    """逐组验收，返回未通过的组（空=全过）。"""
    failures = []
    for row in rows:
        problems = acceptance_problems(row)
        if problems:
            failures.append(
                {
                    "db": row["db"],
                    "mode": row["mode"],
                    "threads": row["threads"],
                    "round": row["round"],
                    "problems": problems,
                }
            )
    return failures


def main():
    rounds = discover_rounds()
    if not rounds:
        raise SystemExit("没有找到任何轮次的原始 JSON")
    runs = load_runs(rounds)
    rows = [run_row(r) for r in runs]
    failures = collect_failures(rows)
    summary = build_summary(rounds, runs, rows, failures)

    out_json = os.path.join(ROOT, "summary.json")
    with open(out_json, "w", encoding="utf-8") as fh:
        json.dump(summary, fh, ensure_ascii=False, indent=2, sort_keys=True)
        fh.write("\n")

    write_markdown(summary)
    print(f"wrote {out_json}")
    print(
        f"acceptance: {summary['acceptance']['passed']}/{summary['acceptance']['total']} passed"
    )
    return 0 if not failures else 1


def write_markdown(summary):
    lines = []
    lines.append("# 并发扫描复测汇总（issue #55 / R03）\n")
    lines.append(
        f"> 生成于 {summary['generatedAt']}｜{summary['scope']}｜"
        f"轮次 {summary['roundCount']}\n"
    )
    env = summary["environment"]
    lines.append("## 环境\n")
    lines.append("| 项 | 值 |\n|---|---|")
    lines.append(f"| 提交 | `{env['commit']}`（gitDirty={env['gitDirty']}） |")
    lines.append(f"| OS | {env['os']} |")
    lines.append(f"| 核数 | {env['processors']} |")
    lines.append(f"| JDK / Druid | {env['jdk']} / {env['druid']} |")
    lines.append(f"| 数据库 | {', '.join(filter(None, env['dbVersions']))} |")
    lines.append("")

    acc = summary["acceptance"]
    lines.append("## 验收\n")
    lines.append(
        f"**{acc['passed']}/{acc['total']} 组通过**"
        + ("" if acc["failed"] == 0 else f"，{acc['failed']} 组失败")
    )
    lines.append("")
    if acc["failures"]:
        lines.append("| 库 | 模式 | 线程 | 轮 | 未满足 |")
        lines.append("|---|---|---|---|---|")
        for f in acc["failures"]:
            lines.append(
                f"| {f['db']} | {f['mode']} | {f['threads']} | {f['round']} "
                f"| {', '.join(f['problems'])} |"
            )
        lines.append("")

    lines.append("## L2/baseline 吞吐比 vs A/A 噪声带\n")
    lines.append(
        "> `withinNoise=true` 表示该比值落在**同一配置重复运行**的波动范围内，"
    )
    lines.append("> 即「看不出审计的系统性影响」——这比拿一个固定百分比当阈值更诚实。\n")
    lines.append("| 库 | 线程 | L2/baseline | A/A 噪声带 | 落在噪声内 |")
    lines.append("|---|---|---|---|---|")
    for db in DBS:
        for point in summary["throughputCurves"][db]:
            lines.append(
                f"| {db} | {point['threads']} | {point['l2OverBaseline']} "
                f"| ±{point['aaNoisePct']}% | {'✅' if point['withinNoise'] else '❌'} |"
            )
    lines.append("")

    with open(os.path.join(ROOT, "summary.md"), "w", encoding="utf-8") as fh:
        fh.write("\n".join(lines) + "\n")


if __name__ == "__main__":
    sys.exit(main())

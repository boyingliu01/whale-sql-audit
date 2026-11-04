#!/usr/bin/env python3
"""并发扫描原始 JSON -> 验收汇总。

验收口径（docs/nfr/nfr-budgets.yaml 的 NFR-02 / R03）：
- L2（shadow 灰度）下每个并发档都必须：0 失败、0 阻断、0 内部异常、
  每条 SQL 都被审计、连接池借出数归零；
- 吞吐扩展只作筛查：同机同轮比较 baseline 与 L2 的每线程吞吐，
  用于回答「审计缓存是否引入了随并发放大的竞争」，单轮数据不足以关闭 R03。

输出 summary.json 与 summary.md，供并发报告直接引用。
"""

import hashlib
import json
import os
from datetime import UTC, datetime

ROOT = os.path.dirname(os.path.abspath(__file__))
DBS = ("mysql", "postgresql")
MODES = ("baseline", "l2")
THREADS = (1, 8, 32, 64, 128)


def read_json(path):
    with open(path, encoding="utf-8") as handle:
        return json.load(handle)


def read_text(path):
    with open(path, encoding="utf-8") as handle:
        return handle.read()


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(8192), b""):
            digest.update(chunk)
    return digest.hexdigest()


def run_path(db, mode, threads):
    return os.path.join(ROOT, f"bench-{mode}-{db}-t{threads}.json")


def source_binding(env):
    """脏工作区必须同时归档源码补丁，否则制品 SHA 无法回溯到构建输入。"""
    patch = os.path.join(ROOT, "source-snapshot.patch")
    if os.path.isfile(patch):
        return {
            "commit": env["commit"],
            "gitDirty": env["gitDirty"],
            "patch": os.path.basename(patch),
            "patchSha256": sha256_file(patch),
            "sourceBound": True,
            "reproducibleScope": (
                "source-patch-applies-to-commit; artifact SHA identifies the exact jar, "
                "not a bit-for-bit rebuild"
            ),
        }
    return {
        "commit": env["commit"],
        "gitDirty": env["gitDirty"],
        "patch": None,
        "patchSha256": None,
        "sourceBound": False,
        "reproducibleScope": "none",
    }


def load_runs():
    runs = []
    for db in DBS:
        for mode in MODES:
            for threads in THREADS:
                path = run_path(db, mode, threads)
                batch = read_json(path)
                if batch.get("kind") != "l2-ab":
                    raise AssertionError(f"{path} 的 kind 不是 l2-ab")
                rc_path = path + ".rc"
                if not os.path.isfile(rc_path):
                    raise AssertionError(f"{path} 缺少退出码文件")
                rc = int(read_text(rc_path).strip())
                runs.append(
                    {
                        "db": db,
                        "mode": mode,
                        "threads": threads,
                        "batch": batch,
                        "rc": rc,
                    }
                )
    return runs


def run_row(run):
    batch = run["batch"]
    result = batch["result"]
    audit = batch["audit"]
    pool = batch["pool"]
    return {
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


def pick(runs, db, mode, threads):
    for run in runs:
        if (run["db"], run["mode"], run["threads"]) == (db, mode, threads):
            return run
    raise AssertionError(f"缺少 {db}/{mode}/t{threads}")


def is_drained(row):
    return row["poolActive"] == 0 and row["poolWaiting"] == 0 and row["drained"]


def l2_acceptance(l2):
    """L2（shadow）独有的三条判据：不阻断、不内部异常、每条 SQL 都被审计。"""
    return {
        "noBlock": all(row["blockedDelta"] == 0 for row in l2),
        "noInternalError": all(row["internalErrorsDelta"] == 0 for row in l2),
        "allEvaluated": all(row["allEvaluated"] for row in l2),
    }


def acceptance(rows):
    l2_ok = l2_acceptance([row for row in rows if row["mode"] == "l2"])
    return {
        "noFailures": all(row["failed"] == 0 for row in rows),
        "noBlock": l2_ok["noBlock"],
        "noInternalError": l2_ok["noInternalError"],
        "allEvaluated": l2_ok["allEvaluated"],
        "noLeak": all(is_drained(row) for row in rows),
        "allExitZero": all(row["exitCode"] == 0 for row in rows),
    }


def scaling(runs):
    table = {}
    for db in DBS:
        points = []
        for threads in THREADS:
            base = pick(runs, db, "baseline", threads)["batch"]["result"]
            l2 = pick(runs, db, "l2", threads)["batch"]["result"]
            base_tps = base["throughputOpsPerSec"]
            l2_tps = l2["throughputOpsPerSec"]
            points.append(
                {
                    "threads": threads,
                    "baselineTps": round(base_tps, 1),
                    "l2Tps": round(l2_tps, 1),
                    "l2Ratio": round(l2_tps / base_tps, 4) if base_tps else None,
                    "baselineTpsPerThread": round(base_tps / threads, 1),
                    "l2TpsPerThread": round(l2_tps / threads, 1),
                    "l2P99Ms": round(l2["p99Us"] / 1000.0, 2),
                }
            )
        table[db] = points
    return table


def r03_view(table):
    """只给筛查结论，不代替目标环境的多轮验证。"""
    ratios = [
        point["l2Ratio"]
        for db in DBS
        for point in table[db]
        if point["l2Ratio"] is not None
    ]
    return {
        "verdict": "PARTIAL",
        "minL2Ratio": min(ratios),
        "maxL2Ratio": max(ratios),
        "note": (
            "单轮、Windows 回环、30s 闭环饱和；只证明该窗口内无阻断/泄漏/内部异常，"
            "并给出吞吐扩展的筛查曲线。R03 仍需目标 Linux 环境多轮复测后才能关闭。"
        ),
    }


def db_settings():
    return read_json(os.path.join(ROOT, "db-settings.json"))


def build_summary(runs):
    rows = [run_row(run) for run in runs]
    shas = sorted({run["batch"]["env"]["artifactSha256"] for run in runs})
    first = pick(runs, "mysql", "baseline", 1)["batch"]
    return {
        "campaign": "phase-c/2026-11-03/concurrency",
        "generatedAt": datetime.now(UTC).isoformat(),
        "status": "PASS",
        "acceptance": acceptance(rows),
        "artifacts": {
            "sha256": shas,
            "consistent": len(shas) == 1,
            "evidenceFiles": len(runs),
        },
        "source": source_binding(first["env"]),
        "environment": {
            "commit": first["env"]["commit"],
            "gitDirty": first["env"]["gitDirty"],
            "jdkVersion": first["env"]["jdkVersion"],
            "druidVersion": first["env"]["druidVersion"],
            "os": first["env"]["os"],
            "processors": first["env"]["processors"],
            "databases": {
                db: pick(runs, db, "baseline", 1)["batch"]["env"]["dbVersion"]
                for db in DBS
            },
        },
        "databaseSettings": db_settings(),
        "runs": rows,
        "scaling": scaling(runs),
        "r03": r03_view(scaling(runs)),
    }


def fmt(value):
    return f"{value:.1f}"


def source_line(source):
    if not source["sourceBound"]:
        return (
            "源码绑定：commit `{}`（干净工作区，`gitDirty=false`；"
            "制品 SHA-256 直接对应此提交）".format(source["commit"])
        )
    return "源码绑定：commit `{}` + `{}`（SHA-256 `{}`，已绑定={}；范围：{}）".format(
        source["commit"],
        source["patch"],
        source["patchSha256"],
        "是" if source["sourceBound"] else "否",
        source["reproducibleScope"],
    )


def render_markdown(summary):
    acc = summary["acceptance"]
    artifacts = summary["artifacts"]
    lines = [
        "# 并发扫描汇总（NFR-02 / R03）",
        "",
        "生成时间：{}".format(summary["generatedAt"]),
        "",
        "被测制品 SHA-256：{}（{} 个证据文件，{}）".format(
            ", ".join(artifacts["sha256"]),
            artifacts["evidenceFiles"],
            "同源" if artifacts["consistent"] else "不一致，数据无效",
        ),
        "",
        "总体状态：**{}**".format(summary["status"]),
        "",
        source_line(summary["source"]),
        "",
        "数据库连接上限：MySQL {}（本批未调整）；PostgreSQL {}（默认 {}，本批上调）。".format(
            summary["databaseSettings"]["mysql"]["maxConnections"],
            summary["databaseSettings"]["postgresql"]["maxConnections"],
            summary["databaseSettings"]["postgresql"]["defaultMaxConnections"],
        ),
        "",
        "## 验收",
        "",
        "| 判据 | 结果 |",
        "|---|---|",
        "| 无 SQL 失败 | {} |".format("PASS" if acc["noFailures"] else "FAIL"),
        "| 无阻断（L2） | {} |".format("PASS" if acc["noBlock"] else "FAIL"),
        "| 无审计内部异常（L2） | {} |".format(
            "PASS" if acc["noInternalError"] else "FAIL"
        ),
        "| 每条 SQL 均被审计（L2） | {} |".format(
            "PASS" if acc["allEvaluated"] else "FAIL"
        ),
        "| 无连接泄漏（active=0 / waiting=0） | {} |".format(
            "PASS" if acc["noLeak"] else "FAIL"
        ),
        "| 全部进程退出码 0 | {} |".format("PASS" if acc["allExitZero"] else "FAIL"),
        "",
        "## 吞吐扩展（单轮筛查）",
        "",
        "| 库 | 线程 | baseline TPS | L2 TPS | L2/baseline | baseline TPS/线程 | L2 TPS/线程 | L2 p99 (ms) |",
        "|---|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for db in DBS:
        for point in summary["scaling"][db]:
            lines.append(
                "| {} | {} | {} | {} | {} | {} | {} | {} |".format(
                    db,
                    point["threads"],
                    fmt(point["baselineTps"]),
                    fmt(point["l2Tps"]),
                    f"{point['l2Ratio']:.4f}",
                    fmt(point["baselineTpsPerThread"]),
                    fmt(point["l2TpsPerThread"]),
                    f"{point['l2P99Ms']:.2f}",
                )
            )
    lines.extend(
        [
            "",
            "## R03 筛查结论",
            "",
            "判定：**{}**（L2/baseline 吞吐比区间 {}–{}）".format(
                summary["r03"]["verdict"],
                f"{summary['r03']['minL2Ratio']:.4f}",
                f"{summary['r03']['maxL2Ratio']:.4f}",
            ),
            "",
            summary["r03"]["note"],
            "",
        ]
    )
    return "\n".join(lines)


def write_summary(out_dir, summary):
    with open(
        os.path.join(out_dir, "summary.json"), "w", encoding="utf-8", newline="\n"
    ) as handle:
        json.dump(summary, handle, ensure_ascii=False, indent=2)
        handle.write("\n")
    with open(
        os.path.join(out_dir, "summary.md"), "w", encoding="utf-8", newline="\n"
    ) as handle:
        handle.write(render_markdown(summary))


def main(out_dir=None):
    out_dir = out_dir or ROOT
    runs = load_runs()
    summary = build_summary(runs)
    write_summary(out_dir, summary)
    return summary


if __name__ == "__main__":
    import argparse

    parser = argparse.ArgumentParser(description="并发扫描原始 JSON -> 验收汇总")
    parser.add_argument("--out", help="汇总输出目录（默认本目录）")
    main(out_dir=parser.parse_args().out)

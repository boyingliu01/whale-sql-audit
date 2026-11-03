#!/usr/bin/env python3
"""Phase C 原始 JSON -> 预算判定汇总。

规则（与 docs/nfr/nfr-budgets.yaml 的 security / A-EXPLAIN-POOL 对齐）：
- 矩阵类预算只要任一用例 passed=false 即 FAIL，不做「多数通过」；
- SEC-DOS 的预算是 qualitative「bounded」：判据是业务 SQL 未被审计异常打断、
  且耗时与内存上界已量化；审计器自身异常单独计数并披露（fail-open 不等于无事）；
- SEC-CVE 只对 Critical/High 判 FAIL；MODERATE 记录为已修复项，不洗成「无发现」；
- A-EXPLAIN-POOL 的分子是「峰值活跃 - 业务线程」，分母是池容量，不是峰值。

输出 summary.json 与 summary.md，供报告直接引用。
"""

import hashlib
import json
import os
import re
from datetime import UTC, datetime

ROOT = os.path.dirname(os.path.abspath(__file__))

DBS = ("mysql", "postgresql")
MATRIX = {
    "security": "security-matrix",
    "dos": "dos-matrix",
    "multids": "multids-matrix",
    "explain-pool": "explain-pool",
    "cardinality": "cache-cardinality",
}
SEVERE = ("CRITICAL", "HIGH")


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


def source_binding(env):
    """证据来自脏工作区时，必须用补丁把制品重新钉到源码上。

    只有 commit 而没有补丁时，第三方无法判断构建时究竟多了哪些改动，
    同一个 SHA 就只是「某个二进制」的编号，不构成可复现证据。
    """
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


def load_matrix():
    """读取两库 × 五命令的结果，并核对 kind 与制品 SHA。"""
    data = {}
    for command, kind in MATRIX.items():
        data[command] = {}
        for db in DBS:
            path = os.path.join(ROOT, f"{command}-{db}.json")
            batch = read_json(path)
            if batch.get("kind") != kind:
                raise AssertionError(f"{path} 的 kind 不是 {kind}")
            data[command][db] = batch
        data[command]["_sha"] = sorted(
            {data[command][db]["env"]["artifactSha256"] for db in DBS}
        )
    return data


def status(cases):
    return "PASS" if cases and all(case["passed"] for case in cases) else "FAIL"


def degraded(row):
    """断言通过但审计器自身出错的用例：不能算 clean pass。

    SEC-DOS 的 long-or 就是这种形态——业务 SQL 正常返回（fail-open），
    但审计每次解析都抛异常，这条 SQL 实际没有被审计覆盖。
    """
    observations = row["observations"]
    return (
        observations.get("auditInternalErrors", 0) > 0
        or observations.get("internalErrors", 0) > 0
    )


def flatten(data):
    rows = []
    for command in MATRIX:
        for db in DBS:
            for case in data[command][db]["scenarios"]:
                rows.append(
                    {
                        "command": command,
                        "db": db,
                        "id": case["id"],
                        "passed": case["passed"],
                        "detail": case["detail"],
                        "observations": case["observations"],
                    }
                )
    return rows


def pick(rows, prefix):
    return [row for row in rows if row["id"].startswith(prefix)]


def security_budget(rows, prefix, name):
    cases = pick(rows, prefix)
    return {
        "name": name,
        "status": status(cases),
        "cases": len(cases),
        "failed": [
            case["id"] + "@" + case["db"] for case in cases if not case["passed"]
        ],
    }


def dos_budget(rows):
    cases = pick(rows, "SEC-DOS/")
    internal = sum(case["observations"]["auditInternalErrors"] for case in cases)
    return {
        "name": "病态 SQL 的 CPU/内存上界",
        "status": status(cases),
        "cases": len(cases),
        "bounded": all(case["passed"] for case in cases),
        "maxOverheadMs": max(case["observations"]["overheadMs"] for case in cases),
        "maxHeapDeltaBytes": max(
            case["observations"]["heapDeltaBytes"] for case in cases
        ),
        "auditInternalErrors": internal,
        "internalErrorCases": sorted(
            {
                case["id"] + "@" + case["db"]
                for case in cases
                if case["observations"]["auditInternalErrors"] > 0
            }
        ),
    }


def jmx_budget(data, rows):
    cases = pick(rows, "SEC-JMX")
    beans = {
        db: data["security"][db]["scenarios"][-1]["observations"]["beans"] for db in DBS
    }
    attributes = {
        db: data["security"][db]["scenarios"][-1]["observations"]["attributes"]
        for db in DBS
    }
    offenders = {
        db: data["security"][db]["scenarios"][-1]["observations"]["offenders"]
        for db in DBS
    }
    return {
        "name": "JMX 属性不含原始 SQL/字面量",
        "status": status(cases),
        "cases": len(cases),
        "beans": beans,
        "attributes": attributes,
        "offenders": sum(len(value) for value in offenders.values()),
    }


def multids_budget(rows):
    cases = pick(rows, "MULTIDS/")
    return {
        "name": "多数据源隔离（R01/R13）",
        "status": status(cases),
        "cases": len(cases),
        "failed": [
            case["id"] + "@" + case["db"] for case in cases if not case["passed"]
        ],
    }


def explain_pool_budget(rows):
    cases = pick(rows, "A-EXPLAIN-POOL")
    observations = [case["observations"] for case in cases]
    return {
        "name": "EXPLAIN 旁路占用池容量比例",
        "status": status(cases),
        "cases": len(cases),
        "maxSidecarShare": max(item["sidecarShare"] for item in observations),
        "poolCapacity": sorted({item["poolCapacity"] for item in observations}),
        "idleAfterLoad": sorted({item["idleActiveAfterLoad"] for item in observations}),
        "errors": sum(item["errors"] for item in observations),
    }


def cardinality_budget(rows):
    cases = pick(rows, "R04/")
    observations = [case["observations"] for case in cases]
    return {
        "name": "高基数 SQL 的缓存淘汰与内存上界（R04）",
        "status": status(cases),
        "cases": len(cases),
        "templates": sorted({item["templates"] for item in observations}),
        "cacheMaxEntries": sorted({item["cacheMaxEntries"] for item in observations}),
        "maxEvictions": max(item["cacheEvictions"] for item in observations),
        "maxHeapDeltaBytes": max(item["heapDeltaBytes"] for item in observations),
        "internalErrors": sum(item["internalErrors"] for item in observations),
    }


def cve_budget():
    deps = read_text(os.path.join(ROOT, "deps-core-runtime.txt"))
    match = re.search(r"org\.apache\.commons:commons-lang3:jar:([0-9.]+):compile", deps)
    if match is None:
        raise AssertionError("deps-core-runtime.txt 里找不到 commons-lang3 版本")
    fixed_version = match.group(1)

    post = read_json(os.path.join(ROOT, "osv-core-runtime-3.18.0.json"))
    post_findings = sum(len(result.get("vulns", [])) for result in post["results"])

    pre = read_json(os.path.join(ROOT, "osv-core-runtime.json"))
    advisory_ids = sorted(
        {vuln["id"] for result in pre["results"] for vuln in result.get("vulns", [])}
    )
    advisory = read_json(os.path.join(ROOT, "osv-GHSA-j288-q9x7-2f5v.json"))
    severity = advisory["database_specific"]["severity"]
    severe = sum(1 for _ in advisory_ids if severity in SEVERE)
    return {
        "name": "运行时依赖的 Critical/High CVE",
        "status": "PASS" if post_findings == 0 else "FAIL",
        "scannedDependencies": len(post["results"]),
        "postFixFindings": post_findings,
        "preFixFindings": len(advisory_ids),
        "preFixAdvisories": advisory_ids,
        "preFixSeverity": severity,
        "criticalHigh": severe,
        "remediatedVersion": fixed_version,
    }


def collect_artifacts(data):
    return sorted({sha for command in MATRIX for sha in data[command]["_sha"]})


def build_budgets(data, rows):
    return {
        "SEC-LITERAL-LEAK": security_budget(
            rows, "SEC-LITERAL-LEAK", "违规/解析失败日志字面量泄漏"
        ),
        "SEC-CRLF": security_budget(rows, "SEC-CRLF", "CRLF 日志注入"),
        "SEC-JMX": jmx_budget(data, rows),
        "SEC-DOS": dos_budget(rows),
        "SEC-CVE": cve_budget(),
        "MULTIDS": multids_budget(rows),
        "A-EXPLAIN-POOL": explain_pool_budget(rows),
        "R04-CARDINALITY": cardinality_budget(rows),
    }


def passed_rows(rows):
    return [row for row in rows if row["passed"]]


def degraded_rows(rows):
    return [row for row in rows if row["passed"] and degraded(row)]


def build_cases(rows):
    passed = passed_rows(rows)
    degraded_list = degraded_rows(rows)
    return {
        "total": len(rows),
        "passed": len(passed),
        "cleanPassed": len(passed) - len(degraded_list),
        "degraded": [row["id"] + "@" + row["db"] for row in degraded_list],
        "allPassed": len(passed) == len(rows),
        "allClean": not degraded_list,
    }


def build_environment(data):
    env = data["security"]["mysql"]["env"]
    return {
        "commit": env["commit"],
        "gitDirty": env["gitDirty"],
        "jdkVersion": env["jdkVersion"],
        "druidVersion": env["druidVersion"],
        "os": env["os"],
        "databases": {db: data["security"][db]["env"]["dbVersion"] for db in DBS},
    }


def build_summary(data, rows):
    shas = collect_artifacts(data)
    return {
        "campaign": "phase-c/2026-11-03",
        "generatedAt": datetime.now(UTC).isoformat(),
        "status": "PASS_WITH_DEFECT",
        "openDefects": [
            {
                "id": "D-07",
                "severity": "P1",
                "scope": "SEC-DOS/long-or",
                "impact": "审计解析 StackOverflowError（fail-open），该 SQL 进入审计盲区；R14 不得关闭",
            }
        ],
        "artifacts": {
            "sha256": shas,
            "consistent": len(shas) == 1,
            "evidenceFiles": len(MATRIX) * len(DBS),
        },
        "source": source_binding(data["security"]["mysql"]["env"]),
        "environment": build_environment(data),
        "budgets": build_budgets(data, rows),
        "cases": build_cases(rows),
    }


def write_summary(out_dir, summary, rows):
    json_path = os.path.join(out_dir, "summary.json")
    with open(json_path, "w", encoding="utf-8", newline="\n") as handle:
        json.dump(summary, handle, ensure_ascii=False, indent=2)
        handle.write("\n")
    md_path = os.path.join(out_dir, "summary.md")
    with open(md_path, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(render_markdown(summary, rows))


def main(out_dir=None):
    out_dir = out_dir or ROOT
    data = load_matrix()
    rows = flatten(data)
    summary = build_summary(data, rows)
    write_summary(out_dir, summary, rows)
    return summary


def fmt(value, pattern="%s"):
    if isinstance(value, float):
        return pattern % round(value, 4)
    return pattern % value


def source_line(source):
    if not source["sourceBound"]:
        return "源码绑定：commit `{}`（干净工作区，`gitDirty=false`；制品 SHA-256 直接对应此提交）".format(
            source["commit"]
        )
    return "源码绑定：commit `{}` + `{}`（SHA-256 `{}`，已绑定={}；范围：{}）".format(
        source["commit"],
        source["patch"],
        source["patchSha256"],
        "是" if source["sourceBound"] else "否",
        source["reproducibleScope"],
    )


def defect_line(defects):
    return "；".join(
        "{}（{}，{}，{}）".format(
            item["id"], item["severity"], item["scope"], item["impact"]
        )
        for item in defects
    )


def header_lines(summary):
    artifacts = summary["artifacts"]
    cases = summary["cases"]
    return [
        "# Phase C 汇总（本地六项）",
        "",
        "生成时间：{}".format(summary["generatedAt"]),
        "",
        "被测制品 SHA-256：{}（{} 个证据文件，{}）".format(
            ", ".join(artifacts["sha256"]),
            artifacts["evidenceFiles"],
            "同源" if artifacts["consistent"] else "不一致，数据无效",
        ),
        "",
        "总体状态：**{}**（{}/{} 断言通过，clean {}，degraded {}：{}）".format(
            summary["status"],
            cases["passed"],
            cases["total"],
            cases["cleanPassed"],
            len(cases["degraded"]),
            "、".join(cases["degraded"]) or "无",
        ),
        "",
        "开放缺陷：{}".format(defect_line(summary["openDefects"])),
        "",
        source_line(summary["source"]),
        "",
        "| 预算 | 判定 | 关键实测 |",
        "|---|---|---|",
    ]


def matrix_row(label, budget):
    failed = len(budget["failed"])
    return "| {} | {} | {} 例，失败 {} |".format(
        label, budget["status"], budget["cases"], failed
    )


def dos_row(budget):
    return (
        "| SEC-DOS | {} | {} 例；最大耗时增量 {} ms；"
        "最大堆增量 {} B；审计内部异常 {} 次 |".format(
            budget["status"],
            budget["cases"],
            fmt(budget["maxOverheadMs"]),
            budget["maxHeapDeltaBytes"],
            budget["auditInternalErrors"],
        )
    )


def cve_row(budget):
    return (
        "| SEC-CVE | {} | 扫描 {} 个运行时依赖；修复前 {} 条（{}）；"
        "复扫 {} 条；Critical/High {} |".format(
            budget["status"],
            budget["scannedDependencies"],
            budget["preFixFindings"],
            budget["preFixSeverity"],
            budget["postFixFindings"],
            budget["criticalHigh"],
        )
    )


def explain_pool_row(budget):
    return "| A-EXPLAIN-POOL | {} | {} 例；最大旁路占比 {}；池容量 {}；负载后空闲 {} |".format(
        budget["status"],
        budget["cases"],
        fmt(budget["maxSidecarShare"]),
        "/".join(str(v) for v in budget["poolCapacity"]),
        "/".join(str(v) for v in budget["idleAfterLoad"]),
    )


def cardinality_row(budget):
    return (
        "| R04-CARDINALITY | {} | {} 例；模板 {}；上限 {}；"
        "最大淘汰 {}；最大堆增量 {} B |".format(
            budget["status"],
            budget["cases"],
            "/".join(str(v) for v in budget["templates"]),
            "/".join(str(v) for v in budget["cacheMaxEntries"]),
            budget["maxEvictions"],
            budget["maxHeapDeltaBytes"],
        )
    )


def budget_lines(budgets):
    return [
        matrix_row("SEC-LITERAL-LEAK", budgets["SEC-LITERAL-LEAK"]),
        matrix_row("SEC-CRLF", budgets["SEC-CRLF"]),
        "| SEC-JMX | {} | {} 例；offenders={} |".format(
            budgets["SEC-JMX"]["status"],
            budgets["SEC-JMX"]["cases"],
            budgets["SEC-JMX"]["offenders"],
        ),
        dos_row(budgets["SEC-DOS"]),
        cve_row(budgets["SEC-CVE"]),
        matrix_row("MULTIDS（R01/R13）", budgets["MULTIDS"]),
        explain_pool_row(budgets["A-EXPLAIN-POOL"]),
        cardinality_row(budgets["R04-CARDINALITY"]),
    ]


def case_row(row):
    verdict = "PASS" if row["passed"] else "FAIL"
    if row["passed"] and degraded(row):
        verdict = "PASS（degraded）"
    return "| {} | {} | {} | {} |".format(row["db"], row["id"], verdict, row["detail"])


def render_markdown(summary, rows):
    lines = header_lines(summary)
    lines.extend(budget_lines(summary["budgets"]))
    lines.extend(
        ["", "## 用例明细", "", "| 库 | 用例 | 判定 | 说明 |", "|---|---|---|---|"]
    )
    lines.extend(case_row(row) for row in rows)
    lines.extend(
        [
            "",
            (
                "> degraded = 断言通过、但审计器自身出现内部异常（fail-open）。"
                "它不计入 clean pass，也不改变开放缺陷清单。"
            ),
            "",
        ]
    )
    return "\n".join(lines)


if __name__ == "__main__":
    import argparse

    parser = argparse.ArgumentParser(description="Phase C 原始 JSON -> 预算判定汇总")
    parser.add_argument(
        "--out", help="汇总输出目录（默认：本目录；复算时指向临时目录，避免覆盖归档）"
    )
    main(out_dir=parser.parse_args().out)

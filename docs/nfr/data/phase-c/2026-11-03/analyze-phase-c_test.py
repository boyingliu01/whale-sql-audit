#!/usr/bin/env python3
"""归档证据的可复现性测试：summary.json / summary.md 必须能由同目录原始数据重算。

Phase C 报告引用这两份汇总；这份测试把「报告里的数字」与原始 JSON 绑在一起。
另外守住三条容易被『整理』掉的负向事实：
- 病态 SQL 用例确实发生了审计器内部异常（fail-open 不等于无事）；
- CVE 修复前确实有 1 条 MODERATE（不能洗成「从未发现」）；
- EXPLAIN 旁路占用的分母是池容量，且负载停止后会回到 0。
"""

import hashlib
import importlib.util
import json
import os

HERE = os.path.dirname(os.path.abspath(__file__))


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(8192), b""):
            digest.update(chunk)
    return digest.hexdigest()


def load_analyzer():
    spec = importlib.util.spec_from_file_location(
        "analyze_phase_c", os.path.join(HERE, "analyze-phase-c.py")
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def read_json(path):
    with open(path, encoding="utf-8") as handle:
        return json.load(handle)


def read_text(path):
    with open(path, encoding="utf-8") as handle:
        return handle.read()


def test_summary_json_is_reproducible_from_raw_data(tmp_path):
    analyzer = load_analyzer()
    analyzer.main(out_dir=str(tmp_path))

    regenerated = read_json(os.path.join(tmp_path, "summary.json"))
    archived = read_json(os.path.join(HERE, "summary.json"))
    # 生成时刻每次运行都不同，不属于证据内容
    regenerated.pop("generatedAt")
    archived.pop("generatedAt")

    assert regenerated == archived


def test_summary_md_is_reproducible_from_raw_data(tmp_path):
    analyzer = load_analyzer()
    analyzer.main(out_dir=str(tmp_path))

    regenerated = [
        line
        for line in read_text(os.path.join(tmp_path, "summary.md")).splitlines()
        if not line.startswith("生成时间：")
    ]
    archived = [
        line
        for line in read_text(os.path.join(HERE, "summary.md")).splitlines()
        if not line.startswith("生成时间：")
    ]

    assert regenerated == archived
    # 干净工作区没有补丁；源码行不能把缺失的 patch 渲染成字面量 None。
    assert all("None" not in line for line in regenerated)


def test_all_evidence_files_came_from_one_artifact():
    archived = read_json(os.path.join(HERE, "summary.json"))

    assert archived["artifacts"]["consistent"] is True
    assert len(archived["artifacts"]["sha256"]) == 1
    assert archived["artifacts"]["evidenceFiles"] == 10


def test_every_budget_is_pass_and_expected_set_is_covered():
    archived = read_json(os.path.join(HERE, "summary.json"))

    assert sorted(archived["budgets"]) == [
        "A-EXPLAIN-POOL",
        "MULTIDS",
        "R04-CARDINALITY",
        "SEC-CRLF",
        "SEC-CVE",
        "SEC-DOS",
        "SEC-JMX",
        "SEC-LITERAL-LEAK",
    ]
    assert {item["status"] for item in archived["budgets"].values()} == {"PASS"}


def test_dos_fail_open_is_recorded_not_hidden():
    archived = read_json(os.path.join(HERE, "summary.json"))
    dos = archived["budgets"]["SEC-DOS"]

    assert dos["bounded"] is True
    assert dos["auditInternalErrors"] > 0
    assert dos["internalErrorCases"] == [
        "SEC-DOS/long-or@mysql",
        "SEC-DOS/long-or@postgresql",
    ]


def test_degraded_cases_are_not_clean_passes():
    archived = read_json(os.path.join(HERE, "summary.json"))

    assert archived["status"] == "PASS_WITH_DEFECT"
    assert [defect["id"] for defect in archived["openDefects"]] == ["D-07"]
    assert archived["cases"]["allPassed"] is True
    assert archived["cases"]["allClean"] is False
    assert archived["cases"]["cleanPassed"] == 30
    assert archived["cases"]["degraded"] == [
        "SEC-DOS/long-or@mysql",
        "SEC-DOS/long-or@postgresql",
    ]


def test_clean_artifact_needs_no_source_patch():
    archived = read_json(os.path.join(HERE, "summary.json"))
    source = archived["source"]

    assert source["gitDirty"] is False
    assert source["sourceBound"] is False
    assert source["patch"] is None
    assert source["patchSha256"] is None
    assert source["reproducibleScope"] == "none"
    assert not os.path.exists(os.path.join(HERE, "source-snapshot.patch"))


def test_cve_remediation_keeps_the_pre_fix_finding():
    archived = read_json(os.path.join(HERE, "summary.json"))
    cve = archived["budgets"]["SEC-CVE"]

    assert cve["preFixFindings"] == 1
    assert cve["preFixSeverity"] == "MODERATE"
    assert cve["postFixFindings"] == 0
    assert cve["criticalHigh"] == 0


def test_explain_pool_uses_pool_capacity_and_drains_to_zero():
    archived = read_json(os.path.join(HERE, "summary.json"))
    pool = archived["budgets"]["A-EXPLAIN-POOL"]

    assert max(pool["poolCapacity"]) > 0
    assert pool["maxSidecarShare"] <= 0.10
    assert pool["idleAfterLoad"] == [0]

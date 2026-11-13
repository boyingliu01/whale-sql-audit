#!/usr/bin/env python3
"""并发证据的可复现性测试：summary 必须能由 20 份原始 JSON 重算。

同时守住三条不允许被「整理」掉的负向/边界事实：
- 128 线程让连接池需要 132 条连接，PostgreSQL 因此在本批从默认 100 上调到 300；
- 证据来自脏工作区，必须带源码补丁才能把制品 SHA 回溯到构建输入；
- R03 只是本地单轮筛查，不能写成已关闭。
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
        "analyze_concurrency", os.path.join(HERE, "analyze-concurrency.py")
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
    assert all("None" not in line for line in regenerated)


def test_all_twenty_runs_came_from_one_artifact():
    archived = read_json(os.path.join(HERE, "summary.json"))

    assert archived["artifacts"]["consistent"] is True
    assert len(archived["artifacts"]["sha256"]) == 1
    assert archived["artifacts"]["evidenceFiles"] == 20
    assert len(archived["runs"]) == 20
    assert sorted(
        {(r["db"], r["mode"], r["threads"]) for r in archived["runs"]}
    ) == sorted(
        (db, mode, threads)
        for db in ("mysql", "postgresql")
        for mode in ("baseline", "l2")
        for threads in (1, 8, 32, 64, 128)
    )


def test_concurrency_acceptance_is_not_a_majority_vote():
    archived = read_json(os.path.join(HERE, "summary.json"))

    assert archived["status"] == "PASS"
    assert all(archived["acceptance"].values())
    l2 = [row for row in archived["runs"] if row["mode"] == "l2"]
    assert len(l2) == 10
    for row in l2:
        assert row["failed"] == 0
        assert row["blockedDelta"] == 0
        assert row["internalErrorsDelta"] == 0
        assert row["allEvaluated"] is True
        assert row["poolActive"] == 0
        assert row["poolWaiting"] == 0
        assert row["drained"] is True


def test_postgres_connection_limit_change_is_disclosed():
    archived = read_json(os.path.join(HERE, "summary.json"))
    pg = archived["databaseSettings"]["postgresql"]

    assert pg["defaultMaxConnections"] == 100
    assert pg["maxConnections"] == 300
    assert pg["changedForCampaign"] is True
    assert archived["databaseSettings"]["mysql"]["maxConnections"] == 151
    assert archived["databaseSettings"]["mysql"]["changedForCampaign"] is False


def test_r03_stays_partial_after_single_round_screening():
    archived = read_json(os.path.join(HERE, "summary.json"))

    assert archived["r03"]["verdict"] == "PARTIAL"
    assert archived["r03"]["minL2Ratio"] > 0
    assert "仍需目标 Linux 环境多轮复测" in archived["r03"]["note"]


def test_dirty_worktree_evidence_is_bound_by_patch():
    archived = read_json(os.path.join(HERE, "summary.json"))
    source = archived["source"]

    assert source["gitDirty"] is True
    assert source["sourceBound"] is True
    assert source["patch"] == "source-snapshot.patch"
    assert source["patchSha256"] == sha256_file(os.path.join(HERE, source["patch"]))
    assert "not a bit-for-bit rebuild" in source["reproducibleScope"]

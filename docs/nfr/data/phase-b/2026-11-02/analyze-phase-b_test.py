#!/usr/bin/env python3
"""归档证据的可复现性测试：summary.json / summary.md 必须能由同目录的原始数据重算出来。

Phase B 报告的全部结论都引用这两份汇总，而汇总由 analyze-phase-b.py 生成。
这份测试把"报告里的数字"和"原始跑批数据"绑在一起：一旦有人手改汇总、或改坏生成器
却没重跑，断言就会失败。
"""

import importlib.util
import json
import os

HERE = os.path.dirname(os.path.abspath(__file__))


def load_analyzer():
    spec = importlib.util.spec_from_file_location(
        "analyze_phase_b", os.path.join(HERE, "analyze-phase-b.py")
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


def test_budgets_cover_every_l2_gate():
    archived = read_json(os.path.join(HERE, "summary.json"))

    assert sorted(archived["budgets"]) == [
        "L2-CPU-DELTA",
        "L2-NO-BLOCK",
        "L2-P99-DELTA",
        "L2-TPS-DROP",
    ]


def test_shadow_mode_never_blocked_in_the_archived_dataset():
    archived = read_json(os.path.join(HERE, "summary.json"))
    no_block = archived["budgets"]["L2-NO-BLOCK"]

    assert no_block["allInvariantsOk"] is True
    assert no_block["lateOpsTotal"] > 0

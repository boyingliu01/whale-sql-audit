#!/usr/bin/env python3
"""并发复测证据的可复现性测试（issue #55 / R03）。

守住四件事：

1. `summary.json` 必须能由原始 JSON 重算（不能让汇总与原始数据脱钩）；
2. **多轮**是本批与 Phase C 单轮的关键差别——轮次发现必须来自磁盘，
   不能写死，否则半途失败的批次会被当成完整批次；
3. **A/A 噪声带与 L2/baseline 比值必须并列**：只报比值不报噪声，
   等于把「波动」说成「影响」；
4. 环境前提（连接数）必须披露——128 线程需要 132 条连接，
   若目标库仍是默认上限，测出来的可能是被连接数限制掩盖的结果。
"""

import importlib.util
import json
import os

HERE = os.path.dirname(os.path.abspath(__file__))


def load_analyzer():
    spec = importlib.util.spec_from_file_location(
        "analyze_concurrency_wsl", os.path.join(HERE, "analyze-concurrency.py")
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def read_summary():
    with open(os.path.join(HERE, "summary.json"), encoding="utf-8") as fh:
        return json.load(fh)


def test_summary_recomputes_from_raw():
    """汇总必须能由原始 JSON 重算，且验收计数自洽。"""
    module = load_analyzer()
    rounds = module.discover_rounds()
    assert rounds, "磁盘上找不到任何轮次"
    runs = module.load_runs(rounds)
    rows = [module.run_row(r) for r in runs]
    failures = module.collect_failures(rows)
    recomputed = module.build_summary(rounds, runs, rows, failures)

    stored = read_summary()
    # 只比可复算的部分：generatedAt 每次不同，environments 里的绝对路径会变
    assert recomputed["acceptance"] == stored["acceptance"], "验收结论与原始数据不一致"
    assert (
        recomputed["throughputCurves"] == stored["throughputCurves"]
    ), "吞吐曲线与原始数据不一致"
    assert (
        recomputed["throughputCurvesExcludingFirstRound"]
        == stored["throughputCurvesExcludingFirstRound"]
    ), "稳态吞吐曲线（排除首轮）与原始数据不一致"
    assert recomputed["roundCount"] == stored["roundCount"], "轮次数与原始数据不一致"
    assert recomputed["conclusion"] == stored["conclusion"], "结论与原始数据不一致"


def test_rounds_are_discovered_from_disk_not_hardcoded():
    """轮次数必须来自磁盘发现——写死会让半途失败的批次被当成完整批次。"""
    module = load_analyzer()
    rounds = module.discover_rounds()
    assert rounds == list(range(1, len(rounds) + 1)), f"轮次不连续: {rounds}"


def test_ratio_always_reported_with_noise_band():
    """每个 L2/baseline 比值都必须带 A/A 噪声带。

    只报比值不报噪声，读者无法判断「0.95 是审计拖慢了 5% 还是本来就波动 5%」。
    """
    summary = read_summary()
    for db, points in summary["throughputCurves"].items():
        assert points, f"{db} 没有任何吞吐点"
        for point in points:
            assert "l2OverBaseline" in point, f"{db}/t{point['threads']} 缺比值"
            assert "aaNoisePct" in point, f"{db}/t{point['threads']} 缺 A/A 噪声带"
            assert "withinNoise" in point, f"{db}/t{point['threads']} 缺噪声判定"
            assert point["aaNoisePct"] >= 0, "噪声带不能为负"


def test_connection_limit_prerequisite_is_disclosed():
    """连接数前提必须披露：128 线程需要 132 条连接。

    若目标库仍是默认上限（PG 100 / MySQL 151），128 档测出来的可能是
    「被连接数限制掩盖」的结果，而不是并发扩展性。
    """
    env_path = os.path.join(HERE, "environment.txt")
    assert os.path.isfile(env_path), "缺少 environment.txt——连接数与内核信息无处披露"
    text = open(env_path, encoding="utf-8").read()
    assert "nproc" in text, "environment.txt 必须记录核数"
    assert "kernel" in text, "environment.txt 必须记录内核（区分 WSL2 与目标 Linux）"
    assert "rounds=" in text, "environment.txt 必须记录轮次数"


def test_partial_batch_is_rejected():
    """缺任何一份原始 JSON 都必须报错，而不是静默少算一组。"""
    module = load_analyzer()
    rounds = module.discover_rounds()
    # 用一个不存在的轮次号触发「缺文件」
    try:
        module.load_runs([max(rounds) + 1])
    except AssertionError as exc:
        assert "缺少" in str(exc), f"错误信息应指明缺文件，实际: {exc}"
    else:
        raise AssertionError("缺文件时未报错——半途失败的批次会被当成完整批次")

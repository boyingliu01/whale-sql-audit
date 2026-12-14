#!/usr/bin/env python3
"""pg-plan-bytes.py 的可复现性测试（issue #36）。

守住的核心不变量只有一句：**这个检查器「该红的时候必须红」**。

issue #36 要解决的是一种特定失效形态——「字节数口径只有文档写明的命令，
没有 CI 机器强制」。它的反面不是「脚本存在」，而是「脚本在能看见问题时保持绿色」：

- 只做归一化、不比对的脚本，永远绿；
- 比对但容错的脚本，会把「截断/多 1 字节」当噪声吞掉，也永远绿；
- **不测红例的检查器，最容易变成上面两种**（AGENTS.md「探针假阳性」那一族）。

因此本文件对每一种落盘差异都造一份合成输入，断言它**必须**被判为不一致。
这些红例同时是 §8「字节数口径标准」那三条规则的可执行版本：
谁改了归一化步骤，这里会先红。
"""

import importlib.util
import json
import os

import pytest

HERE = os.path.dirname(os.path.abspath(__file__))
# 本文件位于 docs/nfr/data/，仓库根在上溯三级处
REPO_ROOT = os.path.abspath(os.path.join(HERE, "..", "..", ".."))

# 一份「像 PG 真实产出」的最小计划：缩进、嵌套、多行，足以暴露行尾差异。
PLAN = [
    {
        "Plan": {
            "Node Type": "Index Only Scan",
            "Parallel Aware": False,
            "Relation Name": "orders",
            "Alias": "orders",
            "Startup Cost": 0.42,
            "Total Cost": 8.44,
            "Plan Rows": 1,
            "Plan Width": 4,
            "Index Cond": "(id = 42)",
            "Plans": [
                {
                    "Node Type": "Seq Scan",
                    "Relation Name": "order_items",
                    "Plan Rows": 1600,
                }
            ],
        }
    }
]


def load_verifier():
    spec = importlib.util.spec_from_file_location(
        "pg_plan_bytes", os.path.join(REPO_ROOT, "scripts", "pg-plan-bytes.py")
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def canonical():
    """规范化形态：UTF-8、LF、无末尾换行——即 §8 口径下「已归一化」的样子。"""
    return json.dumps(PLAN, ensure_ascii=False, indent=2).encode("utf-8")


def write(tmp_path, name, payload):
    path = tmp_path / name
    path.write_bytes(payload)
    return str(path)


# ----------------------------------------------------------------------
# 一、归一化本身：三条规则各一条，且顺序固定
# ----------------------------------------------------------------------


def test_canonical_form_is_fixed_point():
    """已归一化的输入再归一化一次必须完全不变（幂等）。

    非幂等的归一化会在「归一化 + 比对」两处得到不同结果，
    这类缺陷不会表现为红色而是表现为**随调用次数变化的绿**。
    """
    verifier = load_verifier()
    body = canonical()
    assert verifier.normalize(body) == body


@pytest.mark.parametrize(
    "raw, why",
    [
        (canonical() + b"\n", "末尾换行（psql 会带；C-07 的 1 字节差就是它）"),
        (canonical() + b"\n\n", "多行末尾换行"),
        (b"\xef\xbb\xbf" + canonical(), "UTF-8 BOM（Windows 编辑器会写）"),
        (canonical().replace(b"\n", b"\r\n"), "CRLF（Windows 行尾）"),
        (b"\xef\xbb\xbf" + canonical().replace(b"\n", b"\r\n") + b"\r\n", "三者叠加"),
    ],
)
def test落盘差异被归一化消除(raw, why):
    verifier = load_verifier()
    assert verifier.normalize(raw) == canonical(), why


def test_crlf_inside_bom_payload_is_fully_removed():
    """CRLF 归一化必须处理**所有**行，不只第一行。

    只替换首个 `\\r\\n` 的实现能通过「只有一行」的样例，却会在真实多行计划上
    留下 `\\r`——而真实计划永远是多行的。
    """
    verifier = load_verifier()
    crlf = canonical().replace(b"\n", b"\r\n")
    normalized = verifier.normalize(crlf)
    assert b"\r" not in normalized


def test_normalize_order_is_stable_for_trailing_crlf():
    """`\\r\\n` 结尾的文件：先去末尾换行再统一行尾，会残一个 `\\r`（差 1 字节）。

    这条钉的是 §8 口径的**步骤顺序**，不是巧合：顺序错了的结果
    与「末尾换行」的差值一模一样（都是 1 字节），排查时会指向错误的方向。
    """
    verifier = load_verifier()
    assert verifier.normalize(canonical() + b"\r\n") == canonical()


# ----------------------------------------------------------------------
# 二、红例：这些输入必须被判为不一致（检查器「会红」的证明）
# ----------------------------------------------------------------------


def test_identical_files_pass(tmp_path):
    verifier = load_verifier()
    base = write(tmp_path, "a.json", canonical())
    cand = write(tmp_path, "b.json", canonical() + b"\n")
    assert verifier.compare([base, cand]) == ([], [])


def test_psql_footer_is_detected_as_difference(tmp_path):
    """`psql -c` 会追加 `(1 row)` 脚注。归一化不覆盖它 → 必须红。

    这是采集命令本身现在由 pg-plan-collect.sh 固定为 `-q -t -A` 的直接理由：
    脚注属于「与 PG 无关的落盘差异」，但它不在 §8 的三条规则里，
    归一化不该为了它再长一条规则，而该让采集端根本不产生它。
    """
    verifier = load_verifier()
    base = write(tmp_path, "a.json", canonical())
    cand = write(tmp_path, "b.json", canonical() + b"\n(1 row)\n")
    problems, parse_failures = verifier.compare([base, cand])
    # 脚注让 JSON 尾部多出内容 → 解析失败，而不是「字节数不同」。
    # 两者都必须判红；分开报告的理由是排查方向完全不同。
    assert not problems
    assert len(parse_failures) == 1
    assert "无法解析" in parse_failures[0]


def test_truncated_plan_fails_even_if_bytes_match(tmp_path):
    """截断的采集件必须红——即使它与另一个截断件的字节数相同。

    「两份一样长」是最容易骗过一致性检查的形态：只看字节数的检查会放行
    两份同样损坏的文件。因此可解析性必须单独判。
    """
    verifier = load_verifier()
    broken = canonical()[: len(canonical()) // 2]
    a = write(tmp_path, "a.json", broken)
    b = write(tmp_path, "b.json", broken)
    problems, parse_failures = verifier.compare([a, b])
    assert any("无法解析" in p for p in parse_failures)


def test_bom_only_difference_would_fail_without_normalization(tmp_path):
    """BOM 让 `json.loads` 直接失败（`Character.isWhitespace(U+FEFF)` 为假）。

    这条不是重复上一条：它钉的是**归一化是解析的前提**——
    若哪天有人把「去 BOM」当成可选的清洗步骤删掉，四版本比对会全红，
    而根因是归一化，不是 PG。`parse_error` 必须把它说清楚。
    """
    verifier = load_verifier()
    raw = b"\xef\xbb\xbf" + canonical()
    with pytest.raises(json.JSONDecodeError):
        json.loads(raw.decode("utf-8"))
    # 归一化后必须能读
    _, _, payload, error = verifier.measure(write(tmp_path, "bom.json", raw))
    assert error is None
    assert payload == PLAN


def test_real_content_change_is_detected(tmp_path):
    """真的换了内容（如 PG 13 少 `Async Capable`）必须报，且说清差异位置。"""
    verifier = load_verifier()
    base = write(tmp_path, "a.json", canonical())
    changed = json.loads(canonical().decode("utf-8"))
    changed[0]["Plan"]["Plan Rows"] = 2
    cand = write(tmp_path, "b.json", json.dumps(changed, indent=2).encode("utf-8"))
    problems, _ = verifier.compare([base, cand])
    assert len(problems) == 1
    assert "首个差异偏移" in problems[0]
    assert "排查顺序" in problems[0]


def test_missing_file_is_reported_not_silently_skipped(tmp_path):
    """缺文件必须报错，不能当成「没有差异」。

    静默跳过是 fail-open 的典型形态：采集步骤少产出一个版本，
    检查器仍打印 OK，而结论变成了「三个版本一致」。
    """
    verifier = load_verifier()
    base = write(tmp_path, "a.json", canonical())
    problems, _ = verifier.compare([base, str(tmp_path / "missing.json")])
    assert any("无法读取" in p for p in problems)


# ----------------------------------------------------------------------
# 三、命令行接口：退出码是门禁唯一读得懂的东西
# ----------------------------------------------------------------------


def test_cli_exit_zero_when_consistent(tmp_path):
    """同族两个版本、内容一致 → 退出 0。文件名必须带 pgNN，否则无法归族。"""
    verifier = load_verifier()
    a = write(tmp_path, "pg14.json", canonical())
    b = write(tmp_path, "pg15.json", canonical() + b"\n")
    registry = write(
        tmp_path, "expected.json", json.dumps(expectations_for()).encode("utf-8")
    )
    assert verifier.main([a, b, "--expectations", registry]) == 0


def test_cli_exit_one_when_inconsistent(tmp_path):
    """同族内出现落盘差异（psql 脚注）→ 退出 1。"""
    verifier = load_verifier()
    a = write(tmp_path, "pg14.json", canonical())
    b = write(tmp_path, "pg15.json", canonical() + b"\n(1 row)\n")
    registry = write(
        tmp_path, "expected.json", json.dumps(expectations_for()).encode("utf-8")
    )
    assert verifier.main([a, b, "--expectations", registry]) == 1


def test_cli_exit_two_when_registry_unreadable(tmp_path):
    """登记表读不出来时必须退出 2（环境错误），不能当成「一致」放行。"""
    verifier = load_verifier()
    a = write(tmp_path, "pg14.json", canonical())
    b = write(tmp_path, "pg15.json", canonical())
    assert verifier.main([a, b, "--expectations", str(tmp_path / "nope.json")]) == 2


def test_cli_sizes_only_reports_normalized_size(tmp_path):
    verifier = load_verifier()
    path = write(tmp_path, "a.json", canonical() + b"\r\n")
    assert verifier.main(["--sizes-only", path]) == 0


def test_single_file_mode_only_reports_size(tmp_path):
    """单文件时只报字节数、不做比对——「只有一个输入」不能变成「与空基线相同」。"""
    verifier = load_verifier()
    path = write(tmp_path, "a.json", canonical())
    assert verifier.main([path]) == 0


# ----------------------------------------------------------------------
# 四、族感知比对：登记表是「已实测差异」的白名单，不是放宽开关
# ----------------------------------------------------------------------
#
# 这一组测试守的是本 issue 最容易走偏的地方：四版本字节本来就不相同
# （PG 13 缺 Async Capable、PG 16 去 Group Key），若检查器只认「全等」，
# 它就从第一天起恒红；恒红的检查等于没有检查。于是要引入登记表——
# 而登记表一旦写得松，就会出现「新差异被静默吞掉」。
# 下面每条都钉死「什么样的放宽是允许的、什么样的必须红」。


def expectations_for(known=None, estimate_fields=None):
    return {
        "families": {
            "pg13": {"versions": ["13"]},
            "pg14_15": {"versions": ["14", "15"]},
            "pg16": {"versions": ["16"]},
        },
        "knownDifferences": known or [],
        "_estimateFields": {"fields": estimate_fields or []},
    }


def plan_with(extra=None, drop=(), cost=8.44):
    """造一份计划：可追加字段、可删除字段、可改估算量。"""
    node = {"Node Type": "Seq Scan", "Plan Rows": 1, "Total Cost": cost}
    node.update(extra or {})
    for key in drop:
        node.pop(key, None)
    return json.dumps([{"Plan": node}], indent=2).encode("utf-8")


def test_same_family_must_be_byte_identical(tmp_path):
    """同族内任何字节差都必须红——族的语义就是「字段集相同」。"""
    verifier = load_verifier()
    a = write(tmp_path, "pg14.json", plan_with())
    b = write(tmp_path, "pg15.json", plan_with(cost=9.0))
    problems, _ = verifier.compare_families([a, b], expectations_for())
    assert any("同族 pg14_15" in p for p in problems)


def test_unregistered_version_family_fails(tmp_path):
    """未登记的版本不得静默并入已知族。

    这是本检查最危险的失效形态：新出 PG 17，若它被默认归进 pg16 族，
    它与 PG 16 的**真实字段差异**会被当成「同族内平白多出的差异」而无法归因，
    或者反过来——被当成已知差异吞掉。
    """
    verifier = load_verifier()
    a = write(tmp_path, "pg13.json", plan_with())
    b = write(tmp_path, "pg17.json", plan_with())
    problems, _ = verifier.compare_families([a, b], expectations_for())
    assert any("无法归族" in p for p in problems)


def test_unregistered_cross_family_difference_fails(tmp_path):
    """跨族差异若没写进登记表，必须红——否则「PG 行为变了」会被静默吞掉。"""
    verifier = load_verifier()
    a = write(tmp_path, "pg13.json", plan_with())
    b = write(tmp_path, "pg16.json", plan_with(extra={"Async Capable": False}))
    problems, _ = verifier.compare_families([a, b], expectations_for())
    assert any("未登记" in p for p in problems)


def test_registered_difference_is_accepted(tmp_path):
    """登记表里**准确**登记的差异必须放行——否则检查器恒红，失去信息量。"""
    verifier = load_verifier()
    a = write(tmp_path, "pg13.json", plan_with())
    b = write(tmp_path, "pg16.json", plan_with(extra={"Async Capable": False}))
    known = [{"id": "T-1", "between": ["pg13", "pg16"], "fields": ["Async Capable"]}]
    problems, _ = verifier.compare_families([a, b], expectations_for(known))
    assert problems == []


def test_registered_field_cannot_hide_additional_new_difference(tmp_path):
    """登记的字段**不能**顺带掩盖另一个新增差异。

    这是白名单最常见的走偏方式：登记了 Async Capable，于是 pg16 多一个
    未登记的 `Group Key` 也被一起放行。检查器必须在去掉登记字段后再比一次。
    """
    verifier = load_verifier()
    a = write(tmp_path, "pg13.json", plan_with())
    b = write(
        tmp_path,
        "pg16.json",
        plan_with(extra={"Async Capable": False, "Group Key": ["o.id"]}),
    )
    known = [{"id": "T-1", "between": ["pg13", "pg16"], "fields": ["Async Capable"]}]
    problems, _ = verifier.compare_families([a, b], expectations_for(known))
    assert any("不足以解释" in p for p in problems)


def test_estimate_fields_exempt_only_when_registered(tmp_path):
    """估算量豁免**只**对登记表列出的字段名生效，不是「所有数字」。"""
    verifier = load_verifier()
    a = write(tmp_path, "pg13.json", plan_with(cost=8.44))
    b = write(tmp_path, "pg16.json", plan_with(cost=8.45))
    known = [{"id": "T-1", "between": ["pg13", "pg16"], "fields": []}]

    # 未登记 Total Cost → 必须红
    problems, _ = verifier.compare_families([a, b], expectations_for(known))
    assert any("不足以解释" in p for p in problems)

    # 登记为估算字段 → 放行
    problems, _ = verifier.compare_families(
        [a, b], expectations_for(known, estimate_fields=["Total Cost"])
    )
    assert problems == []


def test_real_collected_evidence_passes_against_committed_registry():
    """仓库里真实采集的四版本证据，必须与登记表自洽。

    这条把登记表与真实证据钉在一起：若有人改了 PG-BYTES-* 的字段名
    而没重跑采集，或者改了采集 SQL 而没更新登记表，这里会先红。
    """
    verifier = load_verifier()
    evidence_dir = os.path.join(REPO_ROOT, "docs", "nfr", "data", "pg-bytes-20261214")
    if not os.path.isdir(evidence_dir):  # 证据目录未随仓库发布时跳过
        pytest.skip("采集证据目录不存在")
    files = [os.path.join(evidence_dir, f"pg{v}.json") for v in (13, 14, 15, 16)]
    registry = os.path.join(REPO_ROOT, "scripts", "pg-plan-bytes.expected.json")
    code = verifier.main(files + ["--expectations", registry])
    assert code == 0

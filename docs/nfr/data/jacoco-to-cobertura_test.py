#!/usr/bin/env python3
"""jacoco-to-cobertura.py 的可复现性测试。

守住两个不变量，它们都是"转换器悄悄错一点、门禁照样放行"的形态：

1. **line-rate 必须与 JaCoCo 的 LINE counter 完全一致**。Gate T 只读 Cobertura 的
   `line-rate`，JaCoCo 棘轮只读 LINE counter。若两者口径不同，同一次构建会在两个
   门禁上得到不同结论——这正是本项目最忌讳的"两个会说谎的数字"。
2. **行级命中不可丢失**。`hits` 只由 JaCoCo 的 `ci`（covered instructions）决定：
   `ci > 0` 即该行被执行；把它写成恒 1 会让"未覆盖行"在 Cobertura 侧消失。
"""

import importlib.util
import os
import tempfile
import xml.etree.ElementTree as ET

import pytest

HERE = os.path.dirname(os.path.abspath(__file__))
# 本文件位于 docs/nfr/data/，仓库根在上溯三级处
REPO_ROOT = os.path.abspath(os.path.join(HERE, "..", "..", ".."))


def load_converter():
    spec = importlib.util.spec_from_file_location(
        "jacoco_to_cobertura", os.path.join(REPO_ROOT, "scripts", "jacoco-to-cobertura.py")
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


JACOCO_SAMPLE = """<?xml version="1.0" encoding="UTF-8"?>
<report name="demo">
  <package name="com/example">
    <sourcefile name="Foo.java">
      <line nr="10" mi="0" ci="4" mb="0" cb="0"/>
      <line nr="11" mi="3" ci="0" mb="0" cb="0"/>
      <counter type="LINE" missed="1" covered="1"/>
      <counter type="BRANCH" missed="1" covered="1"/>
    </sourcefile>
    <counter type="LINE" missed="1" covered="1"/>
    <counter type="BRANCH" missed="1" covered="1"/>
  </package>
  <counter type="LINE" missed="3" covered="7"/>
  <counter type="BRANCH" missed="1" covered="3"/>
</report>
"""


@pytest.fixture
def converted():
    converter = load_converter()
    with tempfile.TemporaryDirectory() as tmp:
        src = os.path.join(tmp, "jacoco.xml")
        dst = os.path.join(tmp, "cobertura.xml")
        with open(src, "w", encoding="utf-8") as handle:
            handle.write(JACOCO_SAMPLE)
        converter.convert(__import__("pathlib").Path(src), __import__("pathlib").Path(dst))
        yield ET.parse(dst).getroot()


def test_line_rate_matches_jacoco_line_counter(converted):
    """7 covered / (7+3) = 0.7，与 JaCoCo counter 严格一致。"""
    assert float(converted.get("line-rate")) == pytest.approx(0.7)
    assert converted.get("lines-covered") == "7"
    assert converted.get("lines-valid") == "10"


def test_package_and_class_rates_are_per_element(converted):
    package = converted.find("packages/package")
    assert package.get("name") == "com.example"
    # 该 package：1 covered / (1+1)
    assert float(package.get("line-rate")) == pytest.approx(0.5)
    cls = package.find("classes/class")
    assert cls.get("name") == "com.example.Foo"
    assert cls.get("filename") == "Foo.java"


def test_line_hits_follow_covered_instructions(converted):
    """ci>0 的行 hits=1；ci=0 的行 hits=0——不能把所有行都写成覆盖。"""
    lines = {
        line.get("number"): line.get("hits")
        for line in converted.findall("packages/package/classes/class/lines/line")
    }
    assert lines == {"10": "1", "11": "0"}


def test_first_line_rate_is_the_global_value():
    """消费方用 `sed ... | head -1` 取第一个 line-rate，必须取到**根级**全局值。

    回归背景：整个 XML 压成一行时，sed 对同一行做多次替换、只打印最后一次结果，
    实际取到的是最后一个 package 的比率（实测 0.9747），而根级真值是 0.9378。
    这个错误方向是**把不达标报成达标**，且没有任何报错。
    """
    converter = load_converter()
    with tempfile.TemporaryDirectory() as tmp:
        src = os.path.join(tmp, "jacoco.xml")
        dst = os.path.join(tmp, "coverage", "cobertura.xml")
        with open(src, "w", encoding="utf-8") as handle:
            handle.write(JACOCO_SAMPLE)
        converter.convert(__import__("pathlib").Path(src), __import__("pathlib").Path(dst))
        with open(dst, encoding="utf-8") as handle:
            content = handle.read()
    # 模拟 Gate T：sed -n 's/.*line-rate="\([0-9.]*\)".*/\1/p' | head -1
    import re
    match = re.search(r'line-rate="([0-9.]+)"', content)
    assert match is not None
    assert float(match.group(1)) == pytest.approx(0.7), "首个 line-rate 必须是根级全局值"
    # 根节点独占一行
    assert content.splitlines()[1].startswith("<coverage ")


def test_line_rate_equals_jacoco_root_counter_on_real_report():
    """用真实 JaCoCo 报告做独立数值基准：转换结果的 line-rate 必须等于根级 LINE counter。

    前几个用例只验证"文本布局"和"能否提取"，那证明不了数值正确——一个把
    package 汇总写到根节点上的实现同样能通过。这里直接拿 `mvn verify` 产出的
    真实报告做恒等式校验：cobertura.line-rate == jacoco.covered / (covered + missed)。

    报告不存在时跳过（纯 Python 环境/未跑过构建），不制造假红。
    """
    converter = load_converter()
    real_jacoco = os.path.join(
        REPO_ROOT, "whaleaudit-core", "target", "site", "jacoco", "jacoco.xml"
    )
    if not os.path.isfile(real_jacoco):
        pytest.skip("真实 JaCoCo 报告不存在（先跑 mvn verify）")

    root = ET.parse(real_jacoco).getroot()
    line = next(c for c in root.findall("counter") if c.get("type") == "LINE")
    expected = int(line.get("covered")) / (int(line.get("covered")) + int(line.get("missed")))

    coverage = converter.build_cobertura(root)
    assert float(coverage.get("line-rate")) == pytest.approx(expected, abs=1e-6)
    assert coverage.get("lines-covered") == line.get("covered")
    assert coverage.get("lines-valid") == str(
        int(line.get("covered")) + int(line.get("missed"))
    )


def test_zero_lines_yields_zero_not_crash():
    """空报告不能除零：无 LINE counter 时 line-rate 为 0。"""
    converter = load_converter()
    empty = ET.fromstring("<report name='x'><counter type='LINE' missed='0' covered='0'/></report>")
    coverage = converter.build_cobertura(empty)
    assert float(coverage.get("line-rate")) == 0.0

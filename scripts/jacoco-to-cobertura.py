#!/usr/bin/env python3
"""把 JaCoCo 原生 XML 转成 Cobertura XML。

## 为什么需要这个脚本

`xp-gate` 的 pre-push 门禁 Gate T 用 `<项目>/coverage/cobertura.xml` 的
`line-rate` 属性读覆盖率；Maven + JaCoCo 生成的是 `target/site/jacoco/jacoco.xml`，
两者格式不同。结果不是"覆盖率不足"，而是**门禁读不到数字**：实测 JaCoCo 报 93.8%，
Gate T 仍判 0% 并 fail-closed 拦住推送。

与其改门禁（它服务于所有语言），不如让本项目产出它认得的标准格式——
Cobertura 是通用格式，其它工具链（CI 覆盖率平台、IDE）同样能消费。

## 覆盖率的定义必须与 JaCoCo 一致

`line-rate` 取自 JaCoCo 的 **LINE** counter（`covered / (covered + missed)`），
与 `pom.xml` 里 `jacoco:check` 的 `LINE` 口径完全一致。换一个定义（例如按
instruction 或按 sourcefile 平均）会让两个门禁对同一次构建给出不同结论，
那比没有门禁更糟。

## 用法

    python3 scripts/jacoco-to-cobertura.py <jacoco.xml> <输出 cobr.xml>

只读不写源文件；输出目录不存在时会创建。
"""
from __future__ import annotations

import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def line_rate(root: ET.Element) -> float:
    """从 JaCoCo 根节点取 LINE 覆盖率（0..1）。无 LINE counter 时返回 0.0。"""
    for counter in root.findall("counter"):
        if counter.get("type") == "LINE":
            covered = int(counter.get("covered", "0"))
            missed = int(counter.get("missed", "0"))
            total = covered + missed
            return (covered / total) if total else 0.0
    return 0.0


def package_rate(pkg: ET.Element) -> float:
    """单个 package 的 LINE 覆盖率；结构与根节点一致。"""
    return line_rate(pkg)


def build_cobertura(jacoco_root: ET.Element) -> ET.Element:
    """构造 Cobertura 根节点，保留 package / sourcefile / line 的层级与行级命中数据。"""
    coverage = ET.Element(
        "coverage",
        {
            "line-rate": f"{line_rate(jacoco_root):.6f}",
            "branch-rate": _branch_rate(jacoco_root),
            "lines-covered": _covered(jacoco_root),
            "lines-valid": _valid(jacoco_root),
            "version": "converted-from-jacoco",
        },
    )
    packages = ET.SubElement(coverage, "packages")
    for pkg in jacoco_root.findall("package"):
        pkg_name = (pkg.get("name") or "").replace("/", ".")
        pkg_el = ET.SubElement(
            packages,
            "package",
            {
                "name": pkg_name,
                "line-rate": f"{package_rate(pkg):.6f}",
                "branch-rate": _branch_rate(pkg),
            },
        )
        classes = ET.SubElement(pkg_el, "classes")
        for src in pkg.findall("sourcefile"):
            _append_class(classes, pkg_name, src)
    return coverage


def _append_class(classes: ET.Element, pkg_name: str, src: ET.Element) -> None:
    """一个 sourcefile 对应一个 class 条目（Cobertura 的 class 与源文件一一对应即可）。"""
    name = src.get("name") or "Unknown.java"
    cls = ET.SubElement(
        classes,
        "class",
        {
            "name": f"{pkg_name}.{name.removesuffix('.java')}",
            "filename": name,
            "line-rate": f"{line_rate(src):.6f}",
            "branch-rate": _branch_rate(src),
        },
    )
    lines = ET.SubElement(cls, "lines")
    for line in src.findall("line"):
        ET.SubElement(
            lines,
            "line",
            {
                "number": line.get("nr", "0"),
                # ci=covered instructions：>0 即该行被执行过
                "hits": str(1 if int(line.get("ci", "0")) > 0 else 0),
            },
        )


def _counter(root: ET.Element, kind: str, field: str) -> int:
    for counter in root.findall("counter"):
        if counter.get("type") == kind:
            return int(counter.get(field, "0"))
    return 0


def _covered(el: ET.Element) -> str:
    return str(_counter(el, "LINE", "covered"))


def _valid(el: ET.Element) -> str:
    return str(_counter(el, "LINE", "covered") + _counter(el, "LINE", "missed"))


def _branch_rate(el: ET.Element) -> str:
    covered = _counter(el, "BRANCH", "covered")
    missed = _counter(el, "BRANCH", "missed")
    total = covered + missed
    return f"{(covered / total) if total else 0.0:.6f}"


def convert(src: Path, dst: Path) -> float:
    """转换并写文件，返回写入的 line-rate（0..1）。

    <p><b>必须带换行缩进写出</b>：消费方（xp-gate 的 pre-push Gate T）用
    `sed -n 's/.*line-rate="\\([0-9.]*\\)".*/\\1/p' file | head -1` 取第一个 `line-rate`。
    若整个 XML 压成一行，sed 会对该行做**多次**替换并只打印最后一次结果——
    实际取到的是最后一个 package 的比率（实测 0.9747），而根级真值是 0.9378。
    缩进写出保证根 `<coverage>` 独占首行，取到的必然是全局值。</p>
    """
    root = ET.parse(src).getroot()
    coverage = build_cobertura(root)
    dst.parent.mkdir(parents=True, exist_ok=True)
    ET.indent(coverage, space="  ")
    ET.ElementTree(coverage).write(dst, encoding="utf-8", xml_declaration=True)
    # ElementTree 不自动加行尾换行；补一个避免后续工具把最后一行与 EOF 连读
    with open(dst, "a", encoding="utf-8") as handle:
        handle.write("\n")
    return float(coverage.get("line-rate", "0"))


def main(argv: list[str]) -> int:
    if len(argv) != 3:
        print(__doc__, file=sys.stderr)
        return 2
    src, dst = Path(argv[1]), Path(argv[2])
    if not src.is_file():
        print(f"jacoco XML not found: {src}", file=sys.stderr)
        return 1
    rate = convert(src, dst)
    print(f"cobertura written: {dst} (line-rate={rate:.4f} -> {rate * 100:.1f}%)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

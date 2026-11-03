# Phase C 报告 — Delphi Round 3（仅核对 Round 2 后的一处 schema 变更）

> 评审对象：`docs/nfr/reports/Phase-C-本地六项安全与容量-2026-11-03.md` v0.3
> 证据目录：`docs/nfr/data/phase-c/2026-11-03/`
> 本文件只描述 Round 2 之后的一次变更，不重复前两轮的完整材料。

---

## 1. 前两轮结果（匿名汇总）

- Round 1：3/3 REQUEST_CHANGES（置信 8/9/7）。5 类阻断主题：脏工作区不可复现、
  D-06 缺失败态、`allPassed` 掩盖 D-07、D-07 缺试用准入/回退、复算覆盖归档。
- Round 2：3/3 APPROVED（置信 8/9/7，consensus 1.0）。三席认为 5 类主题已实质解决或充分披露；
  feasibility 保留两条 partially resolved 意见（构建非 bit-for-bit 可复现、D-07 缺硬控制）。

## 2. Round 2 之后唯一的变更

Round 2 的 feasibility 意见 FC-m03 指出：`summary.json` 的 `source.reproducible=true`
会被读成「构建可逐位复现」，但证据实际只证明「补丁能应用到 commit，制品 SHA 标识同一个 jar」。
Round 2 的 architecture 意见 MC-05 同样指出：制品 SHA 不等于 Maven 构建 bit-for-bit 复现。

因此只改一处 **字段语义**，不改任何测量数字、判定或证据文件：

```json
"source": {
  "commit": "17eb37636ca8ebcce5bbdff12d19a81b217fbc15",
  "gitDirty": true,
  "patch": "source-snapshot.patch",
  "patchSha256": "b91a2124c34b2ad78da641856f82390ccb96ee987431ee300dea3e2b5d7055dd",
  "sourceBound": true,
  "reproducibleScope": "source-patch-applies-to-commit; artifact SHA identifies the exact jar, not a bit-for-bit rebuild"
}
```

- 删除 `source.reproducible`，改为 `source.sourceBound` + `source.reproducibleScope`
  （原字段含义过宽，正是 FC-m03/MC-05 指出的问题）。
- `summary.md` 的「源码绑定」行同步打印绑定状态与范围。
- 回归测试 `test_dirty_artifact_is_bound_by_archived_source_patch` 改为断言
  `sourceBound=true` 且 `reproducibleScope` 含 `not a bit-for-bit rebuild`。
- 重新运行 `analyze-phase-c.py` 生成 `summary.json` / `summary.md`；
  `pytest docs -q` 仍为 **13 passed**。
- 10 个证据文件的 `artifactSha256`、8 个预算判定、`status=PASS_WITH_DEFECT`、
  `cleanPassed=30`、`degraded` 列表与 `openDefects` 均未变化。

## 3. 未变化的部分

- 报告正文的测量、预算判定、边界声明与 D-07 未关闭结论均未改。
- `source-snapshot.patch` 的 SHA-256 未变（`b91a2124…7055dd`）。
- 制品 SHA-256 未变（`36c874e8…af5a`）。
- 决策卡 v0.5、风险册 v0.9 中的数字未因本次变更调整。

## 4. 本轮请求

请三位专家回答：

1. 这次 `reproducible` → `sourceBound` + `reproducibleScope` 的变更，
   是否实质回应了 FC-m03 / MC-05，且没有引入新的误导？
2. 以「内部评审用、不对外引用」为前提，Round 2 的 APPROVED 是否仍然成立？
   若否，请只列阻断性问题。
3. 置信度 1–10。
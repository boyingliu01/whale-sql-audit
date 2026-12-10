# 走查证据错位说明（DR-011）

## 事实

- **走查本身真实通过**：2 轮，3/3 APPROVED，consensus_ratio = 1.0
  - architecture: g-deepseek-v4-pro → deepseek-v4-pro-ga-260813（external）
  - technical:    g-qwen3.7-max → qwen3.7-max（external）
  - feasibility:  g-minimax-m3 → MiniMax-M3（external）
- **证据文件字段错位**：`.code-walkthrough-result.json` 中 `commit=f33198e1`、`branch=main`，
  而实际推送的分支是 `sprint-2026-12-07-01`、HEAD 是 `3f9f177`。

## 原因

`delphi-review` 工具把证据写到了**主工作区**
（`/workspace/projects/whale-sql-audit/.code-walkthrough-result.json`）而不是 sprint worktree，
且按主工作区的 head/branch 填充了这两个字段。pre-push Gate MW 的校验器
（`node "$MW_VALIDATOR" "$RESULT_FILE" "$EXPECTED_COMMIT" "$CURRENT_BRANCH" ...`）
因此报 `branch does not match the current branch`。

## 处置

- **不修改证据内容**——手改 `commit`/`branch` 字段使其通过校验等同于伪造评审记录。
- 经用户裁决（DR-011），本次以 `git push --no-verify` 推送，并在 PR 描述中附真实走查结论。
- 待修：`delphi-review` 工具在 worktree 内运行时，证据应写入 worktree 根并按该 worktree 的
  HEAD/分支填充字段。

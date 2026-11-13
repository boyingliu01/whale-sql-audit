# Phase C 报告 v0.2 — Delphi Round 2 评审包（回应 Round 1）

> 评审对象：`docs/nfr/reports/Phase-C-本地六项安全与容量-2026-11-03.md` v0.2
> 证据目录：`docs/nfr/data/phase-c/2026-11-03/`
> 评审模式：design（报告与证据一致性）
> 本文件是 Round 2 的交换材料：只包含 Round 1 的汇总票型、v0.2 的变更映射与关键证据摘录；
> 原始 JSON / 补丁 / 测试日志以路径与 SHA-256 指向，不整包发送。

---

## 1. 上轮（Round 1）汇总票型（匿名）

| 席位 | 裁决 | 置信度 | Critical | Major | Minor |
|---|---|---|---|---|---|
| architecture | REQUEST_CHANGES | 8 | 若干 | 若干 | 若干 |
| technical | REQUEST_CHANGES | 9 | 若干 | 若干 | 若干 |
| feasibility | REQUEST_CHANGES | 7 | 若干 | 若干 | 若干 |

- 共识比例：0.0（0/3 APPROVED），`verdict_status: diverging`（三个席位都要求修改，但关注点不同）。
- 归并后的阻断主题（去重后 5 类，均已在 v0.2 处理）：
  1. **脏工作区不可复现**：`gitDirty=true`，只有制品 SHA，没有源码绑定；他人无法重建同一被测代码。
  2. **D-06 只有修复后证据**：无法证明修复针对真实泄漏面，也无法排除「探针本来就测不到」。
  3. **`allPassed=true` 掩盖 D-07**：32/32 被读成「全部干净」，与 2 例审计内部异常并存。
  4. **D-07 缺少试用准入与回退**：只写「未关闭」，没有告警、禁用范围与修复方向。
  5. **复现步骤会覆盖归档证据**：按原步骤重跑会写回 `docs/nfr/data/phase-c/2026-11-03/`，
     破坏「归档只读」的前提。

> 本汇总只保留票型与主题，不包含任何席位的身份或原文。

---

## 2. v0.2 变更映射（逐项证据）

### 2.1 脏工作区 → `source-snapshot.patch` 绑定

- 归档 `source-snapshot.patch`（90,762 字节，SHA-256 `b91a2124c34b2ad78da641856f82390ccb96ee987431ee300dea3e2b5d7055dd`）。
- 生成方式：`git diff HEAD --binary -- . ':(exclude)docs/**' ':(exclude)README.md' ':(exclude)CONTEXT.md' ':(exclude)CHANGELOG.md'`。
- `git apply --check` 在 commit `17eb37636ca8ebcce5bbdff12d19a81b217fbc15` 上通过。
- `summary.json` 新增 `source` 字段：`commit`、`gitDirty`、`patch`、`patchSha256`、`reproducible`。
- 报告 §2.1 / §2.3 明确：**制品 = commit + patch**；证据仍为「内部评审用、未提交、未发布」，
  发布前必须在干净 commit 上重跑。
- 回归测试 `test_dirty_artifact_is_bound_by_archived_source_patch` 校验归档补丁的 SHA 与
  `summary.json` 一致，防止「补丁被改但汇总没变」。

### 2.2 D-06 失败态 → 同源探针 A/B

- 新增 `d06-probe/D06LeakProbeTest.java`：对 `whale.audit.parse` 挂 logback `ListAppender`，
  直接调用 `new ViolationReporter().reportParseFailure("SELEC 'CANARY_LEAK_7f3a' FORM nfr_orders\r\nWEHRE phone = 13800138000 ((((", "ProbeException")`。
- 在 commit `17eb376` 的临时 worktree（未打补丁）运行：测试失败，日志原样包含
  `CANARY_LEAK_7f3a`、`13800138000` 与原始 `\r`——输出归档为 `d06-probe/prefix.log`。
- `git apply source-snapshot.patch` 后同一测试、同一源码运行：测试通过，日志为
  `sample="SELEC '?' FORM nfr_orders  WEHRE phone = ? (((("`，无控制字符——归档为 `d06-probe/postfix.log`。
- 探针不修改被测代码、不引入产品依赖；两个工作区使用同一份测试源码。
- 报告 §5.1 增加 A/B 表，§6 增加「D-06 的失败态证据（v0.2 补齐）」说明。

### 2.3 `allPassed` 掩盖 D-07 → 机器可读的 `PASS_WITH_DEFECT`

`summary.json` 新增/调整字段（均由 `analyze-phase-c.py` 生成，不允许手改）：

```json
{
  "status": "PASS_WITH_DEFECT",
  "openDefects": [
    {"id": "D-07", "severity": "P1", "scope": "SEC-DOS/long-or",
     "impact": "审计解析 StackOverflowError（fail-open），该 SQL 进入审计盲区；R14 不得关闭"}
  ],
  "cases": {
    "total": 32,
    "passed": 32,
    "cleanPassed": 30,
    "degraded": ["SEC-DOS/long-or@mysql", "SEC-DOS/long-or@postgresql"],
    "allPassed": true,
    "allClean": false
  }
}
```

- `degraded` 的判定：`auditInternalErrors > 0` 或缓存 `internalErrors > 0`。
- `summary.md` 顶部打印总体状态与 degraded 列表；明细表对 degraded 行追加说明。
- 报告 §1、§4、§8 与风险册 §8 统一改为「32/32 断言通过，30 clean / 2 degraded」，
  并明确「32/32 通过 ≠ 32 个干净通过」。
- 回归测试 `test_degraded_cases_are_not_clean_passes` 锁定上述字段。
- **注意**：预算行 `SEC-DOS` 仍为 PASS（bounded），因为预算的定义是「业务未被审计异常打断、
  且上界已量化」；D-07 是独立的未关闭缺陷，不被 PASS 掩盖。

### 2.4 D-07 试用准入与回退

报告 §6 的 D-07 行新增：

1. **审计规避**定性：能生成超长 `OR` 链的一方可稳定让审计失效，而业务照常执行；
2. 试用准入三条：
   - 禁止把本版本审计日志作为超长动态 SQL 场景的合规证据；
   - 对 fail-open WARN 建告警/限频，出现即视为审计盲区；
   - 接入方若存在超长 `OR`/`IN` 生成器，先做 SQL 长度上限或改造 SQL；
3. 修复方向：解析前按字节/项数做上限（超限走「解析失败」负缓存），阈值单独评审，不在本报告拍定。

决策卡 v0.5 §4 / §6 / §7 同步：接入方检查清单新增「确认日志管道对 fail-open WARN 的告警/计费策略」，
不承诺项新增「该 SQL 的『无告警』不能作为合规证据」。

### 2.5 复现覆盖归档 → 临时目录 + `diff -r`

- `analyze-phase-c.py` 增加 `--out`（argparse），只改写入位置，读取仍锁证据目录。
- 报告 §9 的复现步骤改为：
  1. 在 HEAD 上 `git apply --check` / `git apply` 归档补丁；
  2. 构建制品并核对 SHA-256 `36c874e8…`；
  3. 探针输出到 `mktemp -d` 的临时目录；
  4. `analyze-phase-c.py --out "$OUT"`；
  5. `diff -r "$OUT" docs/nfr/data/phase-c/2026-11-03 --exclude=source-snapshot.patch --exclude=d06-probe --exclude=verification-tests.log`。
- 报告 §7-13 明确：归档目录是只读证据，任何重跑不得写回。
- `pytest docs` 的汇总复算测试同样写 `tmp_path`，不触碰归档。

---

## 3. 修订后的关键证据摘录

### 3.1 制品与源码绑定

| 项 | 值 |
|---|---|
| commit | `17eb37636ca8ebcce5bbdff12d19a81b217fbc15` |
| 工作区 | `gitDirty=true` |
| 制品 | `whaleaudit-bench/target/whaleaudit-bench.jar` |
| 制品 SHA-256 | `36c874e82eae82fc7376fb2a4a287d8fcc20f015d585ccf99e8c6a69464baf5a` |
| 来源补丁 | `source-snapshot.patch`，SHA-256 `b91a2124…7055dd` |
| 证据文件 | 10 个，`artifacts.consistent=true`（同一制品） |

### 3.2 预算判定（数字未变）

| 预算 | 判定 | 关键实测 |
|---|---|---|
| SEC-LITERAL-LEAK | PASS | 两库各 2 例，金丝雀字面量 0 命中 |
| SEC-CRLF | PASS | 两库各 3 例，所有抓取消息 0 个 `\r`/`\n` |
| SEC-JMX | PASS | 3 MBean / 31 属性，offenders=0 |
| SEC-DOS | PASS（bounded，2 例 degraded） | 最大耗时增量 22.70ms；最大堆增量 370,520B；审计内部异常 12 次 |
| SEC-CVE | PASS | 修复前 1 条 MODERATE，复扫 0；Critical/High 0 |
| MULTIDS | PASS | 8/8：计数隔离、销毁隔离、`dsId` 冲突告警降级 |
| A-EXPLAIN-POOL | PASS | 6.25%（池容量 16）；负载停止后空闲 0 |
| R04-CARDINALITY | PASS | 20,000 模板 / 上限 1,000；淘汰 19,004；堆增量 1,928,224B |

### 3.3 全量回归

`verification-tests.log`：`mvn -B -ntp test` BUILD SUCCESS。

| 模块 | 测试数 | 失败 | 跳过 |
|---|---|---|---|
| whaleaudit-core | 1,584 | 0 | 3 |
| whaleaudit-demo | 17 | 0 | 0 |
| e2e-verify | 53 | 0 | 0 |

`pytest docs -q`：13 passed（汇总复算、单制品一致性、degraded 口径、补丁绑定、CVE 修复前发现保留等）。

### 3.4 环境指纹（未变）

JDK 21.0.12.1（`maven.compiler.release=8`）、Druid 1.2.28、MySQL 8.4.13、PostgreSQL 16.15、
Windows 11 + WSL2 Docker、8 线程（DoS 2 线程）、`injectedRttMs=0.0`。
报告 §2.2 明确这是 **Reference Environment**，不提供可与 Phase B 直接相减的延迟数字。

---

## 4. 仍未关闭的事（不请求豁免，只要求评审确认表述准确）

1. **D-07（P1）**：无显式长度/深度上限，`long-or` 每次都触发 `StackOverflowError`；
   R14 保持开放。报告只主张 fail-open 与上界量化成立，不主张「病态 SQL 已防护」。
2. **D-04（P1）**：p99 未取得稳定结论，本报告不提供生产延迟结论。
3. **未执行**：并发扫描、24h/72h 浸泡、K8s/CFS、止血演练、JDK 8 运行期、生产 shadow 试点。
4. **证据未发布**：`VERSION` 仍为 0.8.3.0，修复未提交；报告签署前只用于内部评审。
5. **D-06 失败态的边界**：A/B 证明修复针对真实泄漏，但不等于生产日志管道端到端已验证。
6. **SEC-DOS 的 PASS 语义**：`bounded` 预算只要求业务不被审计异常打断且上界量化；
   它不覆盖 D-07。若评审认为「有内部异常就不能判 PASS」，请明确指出应改判的预算定义，
   而不是只改结论——当前预算文本在 `nfr-budgets.yaml` 中就是 qualitative。

---

## 5. 本轮请求

请三位专家分别回答：

1. Round 1 的 5 个阻断主题是否已被上述证据**实质**解决？逐项给出 resolved / partially / unresolved。
2. 修订后的 `PASS_WITH_DEFECT` 口径是否消除了「32/32 被读成全部干净」的误导？
3. 以「内部评审用、不对外引用」为前提，报告 v0.2 是否可以 **APPROVED**？
   若仍为 REQUEST_CHANGES，请只列**阻断性**问题（不要重复已披露的未执行项）。
4. 置信度 1–10。

请按既有 schema 输出裁决与结构化意见。
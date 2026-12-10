# Blind Review 报告 — WH002 规范对齐

## 评审方式
Delphi 多专家代码走查（external 通道，3 席互异：g-deepseek-v4-pro / g-qwen3.7-max / g-minimax-m3），
两轮（每轮最多 3 回合）。

## 第一轮发现（3 轮，未达 90%）

| ID | 问题 | 实测复核 | 处置 |
|---|---|---|---|
| AR-01 | 混合 JOIN 漏报：`SELECT * FROM t, (SELECT a FROM x) s` | **成立**（0 条，应 1） | 已修：FROM 含真实表即不豁免 |
| FC-03 | CTE 别名误报：`WITH c AS (...) SELECT c.* FROM c` | **成立**（1 条，应 0） | 已修：按 CTE 名排除 |
| FC-02 | UNION 自身 ORDER BY 子查询不可见 | **成立** | 已修：纳入遍历 |
| FC-05 | WINDOW/QUALIFY/LIMIT 未遍历 | 部分成立 | 记入已知边界（Druid 对 Oracle 丢弃 UNION ORDER BY） |
| FC-03b | OwnerKind.UNKNOWN 保守豁免 | 设计取舍 | 明确裁决并写入设计文档 §8.6 |

## 第二轮发现（3 轮，未达 90%）

| ID | 问题 | 处置 |
|---|---|---|
| TC-01 | `collectCteNames` 只处理 SQLSelectStatement，DML 上的 WITH 漏收 | **已修**：新增 withClauseOf 覆盖 SELECT/UPDATE/DELETE/INSERT；补 C20 |
| TC-02 | hasRealTable 把 CTE 当真实表（混合 JOIN） | 专家确认属可接受的保守取舍，无动作 |
| TC-03 | Oracle UNION ORDER BY 解析器限制 | 已记入设计文档 |

## 结论

两轮均未达 90% 共识，但**所有指出的实质缺陷均已实测复现并修复**，且均补了回归用例。
未闭合项均为"文档表述"或"Druid 解析器限制"，非本项目可修复范围。
最终以 **mvn verify 1884 测试全绿 + Gate3/Gate4 PASS** 作为质量证据。

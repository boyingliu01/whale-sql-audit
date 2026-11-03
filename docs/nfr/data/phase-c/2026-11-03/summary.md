# Phase C 汇总（本地六项）

生成时间：2026-11-03T13:07:04.699566+00:00

被测制品 SHA-256：844afab7938e7a9e0304d19da8aed1cc15903223e2f45694333b9bcc13a00fb5（10 个证据文件，同源）

总体状态：**PASS_WITH_DEFECT**（32/32 断言通过，clean 30，degraded 2：SEC-DOS/long-or@mysql、SEC-DOS/long-or@postgresql）

开放缺陷：D-07（P1，SEC-DOS/long-or，审计解析 StackOverflowError（fail-open），该 SQL 进入审计盲区；R14 不得关闭）

源码绑定：commit `0cf51b9fa3d9840c9bdbc9ca85812120b75c0ed4`（干净工作区，`gitDirty=false`；制品 SHA-256 直接对应此提交）

| 预算 | 判定 | 关键实测 |
|---|---|---|
| SEC-LITERAL-LEAK | PASS | 4 例，失败 0 |
| SEC-CRLF | PASS | 6 例，失败 0 |
| SEC-JMX | PASS | 2 例；offenders=0 |
| SEC-DOS | PASS | 8 例；最大耗时增量 18.2126 ms；最大堆增量 370448 B；审计内部异常 12 次 |
| SEC-CVE | PASS | 扫描 3 个运行时依赖；修复前 1 条（MODERATE）；复扫 0 条；Critical/High 0 |
| MULTIDS（R01/R13） | PASS | 8 例，失败 0 |
| A-EXPLAIN-POOL | PASS | 2 例；最大旁路占比 0.0625；池容量 16；负载后空闲 0 |
| R04-CARDINALITY | PASS | 2 例；模板 20000；上限 1000；最大淘汰 19004；最大堆增量 1926944 B |

## 用例明细

| 库 | 用例 | 判定 | 说明 |
|---|---|---|---|
| mysql | SEC-LITERAL-LEAK/violation | PASS | 违规日志只含指纹/表名，无字面量 |
| mysql | SEC-LITERAL-LEAK/parse | PASS | 解析失败日志已脱敏 |
| mysql | SEC-CRLF/violation | PASS | 违规日志已压平为单行 |
| mysql | SEC-CRLF/parse | PASS | 解析失败日志已压平为单行 |
| mysql | SEC-CRLF/identifier | PASS | 引号标识符中的 CRLF 已压平 |
| mysql | SEC-JMX | PASS | 属性仅含计数与标识 |
| postgresql | SEC-LITERAL-LEAK/violation | PASS | 违规日志只含指纹/表名，无字面量 |
| postgresql | SEC-LITERAL-LEAK/parse | PASS | 解析失败日志已脱敏 |
| postgresql | SEC-CRLF/violation | PASS | 违规日志已压平为单行 |
| postgresql | SEC-CRLF/parse | PASS | 解析失败日志已压平为单行 |
| postgresql | SEC-CRLF/identifier | PASS | 引号标识符中的 CRLF 已压平 |
| postgresql | SEC-JMX | PASS | 属性仅含计数与标识 |
| mysql | SEC-DOS/long-or | PASS（degraded） | 审计器内部异常 6 次（fail-open），业务 SQL 正常返回 |
| mysql | SEC-DOS/deep-nest | PASS | 注入后业务 SQL 正常返回，开销已量化 |
| mysql | SEC-DOS/big-in | PASS | 注入后业务 SQL 正常返回，开销已量化 |
| mysql | SEC-DOS/wide-select | PASS | 注入后业务 SQL 正常返回，开销已量化 |
| postgresql | SEC-DOS/long-or | PASS（degraded） | 审计器内部异常 6 次（fail-open），业务 SQL 正常返回 |
| postgresql | SEC-DOS/deep-nest | PASS | 注入后业务 SQL 正常返回，开销已量化 |
| postgresql | SEC-DOS/big-in | PASS | 注入后业务 SQL 正常返回，开销已量化 |
| postgresql | SEC-DOS/wide-select | PASS | 注入后业务 SQL 正常返回，开销已量化 |
| mysql | MULTIDS/independent-beans | PASS | 三个数据源计数各自为 1 |
| mysql | MULTIDS/destroy-isolation | PASS | 被销毁数据源的 MBean 已注销，其余仍在 |
| mysql | MULTIDS/duplicate-id | PASS | 后注册方告警并降级，JMX 只保留先注册方（计数不合并） |
| mysql | MULTIDS/residual | PASS | 线程与 MBean 均已回收 |
| postgresql | MULTIDS/independent-beans | PASS | 三个数据源计数各自为 1 |
| postgresql | MULTIDS/destroy-isolation | PASS | 被销毁数据源的 MBean 已注销，其余仍在 |
| postgresql | MULTIDS/duplicate-id | PASS | 后注册方告警并降级，JMX 只保留先注册方（计数不合并） |
| postgresql | MULTIDS/residual | PASS | 线程与 MBean 均已回收 |
| mysql | A-EXPLAIN-POOL | PASS | 旁路连接占比在预算内，负载停止后池空闲为 0 |
| postgresql | A-EXPLAIN-POOL | PASS | 旁路连接占比在预算内，负载停止后池空闲为 0 |
| mysql | R04/cardinality | PASS | 缓存按上限淘汰，堆增量在预算内 |
| postgresql | R04/cardinality | PASS | 缓存按上限淘汰，堆增量在预算内 |

> degraded = 断言通过、但审计器自身出现内部异常（fail-open）。它不计入 clean pass，也不改变开放缺陷清单。

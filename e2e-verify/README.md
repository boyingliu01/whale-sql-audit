# E2E 验证程序

真实运行时的端到端验证：把 whaleAudit 装进一个「像真实业务」的最小 Java 应用，
用真实的 Druid 连接池、真实的 DAO、真实的 SQL 跑一遍，看它到底能不能用。

## 它验证什么

| 阶段 | 验证内容 | 期望 |
|---|---|---|
| 一、规则命中 | WH001–WH008 逐条用真实 SQL 触发（baseline 模式） | 全部放行，**且每条规则都在 `whale.audit.violation` 日志里出现** |
| 二、阻断能力 | WH001 提升到 `enforced` 后重跑 | 无 WHERE 的 UPDATE/DELETE 被真实拦截（`vendorCode=93001`） |
| 三、合规对照 | 按主键查询 / 更新 | 零告警、零阻断（**无误报**） |
| 四、执行计划采集 | 同一 SQL 重复 15 次越过采样阈值，读 JMX | `Sampled > 0` 且 `Succeeded > 0`（**链路真通**） |
| 五、例外豁免 | 配 `appName` + 运行时台账，WH001 UPDATE 命中四元组、DELETE 未命中 | 命中者**放行** + `whale.audit.waived` 留痕 + `ExemptionHits>0` 且**不计正常违规**；未命中者**仍阻断** |

退出码即结论：**0 = 全部符合期望，1 = 至少一条不符**。脚本和 CI 直接看退出码，
不必解析日志。

共 21 条断言（16 条 SQL 放行/阻断用例 + 5 条规则命中/计划采集/豁免指标断言）。

### 为什么断言的是「规则命中」，而不只是「SQL 放行」

「SQL 放行」只说明语句跑通了，不说明规则看见了它。开发本程序时踩过一次：
把 WH004 的样本从字面量 `LIKE '%...%'` 改成参数化 `LIKE ?` 之后，规则按设计
**不判占位符**（绑定变量的值不参与静态检查），于是那条用例照旧显示「放行」、
整体结果显示「通过」——但 WH004 一次都没命中，样本已经失效了却没人发现。

因此本程序挂了一个 logback appender 捕获 `whale.audit.violation`，从
`ruleId=WHxxx` 里提取实际命中的规则集合，逐条核对。少任何一条都会失败并
指名道姓报出来。**这条断言比「放行/阻断」更接近真正的验证。**

> 顺带一个坑：日志实现必须显式声明，否则 SLF4J 找不到 binder 会静默退化成
> NOP logger，程序一路「全部放行」却零告警——假绿比报错更危险。本项目用
> logback（需要它可编程挂 appender），并在 `src/main/resources/logback.xml`
> 里把 `whale.audit` 的级别配死。

## 为什么需要它（与单元测试的分工）

单元测试跑在最小化夹具上，断言「某个方法返回什么」。mock 掉的东西包括
Druid filter 链、JMX 注册、异步旁路线程——而这些恰恰是最容易装错的地方。

本程序把这些全部换成真实对象：

- 真实的 `DruidDataSource` + `setFilters("whaleAudit")` 短名挂载（走
  `META-INF/druid-filter.properties` 的注册路径，不是直接 `new`）
- 真实的 JMX 指标读取（`whale.audit:type=PlanMetrics`）
- 真实的异步采集线程与队列

它验证的是**「整个组件装进一个应用后还对不对」**，这是单元测试结构上答不了的。

> 这不是单元测试的替代品。core 的 1269 个单元测试仍然是主要防线；
> 本程序是最后一道「装起来看看」的检查。

## 怎么跑

```bash
# 在仓库根目录
mvn -q package -DskipTests
java -jar e2e-verify/target/whaleaudit-e2e-verify-0.7.0-jar-with-dependencies.jar
echo "exit=$?"
```

或只构建并运行这一个模块：

```bash
mvn -q -pl e2e-verify -am package -DskipTests
java -jar e2e-verify/target/whaleaudit-e2e-verify-0.7.0-jar-with-dependencies.jar
```

不需要外部数据库：默认用 H2（`MODE=MySQL`）内存库。

## HikariCP explicit wrapper

The e2e module also contains an opt-in real-database smoke test of the explicit `HikariAuditDataSource.wrap(DataSource, Properties)` integration. HikariCP 4.0.3 is test-only here; MySQL and PostgreSQL JDBC drivers are provided by the operator at test runtime. The tests use only an ordinary `SELECT 1` plus a blocked SQL template, so no test table or write permission is needed.

```bash
# Set URLs and optional credentials through the environment; never commit credentials.
WHALEAUDIT_HIKARI_MYSQL_URL='jdbc:mysql://127.0.0.1:3306/database' \
WHALEAUDIT_HIKARI_MYSQL_USER='user' WHALEAUDIT_HIKARI_MYSQL_PASSWORD='...' \
WHALEAUDIT_HIKARI_PG_URL='jdbc:postgresql://127.0.0.1:5432/database' \
WHALEAUDIT_HIKARI_PG_USER='user' WHALEAUDIT_HIKARI_PG_PASSWORD='...' \
mvn -pl e2e-verify -am -Dtest=HikariRealDatabaseIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false test
```

Each database test is skipped when its URL is absent; a skipped test is not evidence of a real-database pass. The test asserts a live audited borrow, a `WA001`/93001 block, and that closing the audit wrapper leaves the Hikari pool usable. Supply the matching JDBC driver on the test classpath when running against real databases.

## ⚠️ 它验证不了什么



**真实 MySQL 上的执行计划判定。** 这是刻意说明的边界，不是遗漏：

H2 的 `EXPLAIN` 返回单列 `PLAN` 文本树，MySQL 返回 `id/select_type/table/type/
key/rows/Extra` 多列表格。两者不是同一套格式，所以本程序在 H2 上能做到的只有：

- 证明采集链路端到端连通（`Sampled > 0`）
- 证明缺列时**诚实降级**为 `UNKNOWN` 而不是假装 `EFFECTIVE`

**它无法证明**「这条 SQL 在真实 MySQL 上索引到底有没有走」——那需要真机数据。
相应地，**WH009（全表扫描）在 H2 上结构上命中不了**，因为 H2 产不出 `type=ALL`。

补齐这一层请按 [`../docs/验证清单-真实MySQL-2026-10-22.md`](../docs/验证清单-真实MySQL-2026-10-22.md)
在真实 MySQL 上人工执行。

## 目录

```
e2e-verify/
├── pom.xml
├── src/main/resources/
│   └── logback.xml            # 把 whale.audit 的告警打到控制台（配置缺失会静默假绿）
└── src/main/java/demo/
    ├── VerifyMain.java        # 入口：建数据源、跑五个阶段、断言、决定退出码
    ├── ViolationCapture.java  # 挂 appender 捕获违规日志，提取实际命中的规则 ID
    ├── WaivedCapture.java     # 挂 appender 捕获 whale.audit.waived 留痕，提取被豁免的规则 ID
    └── OrderDao.java          # 「业务 DAO」：刻意模仿真实项目里的不规范 SQL 写法
```

`OrderDao` 里的每条方法都对应一条规则，方法上方的注释标了预期的规则命中。
把它当成「反例集」读也成立：这里列出的写法就是 whaleAudit 想拦住的东西。

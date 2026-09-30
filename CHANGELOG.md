# Changelog

All notable changes to whaleAudit will be documented in this file.

## [0.1.0.0] - 2026-09-30

### Added
- whaleaudit-core: Druid 连接池自定义审计 Filter（17 类回调全覆盖，多语句逐条处理）
- WH001-008 八条 AST 规则（无WHERE DML / 裸SELECT* / JOIN缺ON / LIKE前置通配符 / 深分页含Oracle变体 / 函数包裹列 / IN子查询 / OR条件默认off），80+ 回归用例集（Druid 升级必跑）
- 配置体系：三级覆盖（classpath ← 外部文件 ← JDBC 参数）、热加载、非法值 fail-fast
- G1 环境感知 fail-closed：env=prod 强制 shadow、显式 prod+shadow=false 拒绝启动、parseFail BLOCK 路径同受 isBlockingEffective 守卫
- 缓存：正缓存 LRU 有界（键=dbType|druid版本|configVersion|参数化指纹，版本仅内容变化时递增）、负缓存 SHA-256+TTL、限流窗口表有界（LRU 淘汰计数）
- 可观测性：JMX 指标（ObjectName 带 ds 标识）、5min 汇总日志（可关）、parse-fail 率 5% 阈值告警、未知 AST 节点计数（G4）
- 违规上报：专用 logger 隔离、首见详报 + 5min 窗口限流、error 阻断 vendorCode=93001/SQLState=WA001
- dbType 探测降级链（版本查询 → DatabaseMetaData → 仅日志），首连触发、探测 SQL 跳过自审计
- whaleaudit-demo: Spring Boot 2.7 + H2 四场景断言 harness（warn 字段 / error 阻断 / 解析失败放行 / 配置覆盖），CI 可跑
- README：接入 Quick Start、覆盖范围矩阵（G2）、规则归属矩阵（G3）、安全边界声明（G5）、配置参考与上线三阶段节奏
- 测试：core 308 + demo 1 全绿；jacoco 行覆盖 83.6%

### Notes
- 设计经 delphi 三专家 3 轮评审（内部）+ 外部共识评审注入（G1-G5）全对齐
- WH001 归属 wall 拦截为主、WH001=warn 观测（G3 归属矩阵）；whaleAudit 是形态门禁，非值级注入防护（G5）

# D-07 两库复测（2026-12-12）

> 目的：满足 issue #50 关闭判据 3「`SEC-DOS/long-or` 在两库上从 degraded 变为 clean pass
> （`auditInternalErrors=0`）」。
>
> 本条**只做判据 3**。判据 5（重跑 Phase C 六项并更新 `summary.json`）未执行——
> 那需要完整的 Phase C 工具链与真库夹具，超出本轮范围。

## 环境

| 项 | 值 |
|---|---|
| 数据库 | **MySQL 8.4.13**、**PostgreSQL 16.15** |
| 来源 | 仓库自带 `scripts/nfr/bench-kit/docker-compose.yml`（`wa-verify` 项目） |
| 宿主 | WSL2，Docker |
| xp-gate | v0.41.126（与本条无关，仅记录） |

数据库用仓库自己声明的拓扑启动，**没有使用机器上其他项目的容器**：

```bash
cd scripts/nfr/bench-kit
docker compose -p wa-verify -f docker-compose.yml -f /tmp/override-ports.yml up -d mysql postgres
# override 仅改端口（13306 / 15432），因为默认 3306 被其他服务占用
# 探针源码见同目录 D07E2E.java

# override 文件内容（注意：`!override` 是 Docker Compose 扩展标签，
# 标准 YAML 解析器不认识，所以它只作为代码块记录在这里而不入库存成 .yml：
cat > /tmp/override-ports.yml <<'YAML'
services:
  mysql:
    ports: !override
      - "13306:3306"
  postgres:
    ports: !override
      - "15432:5432"
  toxiproxy:
    ports: !override
      - "18474:8474"
      - "23306:13306"
YAML
```

## 用例

与 Phase C 的 `SEC-DOS/long-or` 同形态：20,000 个 `OR` 项的单条 SELECT。

```sql
SELECT count(*) FROM t_d07 WHERE 1=1 OR id=0 OR id=1 ... OR id=19999
```

实测字节数 **228,926**（Phase C 原始记录是 268,931 B；差异来自表名与列名不同，
两者都远超项数阈值 10,000，判定路径一致）。

## 结果

| 库 | 业务 SQL | 耗时 | `InternalErrorCount` | `OversizeSkipCount` | 判定 |
|---|---|---|---|---|---|
| MySQL 8.4.13 | ✅ 正常返回 | 852 ms | **0** | 1 | **clean pass** |
| PostgreSQL 16.15 | ✅ 正常返回 | 1033 ms | **0** | 1 | **clean pass** |

对照 Phase C 原始记录（`dos-mysql.json` / `dos-postgresql.json`）：
当时每库 6 次执行中 **5 次** `auditInternalErrors` 增长（degraded），
现在 **0 次**，且 `OversizeSkipCount=1` 说明防护层确实接手了这次解析。

## 关键点：为什么这算 clean 而不是「跳过了所以干净」

`OversizeSkipCount=1` 是**必要条件**——它证明这道 SQL 是被**解析前预检**拦下的，
而不是根本没走到审计。若该计数为 0，就说明 SQL 压根没进审计路径，
那"0 错误"没有意义。

这也是本条与「用 ASCII 路径规避 JaCoCo 问题」那类做法的区别：
这里不是绕开问题，是**问题被正确地拦在了解析器之前**。

## 复现

```bash
# 1. 起库
cd scripts/nfr/bench-kit
docker compose -p wa-verify -f docker-compose.yml -f /tmp/override-ports.yml up -d

# 2. 编译并运行探针（源码见提交记录）
javac -cp <core classes>:<druid>:<slf4j>:<logback>:<jdbc drivers> -d /tmp/d07e D07E2E.java
java  -cp /tmp/d07e:<同上> D07E2E mysql
java  -cp /tmp/d07e:<同上> D07E2E postgresql
```

探针读的是 JMX `whale.audit:type=Metrics,*` 上的 `InternalErrorCount` 与 `OversizeSkipCount`，
与 Phase C 脚本读的是同一组指标名。

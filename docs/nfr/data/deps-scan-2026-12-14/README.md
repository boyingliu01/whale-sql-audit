# 依赖漏洞扫描扩展（issue #56 判据 5 的一部分）

> 方法：OSV API（`querybatch`），按**模块分别扫 runtime（compile）依赖**。
> 数据：`osv-by-module.json`、`osv-all.json`、`severity.json`

## 为什么要按模块分

原记录只扫了 **3 个 runtime 依赖**（`druid` / `commons-lang3` / `slf4j`），
Critical/High 为 0。那个结论**对产品核心是对的**，但它没说清范围。

按模块分开扫之后，结论更精确：

| 模块 | 性质 | runtime 依赖 | 有漏洞 |
|---|---|---|---|
| **`whaleaudit-core`** | **产品核心（接入方实际引入的）** | 3 | **0** ✅ |
| `whaleaudit-demo` | 演示应用（Spring Boot） | 22 | **9** |
| `e2e-verify` | 测试 | 5 | 1 |
| `whaleaudit-bench` | 压测工具 | 9 | 1 |

**产品核心零漏洞**——这是接入方关心的数字。

## demo 模块的 9 个有问题依赖

| 依赖 | 版本 | 最高严重性 | 代表 issue |
|---|---|---|---|
| `org.yaml:snakeyaml` | 1.30 | **HIGH** | GHSA-3mc7-4q67-w48m（无控资源消耗） |
| `spring-expression` | 5.3.31 | **HIGH** | GHSA-r5w3-xv2f-j59q（SpEL 算法 DoS） |
| `spring-context` | 5.3.31 | MODERATE | GHSA-9cmq-m9j5-mvww（DoS） |
| `spring-core` | 5.3.31 | MODERATE | GHSA-4wp7-92pw-q264 等 |
| `spring-boot` / `-autoconfigure` | 2.7.18 | MODERATE | |
| `log4j-api` | 2.17.2 | MODERATE | GHSA-qv9r-c865-cp47 |
| `logback-core` | 1.2.12 | MODERATE | GHSA-25qh-j22f-pwp8 |
| `assertj-core` | 3.25.3 | — | 测试库 |

## 风险怎么判

**这不是产品漏洞**，但也不是"可以忽略"：

1. **`whaleaudit-core` 不传递这些依赖**——接入方引入 core 不会带入 Spring；
2. 但 `whaleaudit-demo` 是**对外演示应用**，如果按 README 跑起来给人看，它就跑着
   一个含 2 条 HIGH 的 Spring Boot 2.7.18；
3. `e2e-verify` / `bench` 的 `logback-core` 只在测试/压测时加载。

## 建议（未执行，需决策）

| 对象 | 建议 |
|---|---|
| `whaleaudit-core` | 维持：0 漏洞，无动作 |
| `whaleaudit-demo` | **升级 Spring Boot 到 3.x 或至少 2.7 的最新补丁版**——但 Spring Boot 3 要求 JDK 17+，与 `maven.compiler.release=8` 冲突，需评估 |
| `e2e-verify` / `bench` | 升级 `logback-core` 到 1.3.x（低风险，纯测试链） |

**我没有直接改依赖版本**：升级 Spring Boot 是产品行为变更（可能影响 demo 的
自动配置行为），按 issue #56 的口径「升级属产品行为变更，需单独评审」。

## 仍未覆盖

issue 判据 5 还要求：**镜像层 Trivy + 接入方传递依赖**。

- **镜像层**：本仓不构建 Docker 镜像（`docker-compose.yml` 只是起数据库），无镜像可扫；
- **接入方传递依赖**：需要接入方提供他们的 POM，本仓无法代劳；
- ~~全量 SBOM~~：**已生成**，见 `sbom.json`（CycloneDX 1.6，38 个组件）。

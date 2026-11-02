# L0 发布门禁

目的只有一个：**证明生产发布制品里没有 whaleAudit**。

它是 fail-closed 的：六项检查全部 `PASS` 才返回 0；缺证据、工具缺失、无法判定都算失败。
脚本没有 `--skip`，因为「跳过一项」等于放弃这层保证。

适用范围：接入 whaleAudit 的业务工程。`whaleAudit` 自身仓库用同一套脚本做反向自测，
证明门禁不是「永远返回绿」。

---

## 1. 快速开始

```bash
# 门禁自身是否可信（每次修改脚本后必跑）
bash scripts/release-gate/tests/selftest.sh

# 对一次真实发布执行门禁
bash scripts/release-gate/check-l0.sh \
  --project-root . \
  --dep-tree        target/l0/dep-tree.txt \
  --artifact        target/app.jar \
  --image-tar       target/image-prod.tar \
  --filters-file    target/l0/effective-config.properties \
  --startup-log     target/l0/startup-prod.log \
  --thread-dump     target/l0/thread-dump.txt \
  --jmx-list        target/l0/jmx-mbeans.txt \
  --sbom-prod       target/l0/sbom-prod.json \
  --sbom-dev        target/l0/sbom-dev.json \
  --json            target/l0/l0-result.json
```

退出码：`0` 通过；`1` 失败（含缺证据）；`2` 命令行参数错误。

---

## 2. 六项检查与证据生成

### 2.1 `L0-DEP-TREE`：依赖树不含组件

```bash
mvn -Pprod dependency:tree \
    -DoutputFile=target/l0/dep-tree.txt \
    -DappendOutput=false
```

- 必须是**发布所用 profile** 的依赖树，不是默认 profile。
- Gradle 工程：`gradle -q dependencies --configuration runtimeClasspath > dep-tree.txt`。
- 命中 `whaleaudit`（大小写不敏感）即失败。

### 2.2 `L0-ARTIFACT`：制品 / 镜像层不含组件

制品可以是 `.jar`、`.war`、`.zip`、`.tar` 或解包目录：

```bash
# Spring Boot fat jar
--artifact target/app.jar

# 解包目录（K8s 镜像里 COPY 进去的 app 目录）
--artifact target/app-extracted/

# 容器镜像
docker save registry.example.com/app:prod -o target/image-prod.tar
--image-tar target/image-prod.tar
```

- `jar/war/zip` 用 `unzip -Z1` 展开；没有 `unzip` 时退到 `jar tf`。
- 镜像 tar 逐层展开 `layer.tar` 后扫描。
- **OCI 布局**（`blobs/sha256/...`，containerd image store 的默认产物）目前识别不到层，
  门禁会直接 `MISSING` 失败，而不是当作「没扫到」。遇到时要么用传统 `docker save`
  格式，要么同时提供制品扫描（门禁取所有证据的并集，任一命中即失败）。
- 命中 `whaleaudit`（含 `WhaleAuditFilter.class`）即失败。

### 2.3 `L0-FILTERS`：生效配置不含 `whaleAudit`

证据文件是**生效配置快照**，不是源码里的默认配置。生成方式任选其一，但必须来自
与发布制品相同的配置摘要（同一 ConfigMap / 同一镜像 tag / 同一 profile）：

```properties
# target/l0/effective-config.properties
druid.filters=stat,wall
```

可用的生成方式：

1. 发布前用同一个 prod 镜像启动一次验证容器，读取
   `DruidDataSource.getProxyFilters()` 的名称并写成 `druid.filters=...`；
2. 从实际部署清单（Deployment env / ConfigMap / application-prod.yml）提取
   `druid.filters`，并记录清单的 SHA-256；
3. 若应用启动时会打印 effective filters，直接截取该行。

注意：

- 快照里**必须出现** `filters` 或 `druid.filters` 键；没有这个键说明证据不完整，
  门禁按 `MISSING` 失败。
- 注释行里的 `whaleAudit` 不会误报；只匹配真正的配置键。

### 2.4 `L0-STARTUP-LOG`：启动日志无组件痕迹

```bash
kubectl logs deploy/app -c app --tail=-1 > target/l0/startup-prod.log
```

- 日志必须非空。
- 命中 `whaleaudit` / `whale.audit` / `whale-audit` 即失败（大小写不敏感）。
- 如果日志里只是配置项名字（未真正加载），也按失败处理：先排除误报，再回归。

### 2.5 `L0-RUNTIME`：无线程 / MBean 残值

```bash
# 线程（必须完整转储，不要只 grep 组件线程）
jcmd <pid> Thread.print > target/l0/thread-dump.txt

# MBean：用任意 JMX 客户端导出完整 ObjectName 列表
# 例：jmxterm / Arthas / 自写 Attach API 工具
# 期望格式（一行一个）：
#   java.lang:type=Memory
#   java.lang:type=Runtime
#   ...
```

- 两个文件都必须非空。MBean 列表**不能只查 `whale.audit:*`**，否则空文件
  无法区分「没有组件」与「没查」。
- 线程转储命中 `whale-audit-` / `WhaleAuditFilter` 即失败。
- MBean 列表命中 `whale.audit:` / `whaleaudit` 即失败。

### 2.6 `L0-SBOM`：prod 与 dev 的 SBOM 必须不同

```bash
# Maven（在 prod / dev 两个 profile 下各生成一次）
mvn -Pprod org.cyclonedx:cyclonedx-maven-plugin:makeAggregateBom \
    -DoutputName=sbom-prod -DoutputDirectory=target/l0
mvn -Pdev  org.cyclonedx:cyclonedx-maven-plugin:makeAggregateBom \
    -DoutputName=sbom-dev  -DoutputDirectory=target/l0
```

- prod SBOM **不得**含 `whaleaudit`。
- dev SBOM **必须**含 `whaleaudit`。否则说明 dev 对照组根本没装上组件，
  「prod 没有」就无法证明配置生效，整份证据无效。
- CycloneDX JSON/XML、SPDX 均可（按文本匹配组件名）。

---

## 3. CI 接入

门禁要放在**发布流水线**里，且必须在制品构建完成、prod 环境冒烟启动之后执行：

```
build(prod) ──► sbom(prod) ──► deploy staging(prod profile) ──► collect evidence
                    │                                              │
build(dev) ──► sbom(dev) ─────────────────────────────────────────┤
                                                                   ▼
                                                          check-l0.sh ──► 0 才允许发布
```

GitHub Actions 片段：

```yaml
- name: L0 release gate
  run: |
    bash scripts/release-gate/check-l0.sh \
      --project-root . \
      --dep-tree target/l0/dep-tree.txt \
      --artifact target/app.jar \
      --filters-file target/l0/effective-config.properties \
      --startup-log target/l0/startup-prod.log \
      --thread-dump target/l0/thread-dump.txt \
      --jmx-list target/l0/jmx-mbeans.txt \
      --sbom-prod target/l0/sbom-prod.json \
      --sbom-dev target/l0/sbom-dev.json \
      --json target/l0/l0-result.json
```

把 `l0-result.json` 与原始证据一起归档，作为发布记录的一部分。

门禁脚本自身的变更必须跑 `selftest.sh`；自测不通过时不得更新门禁版本。

---

## 4. 依赖与兼容性

- bash（Git Bash / Linux Bash 均可）、`grep`、`find`、`tar`。
- 扫描 jar 需要 `unzip` 或 `jar` 之一；两者都没有时门禁失败（不会静默放行）。
- 脚本使用 LF 换行。Windows 检出时请确保 `.gitattributes` 未把 `*.sh` 转成 CRLF，
  否则 shebang 会失效；用 `bash script.sh` 调用可绕开，但不建议依赖。
- 不依赖 Docker：镜像扫描吃的是 `docker save` 的 tar，门禁本身不需要 Docker daemon。

---

## 5. 与 L2 兜底的关系

L0 通过 = 生产制品里没有组件，**不产生任何运行时开销**。

如果流程失误导致 L0 被绕过、组件进入了生产，则由 L2 兜底：
`env=prod` 强制 `shadow=true`，只记录不阻断；性能预算见
[`docs/nfr/nfr-budgets.yaml`](../../docs/nfr/nfr-budgets.yaml) 的 `L2-TPS-DROP`
（硬上限 5%，目标 ≤2%）。

L0 是主保证，L2 是事故兜底。两者都必须有可执行证据，不能互相替代。

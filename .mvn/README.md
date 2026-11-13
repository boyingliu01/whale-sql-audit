# `.mvn/jvm.config` 说明

本目录只有 `jvm.config` 一个文件——它是 Maven 的构建期 JVM 参数清单。
**本文件（`README.md`）承载它的设计说明；`jvm.config` 本身必须只含 JVM 参数。**

---

## 1. 硬约束：`jvm.config` 里不能写注释

Maven 的两个启动器都把 `jvm.config` **逐行原样**当成 JVM 参数，不做任何注释解析：

| 启动器 | 行为 | 后果 |
|---|---|---|
| `bin/mvn`（Unix / macOS / Git Bash） | `concat_lines()` 用 `tr -s '\r\n' '  '` 把整个文件压成一行塞进 `MAVEN_OPTS` | `#` 开头的那一行成为 JVM 的第一个非选项参数，被当作**主类名** |
| `bin/mvn.cmd`（Windows） | `for /F` 逐行追加到 `JVM_CONFIG_MAVEN_PROPS` | 同上 |

实测症状（两者一致）：

```
错误: 找不到或无法加载主类 #
原因: java.lang.ClassNotFoundException: #
```

也就是说，**一旦在本文件里写下 `#` 开头的注释，任何开发者的任何一条 `mvn` 命令都会立刻失败**——
不是构建失败，是 Maven 根本起不来（`mvn -v` 同样失败）。

这不是理论风险：本仓库在 2026-11-02 的提交 `0f13a9f` 中引入过带注释的 `jvm.config`，
导致 `mvn` 全面不可用，直到同日的修复提交才恢复。
修复方式是把注释整体迁到本文件，`jvm.config` 只留参数。

**因此：任何时候想给 `jvm.config` 加说明，都写到这里，不要写进 `jvm.config`。**

机器守卫：`whaleaudit-core/src/test/java/io/github/boyingliu01/whaleaudit/gate/JvmConfigGuardTest.java`
断言 `jvm.config` 的每一非空行都以 `-` 开头（参数形态），注释行会让它变红。

---

## 2. 为什么必须固定 UTF-8

本仓库的模块名含中文（`whaleAudit E2E 验证程序`），
而 JDK 在 zh_CN Windows 上把 `System.out` 的编码设为 `native.encoding`（GBK），
与 `file.encoding`（UTF-8）不是一回事。后果是 Maven 的控制台输出里
中文模块名是非法 UTF-8 字节，下游按 UTF-8 解析它的工具（GNU awk 在
C.UTF-8 locale 下的正则匹配）会静默失配，把 reactor 摘要里的 `[jar]`
误当成 javac 的 `-Xlint` 类别，产出「代码有 lint 告警」的假结论。

同时固定 `file.encoding` 消除了另一处同类问题：maven-compiler-plugin 的
status 文件（`target/maven-status/**`）按默认编码写入、按默认编码读回，
编码随环境漂移时会报 `Error reading old mojo status`。

## 3. 为什么 JDK 8 与 9+ 的属性名要都写

JDK 8 的属性名与 9+ 不同：8 上 `stdout.encoding` / `stderr.encoding` 不存在，
只有 `sun.stdout.encoding` / `sun.stderr.encoding`。少了这两行，
在 JDK 8 上构建时控制台输出仍是 GBK，上面那个「[jar] 被当成 lint 类别」
的假结论会重新出现。两套属性名都写上，未被识别的会被 JDK 静默忽略。

## 4. 已知局限（上游缺陷，本仓只是绕过）

`System.out` 的编码由 JDK 内部的 `System.initPhase1` 依据 `sun.stdout.encoding`
决定，优先级高于 `-Dstdout.encoding`；未显式指定 `sun.stdout.encoding` 时，
JDK 8 会退回 `native.encoding`。

该缺陷已登记为上游 issue（xp-gate `#701`）。上游修复前，本仓只能以本文件兜底，
**不能声称「彻底解决」**。

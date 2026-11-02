# L0 门禁制品清单（gate-app.jar 不入库）

Phase B 的 L0 门禁实跑（`bash scripts/release-gate/fixtures/run-real-gate.sh`）会在
`consumer-app/target/` 重新构建两个 Spring Boot fat jar，并拷贝到本目录的 `dev/` 与 `prod/`
作为证据。fat jar 里打包的是 whaleaudit-core 与其传递依赖（约 9–10MB 二进制），
**不入版本库**：git 历史里存二进制无法删除、且可由源码重建，入库只会让仓库永久膨胀。
门禁结论的可追溯性由下面三项承担：制品 SHA-256、依赖树/SBOM 文本、门禁原始日志。
原始日志同样**不入库**（原因见文末），三份文本的 SHA-256 与字节数登记在下表；
逐条判定结果的机器可读版本 `l0-result.json` / `l0-negative-result.json` / `summary.txt`
照常入库，本目录的结论完整性不依赖这三份日志。

| 制品 | 用途 | 字节数 | SHA-256 |
|---|---|---|---|
| `prod/gate-app.jar` | 样本工程 `mvn -Pprod package`（不引 whaleaudit-core）→ L0 正向证据，门禁退出 0 / 6/6 PASS | 8955128 | `eea412f918d10a78acad3a316200541b30b81bb928e9b95cc0359e494cd162a2` |
| `dev/gate-app.jar` | 同一工程 `mvn -Pdev package`（引入组件并挂 Filter）→ 反向证据源，冒充 prod 时门禁退出 1 / 6/6 FAIL | 9910984 | `e941e03d4f04bc20fa2ccfac78366adbb10a9b520cb0cf0d80502bdc13c010c7` |
| `gate-positive.log` | 正向实跑的控制台原文（横幅 + 6 条 PASS + 结论） | 745 | `669ee485c367acb29b48efb4f666e49d8d1925158854ee012e559f08791dfbdc` |
| `gate-negative.log` | 反向实跑（dev 制品冒充 prod）的控制台原文，6 条 FAIL | 1083 | `ace9ddf409492f48b832c5e3ef8506539d0218774085fa121a461a9067ddbe97` |
| `gate-selftest.log` | 门禁反向自测（注入故障后必须报错）的控制台原文 | 2107 | `0c9e02088d60fc7282887f6e04f8ce673a157fbe4104902942d9e6263fd2f8ce` |

`scripts/release-gate/fixtures/consumer-app/target/gate-app.jar` 与 `dev/` 同哈希、
`original-gate-app.jar` 与 `prod/` 同哈希（`target/` 本身已被 `.gitignore` 排除）。

## 复现方式

前置：JDK 17 + Maven、本地仓库已 `install` whaleaudit-core:0.8.2、bench MySQL 实例在
`127.0.0.1:3308`（样本工程启动时要真实连库，见 `run-real-gate.sh` §前置）。

```bash
bash scripts/release-gate/fixtures/run-real-gate.sh
sha256sum scripts/release-gate/fixtures/consumer-app/target/gate-app.jar   # 应等于上表 dev 行
```

注意该脚本会 `rm -rf` 本证据目录后重新生成全部文件（含本清单以外的日志与 JSON），
所以复现前先把本目录归档或确认 HEAD 版本已入库。

若复现出的哈希与本表不一致，说明依赖快照或构建环境变了：以本表为准做比对，
并在报告 §2.1 登记差异，不要静默替换。

## 为什么 `gate-*.log` 也不入库

门禁工具在控制台原文里用连续等号做横幅分隔线，而仓库的 xp-gate 文件卫生检查把行首的
`=======` 一律当作未解决的合并冲突标记并阻断提交——这是检查器的误判（原文里没有任何冲突
标记），但绕过它只有两条路：改门禁工具的横幅后重跑，或改这三份已归档文本。前者会 `rm -rf`
本证据目录重生成全部文件、连带换掉两个 fat jar 的哈希（Spring Boot 重打包不保证可复现），
等于用"修一个误判"的名义重写已经过评审的证据；后者是直接篡改原始日志。两者都比重放这三份
控制台文本的代价大，所以选择让它们留在本地、把哈希登记在本表。

需要核对原文时：按上面「复现方式」跑一次 `run-real-gate.sh`，比对逐条判定与结论行；
时间戳与 jar 哈希按本表说明单独核对。

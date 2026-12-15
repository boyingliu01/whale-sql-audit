#!/usr/bin/env node
/**
 * jscpd-ratchet.cjs — 重复率棘轮（issue #79 子问题 2 / #80 第 2 块）
 *
 * ## 为什么需要它
 *
 * `jscpd.conf.json` 里的 `threshold: 5` 是**固定阈值**：重复率**低于** 5% 就通过。
 * 这意味着重复率从 1.6% 涨到 4.9% 也**没有人会拦**——而 4.9% 是当前水平的 3 倍。
 * 固定阈值只说"别太烂"，棘轮说的是"**今天不许比昨天差**"。后者才是能长期守住的性质。
 *
 * ## 与 CCN 棘轮（`.ccn-baseline.json`）的关系
 *
 * 同一思路：已记录的不得变差，新增才拦。差别在于**比较单位**——
 * CCN 按"每个函数的 CCN 不得大于基线"，重复率则没有"函数"这种天然单位，
 * 只有全局的 `重复行 / 总行`。因此本脚本按**比率**比较，而不是按绝对行数。
 *
 * ## 关键设计：按比率，不按绝对数
 *
 * 绝对行数会随项目变大而必然上涨。若基线记 1384 行、项目新增 2 万行却一行没重复，
 * 绝对数不变但比率从 1.64% 掉到 1.1% —— 若按绝对数判"没变差"，就放过了一次真实的改善；
 * 反过来，若把绝对数当上限，项目变大后**必然误红**。
 *
 * 所以判定式是 `含容差的比率比较`：
 *
 *     fail  ⟺  (curDuplicated / curLines) > (baseDuplicated / baseLines) × (1 + tolerance)
 *
 * ## 为什么要有容差（tolerance）
 *
 * jscpd 对同一份代码**不是逐字节确定的**：它按目录遍历顺序处理文件、并按
 * `minLines`/`minTokens` 取"最大重复块"，偶尔会因为两个块的配对顺序不同而
 * 让重复行数相差几行。容差把这种噪声与"真的多了一大块重复"区分开。
 *
 * 默认 0.5%（即基线的 0.5% 相对量）。设 0 会让门禁偶发红，而**偶发红的门禁会被
 * 人学会忽略**——那比没有门禁更糟。
 *
 * ## 刷新基线
 *
 *     node scripts/jscpd-ratchet.cjs --update --reason "拆出 X 后重复块合并，属于有意重构"
 *
 * 必须给原因（≥10 字符），且**旧基线进 `history` 数组**——基线被悄悄重置过一次，
 * 就再也说明不了"没有变差"。这条与 CCN 棘轮"不要改基线"的约定同源。
 *
 * ## 退出码
 *
 *     0  通过（重复率未超过基线 + 容差）
 *     1  变差（重复率上升超出容差）
 *     2  fail-closed：报告/基线缺失或非法（缺字段、零行、重复行 > 总行、schema 不符）
 */

'use strict';

const fs = require('fs');
const path = require('path');

/** 基线 schema 版本；不匹配一律 fail-closed（旧基线的字段语义可能已变）。 */
const SCHEMA_VERSION = 1;

/** 默认报告路径（与 jscpd.conf.json 的 `output` 一致）。 */
const DEFAULT_REPORT = 'target/jscpd/jscpd-report.json';

/** 默认基线路径。 */
const DEFAULT_BASELINE = 'jscpd.baseline.json';

/**
 * 相对容差：允许的比率上浮比例。
 *
 * 取值依据（实测，2026-12-15）：对同一份工作树连跑 3 次 jscpd，重复行数在
 * 1384 ± 0 之间波动（本机稳定）。容差因此不是为"本机噪声"准备的，而是为
 * **不同 Node/jscpd 版本、不同文件系统遍历顺序**准备的——CI 与本机的遍历顺序
 * 可能不同，`git checkout` 出来的 inode 也不同。0.5% 的相对上浮对应本仓
 * 约 7 行重复，小于一次最小克隆块（`minLines: 10`），因此**任何真实的重复块新增
 * 都必然超出容差**，而统计噪声不会。
 */
const DEFAULT_TOLERANCE = 0.005;

/** 刷新基线时原因的最小长度。太短的原因等于没写。 */
const MIN_REASON_LENGTH = 10;

/**
 * 从 jscpd 报告里取统计。
 *
 * @param {object} report jscpd-report.json 解析结果
 * @returns {{lines:number, duplicatedLines:number, clones:number}}
 */
function readStatistics(report) {
  if (!report || typeof report !== 'object') {
    throw new Error('报告不是对象');
  }
  const total = report.statistics && report.statistics.total;
  if (!total || typeof total !== 'object') {
    throw new Error('报告缺少 statistics.total');
  }
  const lines = total.lines;
  const duplicatedLines = total.duplicatedLines;
  const clones = total.clones;

  if (typeof lines !== 'number' || !Number.isFinite(lines)) {
    throw new Error(`statistics.total.lines 非法: ${JSON.stringify(lines)}`);
  }
  if (typeof duplicatedLines !== 'number' || !Number.isFinite(duplicatedLines)) {
    throw new Error(`statistics.total.duplicatedLines 非法: ${JSON.stringify(duplicatedLines)}`);
  }
  // 零行是 jscpd"扫了 0 个文件"的特征，不是"没有重复"。它退出 0 并打印
  // "Found 0 clones"，看起来与"无重复"一模一样 —— 必须当成失败处理，
  // 否则整个门禁会在什么都没看的情况下显示绿色（AGENTS.md 里登记过这个陷阱）。
  if (lines <= 0) {
    throw new Error(`总行数为 ${lines}：jscpd 没有扫到任何文件，"0 重复"不成立`);
  }
  if (duplicatedLines < 0) {
    throw new Error(`重复行数为负: ${duplicatedLines}`);
  }
  if (duplicatedLines > lines) {
    throw new Error(`重复行数 ${duplicatedLines} 大于总行数 ${lines}：报告自相矛盾`);
  }
  return { lines, duplicatedLines, clones: typeof clones === 'number' ? clones : 0 };
}

/**
 * 校验基线对象。
 *
 * @param {object} baseline
 */
function validateBaseline(baseline) {
  if (!baseline || typeof baseline !== 'object') {
    throw new Error('基线不是对象');
  }
  if (baseline.schemaVersion !== SCHEMA_VERSION) {
    throw new Error(`基线 schemaVersion 为 ${JSON.stringify(baseline.schemaVersion)}，期望 ${SCHEMA_VERSION}`);
  }
  readStatistics({ statistics: { total: { lines: baseline.lines, duplicatedLines: baseline.duplicatedLines } } });
  if (baseline.history !== undefined && !Array.isArray(baseline.history)) {
    throw new Error('基线的 history 必须是数组');
  }
}

/**
 * 判定重复率是否变差。
 *
 * @param {{lines:number,duplicatedLines:number}} current 当前实测
 * @param {{lines:number,duplicatedLines:number}} baseline 基线
 * @param {number} tolerance 相对容差（如 0.005）
 * @returns {{ok:boolean, currentRate:number, allowedRate:number, message:string}}
 */
function evaluate(current, baseline, tolerance) {
  const currentRate = current.duplicatedLines / current.lines;
  const baselineRate = baseline.duplicatedLines / baseline.lines;
  const allowedRate = baselineRate * (1 + tolerance);

  // 用交叉相乘比较，避免浮点除法在边界上的抖动（相等时判定一致）。
  //   curD/curL > baseD/baseL × (1+tol)
  // ⇔ curD × baseL × 1000 > baseD × curL × (1000 + tol×1000)
  const scaledTolerance = Math.round(tolerance * 1000);
  const lhs = current.duplicatedLines * baseline.lines * 1000;
  const rhs = baseline.duplicatedLines * current.lines * (1000 + scaledTolerance);

  const ok = lhs <= rhs;
  const pct = (r) => `${(r * 100).toFixed(3)}%`;
  const message = ok
    ? `重复率 ${pct(currentRate)} ≤ 允许上限 ${pct(allowedRate)}（基线 ${pct(baselineRate)} + 容差 ${(tolerance * 100).toFixed(2)}%）`
    : `重复率 ${pct(currentRate)} > 允许上限 ${pct(allowedRate)}`
      + `（基线 ${pct(baselineRate)}，当前 ${current.duplicatedLines}/${current.lines} 行，`
      + `基线 ${baseline.duplicatedLines}/${baseline.lines} 行）`;
  return { ok, currentRate, allowedRate, message };
}

/**
 * 生成新基线（保留旧基线的审计记录）。
 *
 * @param {{lines:number,duplicatedLines:number}} current 当前实测
 * @param {object|null} previous 旧基线
 * @param {{reason:string, commit?:string, now?:string}} meta
 * @returns {object}
 */
function buildBaseline(current, previous, meta) {
  const reason = (meta.reason || '').trim();
  if (reason.length < MIN_REASON_LENGTH) {
    throw new Error(`刷新基线必须给出原因（至少 ${MIN_REASON_LENGTH} 个字符），实得 "${reason}"`);
  }
  const history = previous && Array.isArray(previous.history) ? previous.history.slice() : [];
  if (previous && previous.duplicatedLines !== undefined) {
    // 旧基线整条留档：比值、时间、原因、commit 都在里面。
    history.push({
      recordedAt: previous.measuredAt || null,
      commit: previous.commit || null,
      reason: previous.reason || null,
      lines: previous.lines,
      duplicatedLines: previous.duplicatedLines,
    });
  }
  return {
    schemaVersion: SCHEMA_VERSION,
    measuredAt: meta.now || new Date().toISOString(),
    reason,
    commit: meta.commit || null,
    lines: current.lines,
    duplicatedLines: current.duplicatedLines,
    clones: current.clones,
    tolerance: DEFAULT_TOLERANCE,
    history,
  };
}

/**
 * 读 JSON；不存在或非法都抛错（由调用方按 fail-closed 处理）。
 *
 * @param {string} file
 * @returns {any}
 */
function readJson(file) {
  const text = fs.readFileSync(file, 'utf8');
  return JSON.parse(text);
}

/**
 * 解析命令行。
 *
 * @param {string[]} argv
 */
function parseArgs(argv) {
  const opts = {
    report: DEFAULT_REPORT,
    baseline: DEFAULT_BASELINE,
    update: false,
    reason: '',
    tolerance: DEFAULT_TOLERANCE,
  };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--update') {
      opts.update = true;
    } else if (arg === '--reason') {
      opts.reason = argv[i + 1] || '';
      i += 1;
    } else if (arg.startsWith('--reason=')) {
      opts.reason = arg.slice('--reason='.length);
    } else if (arg === '--report') {
      opts.report = argv[i + 1];
      i += 1;
    } else if (arg === '--baseline') {
      opts.baseline = argv[i + 1];
      i += 1;
    } else if (arg === '--tolerance') {
      opts.tolerance = Number(argv[i + 1]);
      i += 1;
    } else if (arg === '-h' || arg === '--help') {
      opts.help = true;
    } else {
      throw new Error(`未知参数: ${arg}`);
    }
  }
  if (!Number.isFinite(opts.tolerance) || opts.tolerance < 0) {
    throw new Error(`容差非法: ${opts.tolerance}`);
  }
  return opts;
}

/**
 * 主流程。
 *
 * @param {string[]} argv 不含 node 与脚本路径
 * @param {NodeJS.ProcessEnv} [env]
 * @returns {number} 退出码
 */
function run(argv, env) {
  const environment = env || process.env;
  let opts;
  try {
    opts = parseArgs(argv);
  } catch (e) {
    console.error(`✗ 参数错误: ${e.message}`);
    return 2;
  }
  if (opts.help) {
    console.log('用法: node scripts/jscpd-ratchet.cjs [--update --reason "…"] [--report F] [--baseline F] [--tolerance 0.005]');
    return 0;
  }

  let current;
  try {
    current = readStatistics(readJson(opts.report));
  } catch (e) {
    console.error(`✗ fail-closed：无法读取 jscpd 报告 ${opts.report}：${e.message}`);
    console.error('  先跑 `npm run gates:jscpd`（或 npx jscpd -c jscpd.conf.json .）生成报告。');
    return 2;
  }

  if (opts.update) {
    let previous = null;
    try {
      previous = readJson(opts.baseline);
      validateBaseline(previous);
    } catch (e) {
      // 首次建立基线时不存在是正常的；存在但非法则必须拦下。
      if (fs.existsSync(opts.baseline)) {
        console.error(`✗ fail-closed：基线 ${opts.baseline} 存在但非法：${e.message}`);
        return 2;
      }
    }
    let next;
    try {
      next = buildBaseline(current, previous, {
        reason: opts.reason,
        commit: environment.GIT_COMMIT || null,
        tolerance: opts.tolerance,
      });
    } catch (e) {
      console.error(`✗ ${e.message}`);
      return 2;
    }
    // 新基线也要过一遍自校验：写坏基线必须当场发现，而不是等下一次比对。
    try {
      validateBaseline(next);
    } catch (e) {
      console.error(`✗ 生成的新基线非法：${e.message}`);
      return 2;
    }
    fs.writeFileSync(opts.baseline, `${JSON.stringify(next, null, 2)}\n`, 'utf8');
    console.log(`✓ 基线已更新: ${opts.baseline}`);
    console.log(`  ${next.duplicatedLines}/${next.lines} 行重复，history ${next.history.length} 条`);
    return 0;
  }

  let baseline;
  try {
    baseline = readJson(opts.baseline);
    validateBaseline(baseline);
  } catch (e) {
    console.error(`✗ fail-closed：无法读取/校验基线 ${opts.baseline}：${e.message}`);
    console.error('  首次建立基线：node scripts/jscpd-ratchet.cjs --update --reason "建立初始基线"');
    return 2;
  }

  const tolerance = Number.isFinite(environment.JSCPD_RATCHET_TOLERANCE)
    ? Number(environment.JSCPD_RATCHET_TOLERANCE)
    : opts.tolerance;
  const result = evaluate(current, baseline, tolerance);
  if (!result.ok) {
    console.error(`✗ jscpd 棘轮：${result.message}`);
    console.error('  重复块不得增加。要么消除重复，要么在确实属于有意重构时：');
    console.error('    node scripts/jscpd-ratchet.cjs --update --reason "说明为什么这次重复率上升是可接受的"');
    return 1;
  }
  console.log(`✓ jscpd 棘轮：${result.message}`);
  return 0;
}

module.exports = {
  SCHEMA_VERSION,
  DEFAULT_TOLERANCE,
  MIN_REASON_LENGTH,
  DEFAULT_REPORT,
  DEFAULT_BASELINE,
  readStatistics,
  validateBaseline,
  evaluate,
  buildBaseline,
  parseArgs,
  run,
};

if (require.main === module) {
  process.exitCode = run(process.argv.slice(2));
}

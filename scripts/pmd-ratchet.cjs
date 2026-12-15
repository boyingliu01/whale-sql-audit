#!/usr/bin/env node
/**
 * pmd-ratchet.cjs — PMD 违规棘轮（issue #75 本仓库侧）
 *
 * ## 它解决什么问题
 *
 * xp-gate 的 Gate 1 legacy 臂跑 `pmd check -d .`，**PMD 7 用退出码 4 表示「发现违规」**，
 * 而适配器把「任一非零」并进阻塞 → 只要仓库里有一条存量违规，**每一次提交都被卡**，
 * 与本次改动毫无关系。于是正常的应对变成 `--no-verify`——那等于抽掉整条门禁链。
 *
 * 上游修好之前，本仓库能做的有两件，这个脚本做第二件：
 *   ① 把不该扫的东西排除掉（构建产物，见 `.pmd-exclude-list`）；
 *   ② 把**存量**登记成基线，让「不增长」成为可强制的性质（本脚本）。
 *
 * ## 与 .ccn-baseline.json / jscpd.baseline.json 的关系
 *
 * 同一思路：已登记的不得变差，新增才拦。差别在**单位**：
 *   · CCN 按「每个函数的 CCN」；
 *   · jscpd 按「全仓重复率」；
 *   · PMD 按**单条违规的身份**（文件 + 规则 + 消息摘要）。
 * 只有精确到「哪一条」才能既容忍存量、又拦住新增。
 *
 * ## 三个刻意的设计
 *
 * 1. **按规则分类计数，不只看总数。** 总数持平但「修掉 3 条 AvoidX、新增 3 条 CloseResource」
 *    是**变差**（后者通常更严重）。所以既比总数，也比逐规则计数。
 *
 * 2. **登记的误报规则单列，不计入「未登记」判据。** `config/pmd-exclusions.yaml` 里
 *    每条都写了「为什么在本仓库是误报」与「什么时候要重新审视」。这些规则的命中
 *    仍会被统计——它们出现在报告里，只是不参与未登记总数——所以将来有人拿它们当
 *    橡皮擦时，逐规则计数会先动。
 *
 * 3. **刷新基线必须写原因，旧基线进 history。** 与 jscpd 棘轮一致：基线被悄悄重置过一次，
 *    就再也说明不了「没有变差」。
 *
 * ## 退出码
 *   0  通过    1  变差    2  fail-closed（输入缺失/非法）
 */

'use strict';

const fs = require('fs');
const path = require('path');

const SCHEMA_VERSION = 1;
const DEFAULT_BASELINE = '.pmd-baseline.json';
const MIN_REASON_LENGTH = 10;

/**
 * 解析 PMD 的 CSV 报告。
 *
 * PMD 的 CSV 是标准 RFC4180 风格：字段用双引号包裹，字段内的双引号**翻倍**转义。
 * 而消息里会出现逗号（`The String literal 'a,b' appears ...`），也会出现单引号
 * ——**单引号不是引号符**，不能当作字段边界。
 *
 * 这条注释不是学术讨论：本解析器的第一版把字段内的 `"` 当成结束符，
 * 于是含逗号的消息会把后面的字段整体错位，`rule` 读出来变成 `c appears 3 times`。
 * 那种错误不会崩，只会让**每条违规的规则名都是错的**——棘轮照常跑、照常绿。
 *
 * @param {string} raw
 * @returns {{file:string, line:number, rule:string}[]}
 */
function parseCsv(raw) {
  const rows = parseCsvRows(raw);
  if (rows.length === 0) {
    return [];
  }
  // 跳过表头：**按内容判定**，不按「第 0 行一定是表头」。
  // 按位置跳会吃掉一条真实违规——测试里没有表头的片段会把数据当表头扔掉，
  // 而真实报告少一条只会表现为「数量对不上」，极难排查。
  const isHeader = rows.length > 0 && /^"?(Problem|problem)"?$/.test(rows[0][0] || '');
  const body = (isHeader ? rows.slice(1) : rows).filter((r) => r.length >= 8 && r[0] !== '');
  return body.map((r) => ({
    file: r[2],
    line: Number(r[4]) || 0,
    rule: r[7],
  }));
}

/**
 * 把文本切成「行 -> 字段」的二维数组（RFC4180）。
 *
 * @param {string} raw
 * @returns {string[][]}
 */
function parseCsvRows(raw) {
  const rows = [];
  let row = [];
  let field = '';
  let inQuotes = false;
  let fieldStarted = false;
  for (let i = 0; i < raw.length; i += 1) {
    const ch = raw[i];
    if (inQuotes) {
      if (ch === '"') {
        if (raw[i + 1] === '"') {
          field += '"';
          i += 1;
        } else {
          inQuotes = false;
        }
      } else {
        field += ch;
      }
      continue;
    }
    if (ch === '"' && !fieldStarted) {
      inQuotes = true;
      fieldStarted = true;
    } else if (ch === ',') {
      row.push(field);
      field = '';
      fieldStarted = false;
    } else if (ch === '\n') {
      row.push(field);
      rows.push(row);
      row = [];
      field = '';
      fieldStarted = false;
    } else if (ch !== '\r') {
      // 未加引号的字段（PMD 在极少数情况下会输出）按普通文本累积
      field += ch;
      fieldStarted = true;
    }
  }
  if (field !== '' || row.length > 0) {
    row.push(field);
    rows.push(row);
  }
  return rows;
}

/**
 * 违规身份键：文件 + 规则 + 起始行。
 *
 * 不含消息文本：消息里常带出现次数或字符串字面量，改一个测试期望值就会让
 * 「同一条违规」看起来是新的一条，从而误报为变差。
 *
 * @param {{file:string, line:number, rule:string}} v
 */
function keyOf(v) {
  return `${v.file}\t${v.rule}\t${v.line}`;
}

/**
 * 统计报告。
 *
 * @param {{file:string, line:number, rule:string}[]} violations
 * @param {Set<string>} excludedRules
 */
function summarize(violations, excludedRules) {
  const byRule = {};
  let excluded = 0;
  for (const v of violations) {
    byRule[v.rule] = (byRule[v.rule] || 0) + 1;
    if (excludedRules.has(v.rule)) {
      excluded += 1;
    }
  }
  return {
    total: violations.length,
    excluded,
    effective: violations.length - excluded,
    byRule,
  };
}

/**
 * 判定当前是否比基线差。
 *
 * 两条判据，任一成立即变差：
 *   ① 未登记（非误报）规则的命中数上升；
 *   ② 任一规则的计数上升（覆盖「总数持平但严重度结构变差」）。
 *
 * @param {object} current summarize() 结果
 * @param {object} baseline 基线
 * @param {Set<string>} excludedRules
 */
function evaluate(current, baseline, excludedRules) {
  const problems = [];
  const baseEff = baseline.effective;
  if (current.effective > baseEff) {
    problems.push(`未登记（非误报）违规数上升：基线 ${baseEff} → 当前 ${current.effective}`);
  }
  const baseByRule = baseline.byRule || {};
  const rules = new Set([...Object.keys(baseByRule), ...Object.keys(current.byRule)]);
  for (const rule of [...rules].sort()) {
    const before = baseByRule[rule] || 0;
    const now = current.byRule[rule] || 0;
    if (now > before) {
      const tag = excludedRules.has(rule) ? '（已登记为误报）' : '';
      problems.push(`规则 ${rule}${tag} 命中上升：${before} → ${now}`);
    }
  }
  return { ok: problems.length === 0, problems };
}

/**
 * 读规则排除登记（YAML 子集：只取 excludedRules 的键）。
 *
 * 不引入 YAML 依赖：本仓库是 Java 项目，门禁脚本用 Node 只是为了不额外装东西。
 */
function readExcludedRules(file) {
  if (!fs.existsSync(file)) {
    return new Set();
  }
  const text = fs.readFileSync(file, 'utf8');
  const lines = text.split('\n');
  const out = new Set();
  let inSection = false;
  for (const line of lines) {
    if (/^excludedRules:\s*$/.test(line)) {
      inSection = true;
      continue;
    }
    if (inSection) {
      if (/^\S/.test(line)) {
        break; // 离开 excludedRules 段
      }
      const m = /^ {2}([A-Za-z0-9_]+):\s*$/.exec(line);
      if (m) {
        out.add(m[1]);
      }
    }
  }
  return out;
}

/**
 * 生成新基线。
 *
 * @param {object} current
 * @param {object|null} previous
 * @param {{reason:string, now?:string, commit?:string}} meta
 */
function buildBaseline(current, previous, meta) {
  const reason = (meta.reason || '').trim();
  if (reason.length < MIN_REASON_LENGTH) {
    throw new Error(`刷新基线必须给出原因（至少 ${MIN_REASON_LENGTH} 个字符），实得 "${reason}"`);
  }
  const history = previous && Array.isArray(previous.history) ? previous.history.slice() : [];
  if (previous && typeof previous.total === 'number') {
    history.push({
      recordedAt: previous.measuredAt || null,
      reason: previous.reason || null,
      total: previous.total,
      effective: previous.effective,
    });
  }
  return {
    schemaVersion: SCHEMA_VERSION,
    measuredAt: meta.now || new Date().toISOString(),
    reason,
    commit: meta.commit || null,
    total: current.total,
    effective: current.effective,
    byRule: current.byRule,
    history,
  };
}

/** 读 JSON，失败抛错（调用方按 fail-closed 处理）。 */
function readJson(file) {
  return JSON.parse(fs.readFileSync(file, 'utf8'));
}

/** 参数解析。 */
function parseArgs(argv) {
  const opts = { csv: '', baseline: DEFAULT_BASELINE, exclusions: 'config/pmd-exclusions.yaml', update: false, reason: '' };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (a === '--update') {
      opts.update = true;
    } else if (a === '--reason') {
      opts.reason = argv[i + 1] || '';
      i += 1;
    } else if (a.startsWith('--reason=')) {
      opts.reason = a.slice('--reason='.length);
    } else if (a === '--csv') {
      opts.csv = argv[i + 1];
      i += 1;
    } else if (a === '--baseline') {
      opts.baseline = argv[i + 1];
      i += 1;
    } else if (a === '--exclusions') {
      opts.exclusions = argv[i + 1];
      i += 1;
    } else {
      throw new Error(`未知参数: ${a}`);
    }
  }
  return opts;
}

/** 主流程。 */
function run(argv, env) {
  const environment = env || process.env;
  let opts;
  try {
    opts = parseArgs(argv);
  } catch (e) {
    console.error(`✗ 参数错误: ${e.message}`);
    return 2;
  }
  if (!opts.csv) {
    console.error('✗ 缺少 --csv（PMD 的 -f csv 输出）');
    return 2;
  }
  let violations;
  try {
    violations = parseCsv(fs.readFileSync(opts.csv, 'utf8'));
  } catch (e) {
    console.error(`✗ fail-closed：无法读取 PMD 报告 ${opts.csv}：${e.message}`);
    return 2;
  }
  const excludedRules = readExcludedRules(opts.exclusions);
  const current = summarize(violations, excludedRules);

  if (opts.update) {
    let previous = null;
    if (fs.existsSync(opts.baseline)) {
      try {
        previous = readJson(opts.baseline);
      } catch (e) {
        console.error(`✗ fail-closed：基线 ${opts.baseline} 存在但无法解析：${e.message}`);
        return 2;
      }
    }
    let next;
    try {
      next = buildBaseline(current, previous, { reason: opts.reason, commit: environment.GIT_COMMIT || null });
    } catch (e) {
      console.error(`✗ ${e.message}`);
      return 2;
    }
    fs.writeFileSync(opts.baseline, `${JSON.stringify(next, null, 2)}\n`, 'utf8');
    console.log(`✓ 基线已更新：${opts.baseline}（总 ${next.total} / 未登记 ${next.effective}）`);
    return 0;
  }

  let baseline;
  try {
    baseline = readJson(opts.baseline);
  } catch (e) {
    console.error(`✗ fail-closed：无法读取基线 ${opts.baseline}：${e.message}`);
    console.error('  首次建立：node scripts/pmd-ratchet.cjs --csv <pmd.csv> --update --reason "…"');
    return 2;
  }
  if (baseline.schemaVersion !== SCHEMA_VERSION) {
    console.error(`✗ fail-closed：基线 schemaVersion ${baseline.schemaVersion} ≠ ${SCHEMA_VERSION}`);
    return 2;
  }

  const result = evaluate(current, baseline, excludedRules);
  if (!result.ok) {
    console.error('✗ PMD 棘轮：违规量变差');
    for (const p of result.problems) {
      console.error(`   - ${p}`);
    }
    console.error('  修掉新增违规；确属有意增长时：--update --reason "说明为什么"');
    return 1;
  }
  console.log(`✓ PMD 棘轮：未登记违规 ${current.effective}（基线 ${baseline.effective}），`
    + `总 ${current.total}，无规则命中上升`);
  return 0;
}

module.exports = {
  SCHEMA_VERSION,
  MIN_REASON_LENGTH,
  DEFAULT_BASELINE,
  parseCsv,
  parseCsvRows,
  keyOf,
  summarize,
  evaluate,
  buildBaseline,
  readExcludedRules,
  parseArgs,
  run,
};

if (require.main === module) {
  process.exitCode = run(process.argv.slice(2));
}

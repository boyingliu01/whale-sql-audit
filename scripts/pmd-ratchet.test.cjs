#!/usr/bin/env node
/**
 * pmd-ratchet.test.cjs — PMD 棘轮的可复现性测试（issue #75 本仓库侧）
 *
 * ## 守的是什么
 *
 * 这个棘轮存在的唯一理由：**让「存量不增长」成为可强制的性质**，从而不必
 * 为了让提交过得了门禁而使用 `--no-verify`（那等于抽掉整条门禁链）。
 *
 * 它与 jscpd 棘轮、CCN 棘轮同类：**恒绿的棘轮比没有棘轮更糟**——它会让
 * 「今天没变差」看起来已经被守住。所以本文件的核心是红例与 fail-closed，
 * 而不是通过路径。
 *
 * ## 覆盖
 *
 * 1. 与基线持平时通过；
 * 2. 新增未登记违规 → 红；
 * 3. **总数持平但结构变差**（删一条误报、加一条真违规）→ 红；
 * 4. 登记的误报规则不计入「未登记」判据，但命中仍被统计；
 * 5. fail-closed：报告/基线缺失、缺字段、schema 不符、刷新缺原因；
 * 6. CSV 解析：**消息里含逗号**不得把字段切错（PMD 的消息真的会含逗号）。
 */

'use strict';

const assert = require('assert');
const fs = require('fs');
const os = require('os');
const path = require('path');

const {
  parseCsv,
  summarize,
  evaluate,
  buildBaseline,
  readExcludedRules,
  run,
  SCHEMA_VERSION,
} = require('./pmd-ratchet.cjs');

let passed = 0;
function check(name, fn) {
  try {
    fn();
    passed += 1;
    console.log(`  ✓ ${name}`);
  } catch (e) {
    process.exitCode = 1;
    console.error(`  ✗ ${name}\n    ${e.message}`);
  }
}

function tempDir() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pmd-ratchet-'));
  return {
    write(name, content) {
      const p = path.join(dir, name);
      fs.writeFileSync(p, content, 'utf8');
      return p;
    },
    path(name) {
      return path.join(dir, name);
    },
  };
}

const HEADER = '"Problem","Package","File","Priority","Line","Description","Rule set","Rule"';

/** 造一行 PMD CSV。 */
function row(file, rule, line, desc) {
  return `"1","pkg","${file}","3","${line}","${desc || 'd'}","Error Prone","${rule}"`;
}

function csv(rows) {
  return [HEADER, ...rows].join('\n') + '\n';
}

function baselineOf(summary, extra) {
  return Object.assign({
    schemaVersion: SCHEMA_VERSION,
    measuredAt: '2026-12-15T00:00:00.000Z',
    reason: '测试用基线说明足够长',
    total: summary.total,
    effective: summary.effective,
    byRule: summary.byRule,
    history: [],
  }, extra || {});
}

console.log('1) CSV 解析');

check('消息里含逗号时字段不切错（PMD 实际用的是单引号包裹字面量）', () => {
  // 真实 PMD 输出形如：
  //   "The String literal 'WH001' appears 6 times in this file; the first occurrence is on line 87"
  // 注意消息内含逗号、且用单引号包裹字面量——单引号不是 CSV 引号符。
  const parsed = parseCsv(csv([row('a/A.java', 'AvoidDuplicateLiterals', 7,
    "The String literal 'a,b,c' appears 3 times")]));
  assert.strictEqual(parsed.length, 1);
  assert.strictEqual(parsed[0].file, 'a/A.java');
  assert.strictEqual(parsed[0].rule, 'AvoidDuplicateLiterals');
  assert.strictEqual(parsed[0].line, 7);
});

check('消息内含双引号时必须是 CSV 翻倍转义，解析后还原', () => {
  // RFC4180：字段内的 " 写成 ""。PMD 不会输出裸 " 在字段里（那本身就是非法 CSV），
  // 所以这里测的是「翻倍转义能被正确还原」，而不是「容忍非法输入」。
  const parsed = parseCsv('"1","p","a/A.java","3","9","say ""hi, there""","Error Prone","NullAssignment"');
  assert.strictEqual(parsed.length, 1);
  assert.strictEqual(parsed[0].rule, 'NullAssignment');
  assert.strictEqual(parsed[0].file, 'a/A.java');
});

check('空报告（只有表头）解析为 0 条而不是抛错', () => {
  assert.deepStrictEqual(parseCsv(HEADER + '\n'), []);
});

console.log('\n2) 通过基线');

check('与基线持平 → 通过', () => {
  const v = parseCsv(csv([row('a/A.java', 'NullAssignment', 1), row('a/A.java', 'NullAssignment', 2)]));
  const s = summarize(v, new Set());
  assert.strictEqual(evaluate(s, baselineOf(s), new Set()).ok, true);
});

check('违规数下降 → 通过', () => {
  const base = summarize(parseCsv(csv([row('a/A.java', 'NullAssignment', 1), row('a/A.java', 'NullAssignment', 2)])), new Set());
  const cur = summarize(parseCsv(csv([row('a/A.java', 'NullAssignment', 1)])), new Set());
  assert.strictEqual(evaluate(cur, baselineOf(base), new Set()).ok, true, '修掉违规不该被拦');
});

console.log('\n3) 变差必拦');

check('新增一条未登记违规 → 红', () => {
  const base = summarize(parseCsv(csv([row('a/A.java', 'NullAssignment', 1)])), new Set());
  const cur = summarize(parseCsv(csv([row('a/A.java', 'NullAssignment', 1), row('a/A.java', 'NullAssignment', 2)])), new Set());
  const r = evaluate(cur, baselineOf(base), new Set());
  assert.strictEqual(r.ok, false);
  assert.ok(r.problems.some((p) => p.includes('未登记')));
});

check('总数持平但删误报加真违规 → 红（结构变差）', () => {
  const excluded = new Set(['AvoidDuplicateLiterals']);
  const base = summarize(parseCsv(csv([
    row('a/A.java', 'AvoidDuplicateLiterals', 1),
    row('a/A.java', 'NullAssignment', 1),
  ])), excluded);
  const cur = summarize(parseCsv(csv([
    row('a/A.java', 'NullAssignment', 1),
    row('a/A.java', 'DoNotThrowExceptionInFinally', 1),
  ])), excluded);
  assert.strictEqual(cur.total, base.total, '前提：总数持平');
  const r = evaluate(cur, baselineOf(base), excluded);
  assert.strictEqual(r.ok, false, '总数持平不等于没变差：严重度结构变了');
});

check('已登记误报规则的命中上升也会被报出（不静默）', () => {
  const excluded = new Set(['AvoidDuplicateLiterals']);
  const base = summarize(parseCsv(csv([row('a/A.java', 'AvoidDuplicateLiterals', 1)])), excluded);
  const cur = summarize(parseCsv(csv([
    row('a/A.java', 'AvoidDuplicateLiterals', 1),
    row('a/A.java', 'AvoidDuplicateLiterals', 2),
  ])), excluded);
  const r = evaluate(cur, baselineOf(base), excluded);
  assert.strictEqual(r.ok, false, '误报规则被拿来当橡皮擦时，逐规则计数要能看见');
  assert.ok(r.problems.some((p) => p.includes('已登记为误报')));
});

console.log('\n4) 误报登记只影响「未登记」判据');

check('误报规则不计入 effective，但仍计入 total', () => {
  const excluded = new Set(['AvoidDuplicateLiterals']);
  const s = summarize(parseCsv(csv([
    row('a/A.java', 'AvoidDuplicateLiterals', 1),
    row('a/A.java', 'AvoidDuplicateLiterals', 2),
    row('a/A.java', 'NullAssignment', 1),
  ])), excluded);
  assert.strictEqual(s.total, 3);
  assert.strictEqual(s.excluded, 2);
  assert.strictEqual(s.effective, 1);
});

check('readExcludedRules 只取 excludedRules 段、遇到顶层键即停', () => {
  const t = tempDir();
  const f = t.write('e.yaml', [
    'excludedRules:',
    '  AvoidFieldNameMatchingMethodName:',
    '    hits: 1',
    '  NullAssignment:',
    '    hits: 2',
    'maintains:',
    '  notExcluded:',
    '    CloseResource:',
    '',
  ].join('\n'));
  const rules = readExcludedRules(f);
  assert.deepStrictEqual([...rules].sort(), ['AvoidFieldNameMatchingMethodName', 'NullAssignment']);
});

check('缺少排除文件时返回空集（不抛）', () => {
  assert.strictEqual(readExcludedRules('/definitely/not/here.yaml').size, 0);
});

console.log('\n5) fail-closed');

check('缺 --csv → 退出码 2', () => {
  assert.strictEqual(run([]), 2);
});

check('--csv 指向不存在的文件 → 退出码 2', () => {
  assert.strictEqual(run(['--csv', '/definitely/not/here.csv']), 2);
});

check('基线不存在（非 --update）→ 退出码 2', () => {
  const t = tempDir();
  const c = t.write('r.csv', csv([row('a/A.java', 'NullAssignment', 1)]));
  assert.strictEqual(run(['--csv', c, '--baseline', t.path('missing.json')]), 2);
});

check('基线 schemaVersion 不符 → 退出码 2', () => {
  const t = tempDir();
  const c = t.write('r.csv', csv([row('a/A.java', 'NullAssignment', 1)]));
  const b = t.write('b.json', JSON.stringify({ schemaVersion: 99 }));
  assert.strictEqual(run(['--csv', c, '--baseline', b]), 2);
});

check('刷新基线缺原因 → 抛错', () => {
  const s = summarize(parseCsv(csv([row('a/A.java', 'NullAssignment', 1)])), new Set());
  assert.throws(() => buildBaseline(s, null, { reason: '' }), /必须给出原因/);
});

check('刷新基线原因过短 → 抛错', () => {
  const s = summarize(parseCsv(csv([row('a/A.java', 'NullAssignment', 1)])), new Set());
  assert.throws(() => buildBaseline(s, null, { reason: '太短' }), /必须给出原因/);
});

check('刷新后旧基线进 history', () => {
  const prev = baselineOf(summarize(parseCsv(csv([row('a/A.java', 'NullAssignment', 1)])), new Set()),
    { reason: '旧基线说明足够长' });
  const next = buildBaseline(
    summarize(parseCsv(csv([row('a/A.java', 'NullAssignment', 1), row('a/A.java', 'NullAssignment', 2)])), new Set()),
    prev, { reason: '本次刷新的说明足够长' });
  assert.strictEqual(next.history.length, 1);
  assert.strictEqual(next.history[0].reason, '旧基线说明足够长');
});

console.log('\n6) 端到端');

check('持平 → 退出码 0', () => {
  const t = tempDir();
  const c = t.write('r.csv', csv([row('a/A.java', 'NullAssignment', 1)]));
  const s = summarize(parseCsv(fs.readFileSync(c, 'utf8')), new Set());
  const b = t.write('b.json', JSON.stringify(baselineOf(s)));
  assert.strictEqual(run(['--csv', c, '--baseline', b]), 0);
});

check('新增 → 退出码 1', () => {
  const t = tempDir();
  const base = t.write('base.csv', csv([row('a/A.java', 'NullAssignment', 1)]));
  const s = summarize(parseCsv(fs.readFileSync(base, 'utf8')), new Set());
  const b = t.write('b.json', JSON.stringify(baselineOf(s)));
  const cur = t.write('cur.csv', csv([row('a/A.java', 'NullAssignment', 1), row('a/A.java', 'NullAssignment', 2)]));
  assert.strictEqual(run(['--csv', cur, '--baseline', b]), 1);
});

// ---------------------------------------------------------------------------

if (process.exitCode) {
  console.error(`\n✗ FAILED (${passed} passed)`);
} else {
  console.log(`\n✓ ALL PASSED (${passed} checks)`);
}

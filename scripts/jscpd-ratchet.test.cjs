#!/usr/bin/env node
/**
 * jscpd-ratchet.test.cjs — 棘轮的可复现性测试（issue #80 第 2 块验收）
 *
 * ## 守的是什么
 *
 * 棘轮本身是**门禁**：它说"通过"的时候必须真的代表"没有变差"。
 * 一个只会说通过的棘轮比没有棘轮更糟——它会让"今天不许比昨天差"这条性质
 * 看起来已经被守住，而实际上没人检查过。
 *
 * 因此本文件的核心不是"通过路径"，而是**红例与 fail-closed**：
 * 每一种"本该拦下却没拦"的形态，都在这里钉一遍。
 *
 * ## 覆盖（对应 issue #80 的 4 类验收）
 *
 * 1. 重复率等于或低于基线时通过
 * 2. 重复行增加即使总行数膨胀也按**比例**判红
 * 3. 报告/基线缺字段、零行、重复行 > 总行数均 fail-closed（退出码 2）
 * 4. 刷新基线必须给原因，并保留旧基线审计记录（history）
 *
 * 外加两条**本项目特有**的陷阱（不在 issue 列表里，但已知会咬人）：
 * 5. 零行必须当失败 —— jscpd"扫了 0 个文件"退出 0 并打印 "Found 0 clones"，
 *    与"无重复"长得一模一样（AGENTS.md 登记过）。
 * 6. 容差只吸收噪声，不吸收真实重复块 —— 容差必须小于最小克隆块。
 */

'use strict';

const assert = require('assert');
const fs = require('fs');
const os = require('os');
const path = require('path');

const {
  readStatistics,
  validateBaseline,
  evaluate,
  buildBaseline,
  run,
  DEFAULT_TOLERANCE,
  SCHEMA_VERSION,
} = require('./jscpd-ratchet.cjs');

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

/** 造一个临时目录，返回 {dir, write(name, obj)}。 */
function tempDir() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'jscpd-ratchet-'));
  return {
    dir,
    write(name, obj) {
      const p = path.join(dir, name);
      fs.writeFileSync(p, typeof obj === 'string' ? obj : JSON.stringify(obj), 'utf8');
      return p;
    },
    path(name) {
      return path.join(dir, name);
    },
  };
}

/** 造一份 jscpd 报告。 */
function report(lines, duplicatedLines) {
  return {
    duplicates: [],
    statistics: { total: { lines, duplicatedLines, clones: 0, sources: 1 } },
  };
}

/** 造一份合法基线。 */
function baseline(lines, duplicatedLines, extra) {
  return Object.assign({
    schemaVersion: SCHEMA_VERSION,
    measuredAt: '2026-12-15T00:00:00.000Z',
    reason: '测试用基线（长度足够）',
    commit: 'abc1234',
    lines,
    duplicatedLines,
    history: [],
  }, extra || {});
}

console.log('1) 等于或低于基线时通过');

check('重复率与基线相同 → 通过', () => {
  const r = evaluate({ lines: 1000, duplicatedLines: 10 }, { lines: 1000, duplicatedLines: 10 }, DEFAULT_TOLERANCE);
  assert.strictEqual(r.ok, true);
});

check('重复率下降 → 通过', () => {
  const r = evaluate({ lines: 1000, duplicatedLines: 5 }, { lines: 1000, duplicatedLines: 10 }, DEFAULT_TOLERANCE);
  assert.strictEqual(r.ok, true, '改善不该被拦');
});

check('总行数变大但重复行数不变 → 通过（比率下降）', () => {
  const r = evaluate({ lines: 2000, duplicatedLines: 10 }, { lines: 1000, duplicatedLines: 10 }, DEFAULT_TOLERANCE);
  assert.strictEqual(r.ok, true);
});

console.log('\n2) 按比例判定，不按绝对数');

check('总行数膨胀到 2 倍，重复行同步膨胀到 2 倍 → 比率持平，通过', () => {
  const r = evaluate({ lines: 2000, duplicatedLines: 20 }, { lines: 1000, duplicatedLines: 10 }, DEFAULT_TOLERANCE);
  assert.strictEqual(r.ok, true, '比率没变就不算变差');
});

check('总行数膨胀 10 倍，重复行也涨到 4 倍 → 比率下降，通过', () => {
  const r = evaluate({ lines: 10000, duplicatedLines: 40 }, { lines: 1000, duplicatedLines: 10 }, DEFAULT_TOLERANCE);
  assert.strictEqual(r.ok, true);
});

check('重复行增加且比率上升 → 判红（即使总行数也在涨）', () => {
  // 基线 10/1000 = 1%；当前 30/2000 = 1.5% —— 总行数翻倍，但比率涨了 50%
  const r = evaluate({ lines: 2000, duplicatedLines: 30 }, { lines: 1000, duplicatedLines: 10 }, DEFAULT_TOLERANCE);
  assert.strictEqual(r.ok, false, '总行数膨胀不能成为重复率上升的借口');
  assert.ok(r.message.includes('允许上限'), '失败消息必须给出上限，否则运维不知道超标多少');
});

check('真实重复块新增（1.637% → 1.75%）在 0.5% 容差下仍判红', () => {
  // 真实数据量级：84544 行。新增一个 96 行的重复块（约 8 个 minLines 块）
  const base = { lines: 84544, duplicatedLines: 1384 };
  const cur = { lines: 84544, duplicatedLines: 1480 };
  const r = evaluate(cur, base, DEFAULT_TOLERANCE);
  assert.strictEqual(r.ok, false, '容差必须小于一次真实重复块的增长');
});

console.log('\n3) fail-closed：缺失 / 非法输入一律退出 2');

check('jscpd 报告缺 statistics.total → 抛错', () => {
  assert.throws(() => readStatistics({ duplicates: [] }), /statistics\.total/);
});

check('报告缺 lines 字段 → 抛错', () => {
  assert.throws(() => readStatistics({ statistics: { total: { duplicatedLines: 1 } } }), /lines 非法/);
});

check('报告缺 duplicatedLines 字段 → 抛错', () => {
  assert.throws(() => readStatistics({ statistics: { total: { lines: 10 } } }), /duplicatedLines 非法/);
});

check('零行必须当失败（jscpd 扫 0 个文件仍退出 0）', () => {
  assert.throws(() => readStatistics(report(0, 0)), /没有扫到任何文件/,
    '零行="什么都没看"，不能当作"无重复"');
});

check('重复行数大于总行数 → 抛错（报告自相矛盾）', () => {
  assert.throws(() => readStatistics(report(10, 20)), /大于总行数/);
});

check('基线 schemaVersion 不匹配 → 抛错', () => {
  assert.throws(() => validateBaseline(baseline(100, 1, { schemaVersion: 99 })), /schemaVersion/);
});

check('基线 history 不是数组 → 抛错', () => {
  assert.throws(() => validateBaseline(baseline(100, 1, { history: 'nope' })), /history 必须是数组/);
});

check('报告文件不存在 → 退出码 2', () => {
  const t = tempDir();
  const code = run(['--report', t.path('nope.json'), '--baseline', t.write('b.json', baseline(100, 1))]);
  assert.strictEqual(code, 2);
});

check('报告损坏 JSON → 退出码 2', () => {
  const t = tempDir();
  const code = run(['--report', t.write('r.json', '{not json'), '--baseline', t.write('b.json', baseline(100, 1))]);
  assert.strictEqual(code, 2);
});

check('基线文件不存在（非 --update）→ 退出码 2', () => {
  const t = tempDir();
  const code = run(['--report', t.write('r.json', report(100, 1)), '--baseline', t.path('missing.json')]);
  assert.strictEqual(code, 2);
});

console.log('\n4) 刷新基线：必须给原因，且保留旧基线审计记录');

check('原因为空 → 抛错', () => {
  assert.throws(() => buildBaseline({ lines: 100, duplicatedLines: 1 }, null, { reason: '' }), /必须给出原因/);
});

check('原因过短（<10 字符）→ 抛错', () => {
  assert.throws(() => buildBaseline({ lines: 100, duplicatedLines: 1 }, null, { reason: '太短' }), /必须给出原因/);
});

check('刷新后旧基线进 history', () => {
  const prev = baseline(1000, 10, { reason: '旧基线原因说明足够长' });
  const next = buildBaseline({ lines: 2000, duplicatedLines: 30 }, prev, { reason: '有意重构导致的合并说明' });
  assert.strictEqual(next.history.length, 1);
  assert.strictEqual(next.history[0].lines, 1000);
  assert.strictEqual(next.history[0].duplicatedLines, 10);
  assert.strictEqual(next.history[0].reason, '旧基线原因说明足够长');
});

check('连续刷新两次 → history 累积两条（不丢历史）', () => {
  const b1 = baseline(1000, 10, { reason: '第一次基线的说明' });
  const b2 = buildBaseline({ lines: 2000, duplicatedLines: 20 }, b1, { reason: '第二次刷新基线的说明文字' });
  const b3 = buildBaseline({ lines: 3000, duplicatedLines: 30 }, b2, { reason: '第三次刷新基线的说明文字' });
  assert.deepStrictEqual(b3.history.map((h) => h.lines), [1000, 2000]);
});

check('--update 无原因 → 退出码 2 且不写文件', () => {
  const t = tempDir();
  const bp = t.write('b.json', baseline(100, 1));
  const before = fs.readFileSync(bp, 'utf8');
  const code = run(['--update', '--report', t.write('r.json', report(200, 9)), '--baseline', bp]);
  assert.strictEqual(code, 2);
  assert.strictEqual(fs.readFileSync(bp, 'utf8'), before, '失败时不得改动基线');
});

check('--update 有原因 → 退出码 0 且新基线合法', () => {
  const t = tempDir();
  const bp = t.write('b.json', baseline(100, 1));
  const code = run(['--update', '--reason', '这次上升属于有意重构', '--report', t.write('r.json', report(200, 9)), '--baseline', bp]);
  assert.strictEqual(code, 0);
  const written = JSON.parse(fs.readFileSync(bp, 'utf8'));
  validateBaseline(written);
  assert.strictEqual(written.lines, 200);
  assert.strictEqual(written.duplicatedLines, 9);
});

check('基线存在但非法时 --update 必须拦下（不能顺手覆盖坏基线）', () => {
  const t = tempDir();
  const bp = t.write('b.json', '{"schemaVersion": 99}');
  const code = run(['--update', '--reason', '试图覆盖坏基线', '--report', t.write('r.json', report(200, 9)), '--baseline', bp]);
  assert.strictEqual(code, 2);
});

console.log('\n5) 端到端：真实文件路径 → 退出码');

check('变差 → 退出码 1', () => {
  const t = tempDir();
  const code = run(['--report', t.write('r.json', report(2000, 40)), '--baseline', t.write('b.json', baseline(1000, 10))]);
  assert.strictEqual(code, 1);
});

check('未变差 → 退出码 0', () => {
  const t = tempDir();
  const code = run(['--report', t.write('r.json', report(1000, 10)), '--baseline', t.write('b.json', baseline(1000, 10))]);
  assert.strictEqual(code, 0);
});

check('未知参数 → 退出码 2', () => {
  assert.strictEqual(run(['--nope']), 2);
});

// ---------------------------------------------------------------------------

if (process.exitCode) {
  console.error(`\n✗ FAILED (${passed} passed)`);
} else {
  console.log(`\n✓ ALL PASSED (${passed} checks)`);
}

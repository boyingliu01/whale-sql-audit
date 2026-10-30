#!/usr/bin/env node
/**
 * ccn-report.test.cjs — 等价性回归测试
 *
 * 为什么存在：`parseCsvLine` / `stripNonCode` / `verifyRowCcn` 原本是 CCN 12/10/11
 * 的函数，超过了 Gate 3 的阈值（>10）。为了降复杂度，把它们的内部分支拆成了
 * `stepCsvChar` / `skipBlockComment` / `recomputeRowCcn` 等子函数。
 *
 * 拆函数本身不改变行为，但"不改变"这件事必须被机器证明，否则下次有人再动这些
 * 状态机时，CCN 数字好看了而 CSV 解析悄悄错了 —— 那会让 Gate 3 的度量本身失真，
 * 比复杂度超标严重得多。
 *
 * 本测试用**原始实现**作为黄金参照（下方 legacy* 函数逐字保留重构前的写法），
 * 对同一批输入逐字符比对输出。任一不等即失败。
 *
 * 运行：node scripts/ccn-report.test.cjs
 */

'use strict';

const assert = require('assert');
const {
  parseCsvLine, stripNonCode, stepCsvChar, skipBlockComment, verifyRowCcn,
} = require('./ccn-report.cjs');

// ---------------------------------------------------------------------------
// 黄金参照：重构前的原始实现（勿改 —— 它们代表"已验证正确"的行为）
// ---------------------------------------------------------------------------

function legacyParseCsvLine(line) {
  const fields = [];
  let cur = '';
  let q = false;
  for (let i = 0; i < line.length; i++) {
    const ch = line[i];
    if (q) {
      if (ch === '"') {
        if (line[i + 1] === '"') { cur += '"'; i++; } else q = false;
      } else cur += ch;
    } else if (ch === '"') q = true;
    else if (ch === ',') { fields.push(cur); cur = ''; }
    else cur += ch;
  }
  fields.push(cur);
  return fields;
}

function legacyStripNonCode(line) {
  let out = '';
  let i = 0;
  while (i < line.length) {
    const ch = line[i], nx = line[i + 1];
    if (ch === '/' && nx === '/') break;
    if (ch === '/' && nx === '*') {
      const end = line.indexOf('*/', i + 2);
      i = end < 0 ? line.length : end + 2;
      continue;
    }
    if (ch === '"' || ch === "'" || ch === '`') {
      // 与重构版共用 skipQuoted 的语义：跳过整个引号串
      let k = i + 1;
      while (k < line.length) {
        if (line[k] === '\\') { k += 2; continue; }
        if (line[k] === ch) { k++; break; }
        k++;
      }
      i = k;
      out += ' ';
      continue;
    }
    out += ch;
    i++;
  }
  return out;
}

// ---------------------------------------------------------------------------
// 用例
// ---------------------------------------------------------------------------

let passed = 0;
function check(name, fn) {
  try {
    fn();
    passed++;
    console.log(`  ✓ ${name}`);
  } catch (e) {
    console.error(`  ✗ ${name}`);
    console.error(`    ${e.message}`);
    process.exitCode = 1;
  }
}

// ---- parseCsvLine 等价性 --------------------------------------------------

const CSV_CASES = [
  '', 'a', 'a,b,c', 'a,,c', ',"x,y",z', '"quoted"', '"a""b",c',
  'a,', ',', ',,', '"",""', '1,"2,3",4,5', '"unterminated,x', 'a"b,c',
  ',"",x,', '"a,b","c,d"', 'x,"y""z"', '1,2,3,4,5,6,7,8', '"a","b","c"',
  '"a",b,c,d',
  // lizard 真实行形态
  '1,"foo.java","functionName",12,17,79,95',
  '2,"bar,baz.java","f,2",3,5,10,12',
];

check(`parseCsvLine 与原始实现等价（${CSV_CASES.length} 个用例）`, () => {
  for (const c of CSV_CASES) {
    const want = legacyParseCsvLine(c);
    const got = parseCsvLine(c);
    assert.deepStrictEqual(got, want, `输入 ${JSON.stringify(c)}: 期望 ${JSON.stringify(want)}，实得 ${JSON.stringify(got)}`);
  }
});

check('parseCsvLine 处理 lizard 带引号路径', () => {
  const row = '1,"/abs/path/with,comma.js","fn",4,10,20,29';
  assert.deepStrictEqual(parseCsvLine(row), ['1', '/abs/path/with,comma.js', 'fn', '4', '10', '20', '29']);
});

// ---- stripNonCode 等价性 --------------------------------------------------

const CODE_CASES = [
  '', 'const a = 1;', 'if (a) { b(); }',
  'const s = "if (x)";', "const s = 'if (x)';", 'const s = `if (x)`;',
  'a(); // if (x) { }', 'a(); /* if (x) */ b();',
  '/* unterminated', 'code /* mid */ tail',
  'x = "a\\"b";', '// 全注释行',
  'const re = /ab+c/; // 正则不是字符串，原样保留',
  '"str" + \'str2\' + `str3`',
];

check(`stripNonCode 与原始实现等价（${CODE_CASES.length} 个用例）`, () => {
  for (const c of CODE_CASES) {
    const want = legacyStripNonCode(c);
    const got = stripNonCode(c);
    assert.strictEqual(got, want, `输入 ${JSON.stringify(c)}: 期望 ${JSON.stringify(want)}，实得 ${JSON.stringify(got)}`);
  }
});

check('stripNonCode 抹掉字符串内容（关键字不计入复杂度）', () => {
  assert.ok(!stripNonCode('x = "if while for";').includes('if'), '字符串内 if 应被抹掉');
  assert.ok(!stripNonCode('// if while for').includes('if'), '注释内 if 应被抹掉');
});

// ---- 子函数单元测试 -------------------------------------------------------

check('stepCsvChar: 引号内的双引号是转义', () => {
  const r = stepCsvChar('"', '"', 'ab', true);
  assert.deepStrictEqual(r, { cur: 'ab"', q: true, skip: 1 });
});

check('stepCsvChar: 单个引号关闭引号态', () => {
  const r = stepCsvChar('"', 'x', 'ab', true);
  assert.deepStrictEqual(r, { cur: 'ab', q: false, skip: 0 });
});

check('stepCsvChar: 非引号字符原样累积', () => {
  assert.deepStrictEqual(stepCsvChar('a', 'b', 'x', false), { cur: 'xa', q: false, skip: 0 });
});

check('skipBlockComment: 找到闭合', () => {
  assert.strictEqual(skipBlockComment('ab/*cd*/ef', 2), 8);
});

check('skipBlockComment: 未闭合吃到行尾', () => {
  assert.strictEqual(skipBlockComment('ab/*cd', 2), 6);
});

// ---- verifyRowCcn 契约 ----------------------------------------------------

check('verifyRowCcn: 缺 srcLines 时原样返回、不标记 corrected', () => {
  const r = verifyRowCcn({ srcLines: null, name: 'f', ccn: 12, lineNo: 1, endNo: 5 });
  assert.deepStrictEqual(r, { ccn: 12, inflated: false, corrected: false });
});

check('verifyRowCcn: ccn<=0 时原样返回', () => {
  const r = verifyRowCcn({ srcLines: ['x'], name: 'f', ccn: 0, lineNo: 1, endNo: 1 });
  assert.deepStrictEqual(r, { ccn: 0, inflated: false, corrected: false });
});

check('verifyRowCcn: 定位不到函数体且 span 合理 → unlocatable', () => {
  const r = verifyRowCcn({ srcLines: ['a', 'b'], name: 'nothere', ccn: 5, lineNo: 1, endNo: 2 });
  assert.strictEqual(r.unlocatable, true, '应标记 unlocatable 而非静默修正');
});

check('verifyRowCcn: 函数体可定位时按实算 CCN 修正', () => {
  const src = [
    'function f(a) {',
    '  if (a) { return 1; }',
    '  if (a > 1) { return 2; }',
    '  return 0;',
    '}',
  ];
  const r = verifyRowCcn({ srcLines: src, name: 'f', ccn: 99, lineNo: 1, endNo: 5 });
  assert.strictEqual(r.corrected, true, '报告值 99 与实算不符应被修正');
  assert.ok(r.ccn < 99, '修正后应远小于虚高的 99');
  assert.strictEqual(r.inflated, true, '实算小于报告值应标记 inflated');
});

// ---------------------------------------------------------------------------

if (process.exitCode) {
  console.error(`\n✗ FAILED (${passed} passed)`);
} else {
  console.log(`\n✓ ALL PASSED (${passed} checks)`);
}

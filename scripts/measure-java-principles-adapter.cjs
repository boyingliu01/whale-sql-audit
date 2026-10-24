// 精确量化 xp-gate Java 适配器的「方法数」口径缺陷，用于 xp-gate issue 证据。
const fs = require('fs');
const path = require('path');

const ADAPTER = 'C:/Users/think/AppData/Roaming/npm/node_modules/@boyingliu01/xp-gate/principles/adapters/java.ts';

function maskCode(body) {
  return body
    .replace(/"(?:[^"\\\n]|\\[^\n])*"/g, '""')
    .replace(/'(?:[^'\\\n]|\\[^\n])'/g, "''")
    .replace(/\/\*[\s\S]*?\*\//g, (m) => m.replace(/[^\n]/g, ' '))
    .replace(/\/\/.*$/gm, '');
}

const MEMBER_KEYWORDS = new Set([
  'if', 'for', 'while', 'switch', 'catch', 'synchronized', 'return', 'new',
  'super', 'this', 'throw', 'assert', 'do', 'else', 'try', 'finally',
]);

function countMembers(body) {
  const re = /(?<![\w$.])(\w+)\s*\(/g;
  const methods = [];
  let m;
  while ((m = re.exec(body)) !== null) {
    if (!MEMBER_KEYWORDS.has(m[1]) && !methods.includes(m[1])) methods.push(m[1]);
  }
  return methods;
}

function extractBracedBlock(text, fromIndex) {
  const open = text.indexOf('{', fromIndex);
  if (open < 0) return null;
  let depth = 0;
  for (let i = open; i < text.length; i++) {
    if (text[i] === '{') depth++;
    else if (text[i] === '}') {
      depth--;
      if (depth === 0) return text.slice(open, i + 1);
    }
  }
  return null;
}

// 真实方法：签名行（含修饰符/返回类型）+ 紧随的 {
const REAL_METHOD_RE = /^(?:@\w+(?:\([^)]*\))?\s*)?(?:public|private|protected|static|final|abstract|synchronized|native|default)\b[^;{}()=]*?\b(\w+)\s*\([^;{}]*\)\s*(?:throws\s+[\w.,\s]+)?\{/;

function realMethods(source) {
  const masked = maskCode(source);
  const names = [];
  for (const line of masked.split('\n')) {
    const t = line.trim();
    const m = t.match(REAL_METHOD_RE);
    if (m && !['if', 'for', 'while', 'switch', 'catch'].includes(m[1])) names.push(m[1]);
  }
  return names;
}

const roots = process.argv.slice(2);
const rows = [];
function walk(dir) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const abs = path.join(dir, e.name);
    if (e.isDirectory()) walk(abs);
    else if (e.name.endsWith('.java')) analyse(abs);
  }
}

// 类声明正则提到模块级：长正则内联在函数里会把 analyse 的 CCN 推过阈值（Gate 3），
// 而且作为具名常量也更容易核对。
const CLASS_RE = /(public|private|protected)?\s*(abstract|final|static)?\s*class\s+(\w+)\s*(?:<[^<>]*>)?\s*(extends\s+[\w.]+(?:<[^<>]*>)?)?\s*(implements\s+[\w,\s.]+(?:<[^<>]*>)?)?\s*\{/;

/** 统计单个 .java 文件里每个类声明（adapter 口径 vs 真实声明数）。 */
function analyse(abs) {
  const masked = maskCode(fs.readFileSync(abs, 'utf8'));
  const classRe = new RegExp(CLASS_RE.source, 'g');
  let m = classRe.exec(masked);
  while (m !== null) {
    pushRow(m, masked, abs);
    m = classRe.exec(masked);
  }
}

/** 记录一个类声明的两个口径计数；提取不到类体就跳过。 */
function pushRow(match, masked, abs) {
  const body = extractBracedBlock(masked, match.index);
  if (body === null || body === undefined) {
    return;
  }
  rows.push({
    name: match[3],
    counted: countMembers(body).length,
    real: realMethods(body).length,
    file: abs,
  });
}
for (const r of roots) walk(r);
rows.sort((a, b) => b.counted - a.counted);
const top = rows.slice(0, 18);
console.log('class | adapter-counted | real-methods');
for (const r of top) {
  console.log(`${r.name} | ${r.counted} | ${r.real}`);
}
console.log('\ntotal classes:', rows.length);
const over = rows.filter((r) => r.counted > 10);
const overReal = rows.filter((r) => r.real > 10);
console.log('classes with counted > 10:', over.length, '| with real > 10:', overReal.length);

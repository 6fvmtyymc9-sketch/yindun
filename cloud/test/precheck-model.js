#!/usr/bin/env node
/**
 * 换模型兼容性预检（2026-12-04）
 *
 * 背景：线上第二票 deepseek-v4.1-flash 已在华北-北京四下架（ModelArts.81009），
 * 换模型前必须先验「新模型能不能吃同一套提示词、吐不吐得出合法 JSON」，
 * 否则直接跑 TAF-200 全量（35 分钟）是浪费。
 *
 * 设计原则：**调用线上真实的 Pangu 类**（默认 ../src/Pangu.js），
 * 不复制提示词。验的是线上那段代码，不是重写的仿制品。
 *
 * 用法（在 ECS 上跑，直接吃生产 .env）：
 *   node cloud/test/precheck-model.js --model openpangu-2.0-pro --env /opt/yindun/.env
 *
 * 用法（本机跑，显式给 key）：
 *   set MAAS_KEY=xxx && node cloud/test/precheck-model.js --model glm-5.3
 *
 * 只验不跑的冒烟测试：
 *   node cloud/test/precheck-model.js --model dummy --dry
 *
 * 判定门槛：
 *   JSON 解析率 ≥ 95%（解析失败 = 这一票没交，等于白调）
 *   与 DeepSeek 历史结果的一致率（不一致的逐条列出来，人工看是"变聪明"还是"跑偏"）
 *   耗时 P90（/api/report 是同步等待，太慢会拖死上报）
 */

const fs = require('fs');
const path = require('path');

// ---------- 参数 ----------
function parseArgs(argv) {
  const a = { n: 50, gap: 700, timeout: 30000, path: 'analyzeSms', retry: 3 };
  for (let i = 2; i < argv.length; i++) {
    const k = argv[i];
    const v = argv[i + 1];
    if (k === '--model') { a.model = v; i++; }
    else if (k === '--key') { a.key = v; i++; }
    else if (k === '--url') { a.url = v; i++; }
    else if (k === '--env') { a.env = v; i++; }
    else if (k === '--input') { a.input = v; i++; }
    else if (k === '--baseline') { a.baseline = v; i++; }
    else if (k === '--out') { a.out = v; i++; }
    else if (k === '--pangu') { a.pangu = v; i++; }
    else if (k === '--n') { a.n = Number(v); i++; }
    else if (k === '--gap') { a.gap = Number(v); i++; }
    else if (k === '--timeout') { a.timeout = Number(v); i++; }
    else if (k === '--retry') { a.retry = Number(v); i++; }
    else if (k === '--path') { a.path = v; i++; }
    else if (k === '--dry') { a.dry = true; }
    else if (k === '--help' || k === '-h') { a.help = true; }
  }
  return a;
}

const A = parseArgs(process.argv);

if (A.help || !A.model) {
  console.log(`
用法: node precheck-model.js --model <模型名> [选项]

  --model    必填，如 openpangu-2.0-pro / glm-5.3 / qwen3-32b
  --env      从 dotenv 文件读 MAAS_KEY / MAAS_URL（ECS 上用 /opt/yindun/.env）
  --key      MaaS API Key（也可用环境变量 MAAS_KEY）
  --url      接口地址，默认 https://api.modelarts-maas.com/v2/chat/completions
  --input    CSV 题库，默认 B 组 50 条真实正常短信
  --baseline DeepSeek 历史逐条结果，用于算一致率
  --out      输出 jsonl，默认 cloud/test/model_precheck_<model>_<时间>.jsonl
  --pangu    Pangu 类路径，默认 ../src/Pangu.js（指向线上代码）
  --n        取前 N 条，默认 50
  --gap      两条间隔毫秒，默认 700（MaaS 限流 4/s）
  --path     analyzeSms（默认，短信第二票）或 reviewSms
  --retry    429 重试次数，默认 3
  --dry      不发请求，只验 CSV 解析与题面，用于调试
`);
  process.exit(A.help ? 0 : 2);
}

// ---------- dotenv ----------
if (A.env) {
  const txt = fs.readFileSync(A.env, 'utf8');
  txt.split(/\r?\n/).forEach(line => {
    const m = /^\s*([A-Z0-9_]+)\s*=\s*(.*)$/.exec(line);
    if (!m) return;
    let v = m[2].trim();
    if ((v.startsWith('"') && v.endsWith('"')) || (v.startsWith("'") && v.endsWith("'"))) {
      v = v.slice(1, -1);
    }
    if (process.env[m[1]] == null) process.env[m[1]] = v;
  });
}

// ---------- CSV（RFC4180 最小实现，含引号内逗号/换行） ----------
function parseCsv(text) {
  const s = text.replace(/^\uFEFF/, '');
  const rows = [];
  let row = [], cell = '', q = false;
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    if (q) {
      if (c === '"') {
        if (s[i + 1] === '"') { cell += '"'; i++; } else { q = false; }
      } else cell += c;
    } else if (c === '"') q = true;
    else if (c === ',') { row.push(cell); cell = ''; }
    else if (c === '\n') { row.push(cell); rows.push(row); row = []; cell = ''; }
    else if (c === '\r') { /* skip */ }
    else cell += c;
  }
  if (cell.length || row.length) { row.push(cell); rows.push(row); }
  const head = rows.shift() || [];
  return rows
    .filter(r => r.some(x => String(x).trim() !== ''))
    .map(r => {
      const o = {};
      head.forEach((h, i) => { o[h.trim()] = (r[i] || '').trim(); });
      return o;
    });
}

// ---------- 默认路径 ----------
const REPO = path.resolve(__dirname, '../..');
const DEF_INPUT = path.join(REPO, 'cloud/test/lora_20261123/r4/短文本B组50_成品_20261125.csv');
const INPUT = A.input || DEF_INPUT;

// baseline 默认在仓库外（原始作业目录），存在才用
const DEF_BASELINES = [
  'D:/华为ict/短文本_我写B组_20261125/成品/product_b50_result.jsonl',
];
const BASELINE = A.baseline || DEF_BASELINES.find(p => fs.existsSync(p)) || null;

function stamp() {
  const d = new Date();
  const p = n => String(n).padStart(2, '0');
  return `${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}`;
}

function pct(x, d = 1) { return (x * 100).toFixed(d) + '%'; }
function quantile(arr, q) {
  if (!arr.length) return 0;
  const a = arr.slice().sort((x, y) => x - y);
  const pos = (a.length - 1) * q;
  const lo = Math.floor(pos), hi = Math.ceil(pos);
  return lo === hi ? a[lo] : a[lo] + (a[hi] - a[lo]) * (pos - lo);
}

(async function main() {
  // 1) 读题
  if (!fs.existsSync(INPUT)) {
    console.error(`✗ 题库不存在：${INPUT}`);
    process.exit(2);
  }
  const rows = parseCsv(fs.readFileSync(INPUT, 'utf8')).slice(0, A.n);
  if (!rows.length) { console.error('✗ 题库解析为空'); process.exit(2); }
  const bad = rows.filter(r => !r['正文']).length;
  console.log(`题库：${path.basename(INPUT)}  取 ${rows.length} 条${bad ? `  ⚠️ ${bad} 条正文为空` : ''}`);

  // 2) 载入线上 Pangu 类
  const panguPath = A.pangu || path.join(REPO, 'cloud/src/Pangu.js');
  if (!fs.existsSync(panguPath)) { console.error(`✗ 找不到 ${panguPath}`); process.exit(2); }
  const { Pangu } = require(panguPath);

  const model = A.model;
  const p = new Pangu({
    model,
    key: A.key || process.env.MAAS_KEY || process.env.PANGU_KEY || '',
    url: A.url || process.env.MAAS_URL || undefined,
    timeout: A.timeout,
  });

  console.log(`代码：${panguPath}`);
  console.log(`模型：${model}`);
  console.log(`接口：${p.url}`);
  console.log(`Key ：${p.enabled ? '已配置（' + p.key.slice(0, 6) + '…）' : '❌ 未配置'}`);

  if (A.dry) {
    console.log('\n[dry] 不发请求。前 2 条题面：');
    rows.slice(0, 2).forEach(r => console.log(`  ${r['编号']} [${r['类型']}] ${String(r['正文']).slice(0, 40)}…`));
    console.log('[dry] CSV 解析正常，脚本可用。');
    return;
  }
  if (!p.enabled) { console.error('✗ 没有 Key，无法调用。用 --env 或 --key 指定。'); process.exit(2); }

  // 3) 逐条调用（顺序 + 间隔，避免 429）
  const out = [];
  let parseFail = 0, errCount = 0;
  const lat = [];
  const errSamples = [];

  for (let i = 0; i < rows.length; i++) {
    const r = rows[i];
    const text = r['正文'];
    let rec = { id: r['编号'], type: r['类型'], model, ok: false, ms: 0, err: '' };
    const t0 = Date.now();

    for (let attempt = 0; attempt <= A.retry; attempt++) {
      try {
        let res = null;
        if (A.path === 'reviewSms') {
          // reviewSms(body, localScore)：localScore 用规则分，这里没有规则引擎，传 0
          res = await p.reviewSms({ text }, 0);
        } else {
          res = await p.analyzeSms({ text });
        }
        rec.ms = Date.now() - t0;
        if (!res) { rec.err = '解析失败或返回 null'; }
        else {
          rec.ok = true;
          rec.isFraud = !!res.isFraud;
          rec.stage = res.stage;
          rec.stageName = res.stageName || '';
          rec.type2 = res.type || '';
          rec.reason = (res.reason || '').slice(0, 60);
        }
        break;
      } catch (e) {
        rec.ms = Date.now() - t0;
        rec.err = String(e && e.message || e).slice(0, 160);
        const retryable = /429|rate|限流|too many/i.test(rec.err);
        if (retryable && attempt < A.retry) {
          await sleep(1000 * (attempt + 1) * 2);
          continue;
        }
        break;
      }
    }

    if (!rec.ok && !rec.err) rec.err = '未知失败';
    if (rec.ok) lat.push(rec.ms); else { errCount++; if (errSamples.length < 5) errSamples.push(`${rec.id}: ${rec.err}`); }
    out.push(rec);

    const tag = rec.ok ? `stage=${rec.stage} ${rec.isFraud ? '判诈骗(误报)' : '判正常'}` : `失败 ${rec.err.slice(0, 50)}`;
    process.stdout.write(`[${i + 1}/${rows.length}] ${rec.id} ${rec.ms}ms ${tag}\n`);
    if (i < rows.length - 1) await sleep(A.gap);
  }

  // 4) 汇总
  const n = out.length;
  const okN = n - errCount;
  const fp = out.filter(x => x.ok && x.isFraud).length;
  const fpS4 = out.filter(x => x.ok && x.isFraud && x.stage >= 4).length;

  console.log('\n' + '='.repeat(64));
  console.log(`模型 ${model}  ·  题库 B 组（50 条全是真实正常短信，"判诈骗"= 误报）`);
  console.log('-'.repeat(64));
  console.log(`JSON 解析率   ${okN}/${n} = ${pct(okN / n)}   门槛 ≥95%  ${okN / n >= 0.95 ? '✅' : '❌'}`);
  console.log(`误报（判诈骗） ${fp}/${n} = ${pct(fp / n)}` + (fpS4 ? `   其中 S4 会弹红屏 ${fpS4} 条` : ''));
  console.log(`耗时          中位 ${quantile(lat, 0.5)}ms  P90 ${quantile(lat, 0.9)}ms  最长 ${lat.length ? Math.max(...lat) : 0}ms`);
  if (errSamples.length) {
    console.log('失败样例：');
    errSamples.forEach(s => console.log('  ' + s));
    const allErr = out.filter(x => !x.ok).map(x => x.err).join(' ');
    if (/81004|未开通|not.*open/i.test(allErr)) console.log('  ⚠️ 出现 81004「未开通」→ 该模型还没在 MaaS 控制台开通，先开通再跑');
    if (/81009|does not exist|not found/i.test(allErr)) console.log('  ⚠️ 出现 81009/不存在 → 该模型在该区域已下架或名字写错');
  }

  // 5) 与 DeepSeek 历史结果比对
  if (BASELINE && fs.existsSync(BASELINE)) {
    const base = {};
    fs.readFileSync(BASELINE, 'utf8').split(/\r?\n/).forEach(l => {
      if (!l.trim()) return;
      try { const d = JSON.parse(l); if (d.id) base[d.id] = d; } catch (_) {}
    });
    const cmp = out.filter(x => x.ok && base[x.id]);
    const same = cmp.filter(x => !!base[x.id].isFraud === x.isFraud).length;
    console.log('-'.repeat(64));
    console.log(`与 DeepSeek 历史结果一致  ${same}/${cmp.length} = ${cmp.length ? pct(same / cmp.length) : '—'}`);
    console.log(`DeepSeek 当时误报 ${Object.values(base).filter(d => d.isFraud).length}/${Object.keys(base).length}`);
    const diff = cmp.filter(x => !!base[x.id].isFraud !== x.isFraud);
    if (diff.length) {
      console.log(`判定翻转 ${diff.length} 条：`);
      diff.slice(0, 10).forEach(x => {
        console.log(`  ${x.id} [${x.type}] ${base[x.id].isFraud ? 'DeepSeek判诈骗' : 'DeepSeek判正常'} → 新模型${x.isFraud ? '判诈骗' : '判正常'}（stage ${x.stage}）`);
      });
      if (diff.length > 10) console.log(`  ……另 ${diff.length - 10} 条见结果文件`);
    }
  } else {
    console.log('-'.repeat(64));
    console.log('（未找到 DeepSeek 历史结果，跳过一致率。用 --baseline 指定）');
  }

  // 6) 落盘
  const outPath = A.out || path.join(__dirname, `model_precheck_${model.replace(/[^\w.-]/g, '_')}_${stamp()}.jsonl`);
  fs.writeFileSync(outPath, out.map(x => JSON.stringify(x)).join('\n') + '\n', 'utf8');
  console.log('-'.repeat(64));
  console.log(`结果：${outPath}`);
  console.log('='.repeat(64));
  const pass = okN / n >= 0.95;
  console.log(pass ? '结论：JSON 解析率过门槛，可以进 TAF-200 全量。' : '结论：解析率不够，不建议上全量；先查提示词/思考链/输出长度。');
  process.exit(pass ? 0 : 1);
})();

function sleep(ms) { return new Promise(r => setTimeout(r, ms)); }

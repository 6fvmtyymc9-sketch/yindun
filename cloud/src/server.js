'use strict';
/**
 * ============================================================================
 *  server.js —— 银盾云端服务入口
 * ----------------------------------------------------------------------------
 *  职责：
 *    1. 托管演示页面（public/）
 *    2. 提供事件上报接口 POST /api/event
 *    3. 提供子女端实时推送 SSE /api/stream
 *    4. 提供规则热更新 /api/rules（A 线改完立刻生效，不用重新部署）
 *
 *  一条原则：任何外部依赖（RDS / Redis / 盘古）挂了，服务本身不能挂。
 *  演示现场断网也要能跑完整流程。
 * ============================================================================
 */

const path = require('path');
const fs = require('fs');
const crypto = require('crypto');
require('./env'); // 加载 .env（Key 等敏感配置，已排除出仓库）
const express = require('express');

const { Judge, loadRules } = require('./Judge');
const { State } = require('./State');
const { Db } = require('./Db');
const { Pangu } = require('./Pangu');
const { Guard } = require('./Guard');
const { Drill } = require('./Drill');
const { RateLimit, clientIp } = require('./RateLimit');
const { registerCallAudio } = require('./CallAudio');
const { Sft } = require('./Sft');
const { Ocr } = require('./Ocr');
const { registerVoice } = require('./Voice');
const { registerPairs } = require('./Pairs');

const PORT = Number(process.env.PORT || 8080);

// AI 接口的每日额度。0 = 不限。改 .env 重启即可，不用动代码。
// 为什么是这两个数：一次演示 /api/report 大概点 5~10 次、一局演练 10~20 轮，
// 一天录几遍视频也够；真被脚本刷，一天最多也就花掉几十块钱，兜得住。
const REPORT_PER_DAY = Number(process.env.RATE_REPORT_PER_DAY || 60);
const DRILL_TURN_PER_DAY = Number(process.env.RATE_DRILL_TURN_PER_DAY || 300);
const TRUST_PROXY = String(process.env.TRUST_PROXY || '') === '1';
const ROOT = path.join(__dirname, '..');

// ============================================================================
//  一、加载规则
// ============================================================================

const RULE_FILE = process.env.RULES_FILE || path.join(ROOT, 'config', 'rules.json');

function readRules() {
  try {
    return loadRules(RULE_FILE);
  } catch (e) {
    console.error('[Rules] 读取失败：', e.message);
    // 最后的兜底：一份最小可用规则，保证服务起得来
    return {
      sms_keywords: [
        { word: '安全账户', weight: 40, tag: 'S4' },
        { word: '别告诉家里人', weight: 45, tag: 'S3' },
      ],
      sms_negative: [],
      stages: { S0: { name: '无风险', need: 0 }, S1: { name: '套近乎', need: 15 }, S2: { name: '吓唬', need: 40 }, S3: { name: '隔离', need: 70 }, S4: { name: '要钱', need: 90 } },
      levels: { watch: 25, warn: 45, high: 70, block: 90 },
      combos: [],
      silence: {},
    };
  }
}

let currentRules = readRules();
let judge = new Judge(currentRules);
console.log('[Rules] 已加载，词条', currentRules.sms_keywords.length, '组合判据', (currentRules.combos || []).length);

// ============================================================================
//  二、连接依赖（失败即降级，不阻塞启动）
// ============================================================================

let redis = null;
async function initRedis() {
  const url = process.env.REDIS_URL;   // 如 redis://user:pass@host:6379/0
  if (!url) {
    console.warn('[Redis] 未配置 REDIS_URL，使用进程内存');
    return null;
  }
  try {
    const Redis = require('ioredis');
    const r = new Redis(url, {
      maxRetriesPerRequest: 1,
      retryStrategy: (t) => (t > 3 ? null : 300),   // 连不上就别一直重试
      lazyConnect: false,
    });
    r.on('error', (e) => console.warn('[Redis]', e.message));
    await new Promise((res, rej) => {
      r.once('ready', res);
      r.once('error', rej);
      setTimeout(() => rej(new Error('连接超时')), 3000);
    });
    console.log('[Redis] 连接成功');
    return r;
  } catch (e) {
    console.warn('[Redis] 连接失败，降级内存：', e.message);
    return null;
  }
}

let pool = null;
function initPool() {
  const host = process.env.RDS_HOST;
  if (!host) {
    console.warn('[RDS] 未配置 RDS_HOST，使用内存存储');
    return null;
  }
  try {
    const mysql = require('mysql2/promise');
    const p = mysql.createPool({
      host,
      port: Number(process.env.RDS_PORT || 3306),
      user: process.env.RDS_USER || 'root',
      password: process.env.RDS_PASS || '',
      database: process.env.RDS_DB || 'yindun',
      waitForConnections: true,
      connectionLimit: 5,
      connectTimeout: 4000,
      charset: 'utf8mb4',
    });
    return p;
  } catch (e) {
    console.warn('[RDS] 创建连接池失败：', e.message);
    return null;
  }
}

// ============================================================================
//  三、组装
// ============================================================================

const pangu = new Pangu();
/**
 * 反诈专用模型（AntiFraud-SFT）：听音频的第三票。
 * SFT_URL 留空就是不启用 —— 它 16GB、要 GPU，ECS 那台 2 核 2GB 放不下。
 * 在能跑推理的机器上起 tools/sft_server.py，把地址填进 .env 就接上了。
 */
const sft = new Sft();
/**
 * 文字识别（OCR）：把"老人只发一张截图、不打字"这条路接回规则层。
 *
 * 【为什么现在必须有它】规则只认文字。截图上报原本全靠多模态大模型看图，
 * 一旦 MaaS 拿掉（老师方案 B 段），云端就没有任何模块能读懂图片，
 * `local` 会是 null，"只发截图"这个入口直接变成"什么都没识别出来"。
 * OCR 补的就是这块：截图 → 文字 → 同一条规则链。
 *
 * 没配 AK/SK 时 enabled=false，报告链路行为与接入前完全一致（不报错、不降级）。
 */
const ocr = new Ocr();
const state = new State(null);   // 等 redis 连上后再注入
const db = new Db(null);
const drill = new Drill({ pangu, db });   // AI 模拟演练（定期）
const rateLimit = new RateLimit(null);    // Redis 连上后再注入

/** SSE 订阅表：elderId → Set(res) */
const streams = new Map();

const guard = new Guard({
  judge,
  state,
  db,
  pangu,
  onPush: (elderId, payload) => {
    const set = streams.get(elderId);
    if (!set) return;
    const line = `data: ${JSON.stringify(payload)}\n\n`;
    for (const res of set) {
      try { res.write(line); } catch (e) { set.delete(res); }
    }
  },
});

// ============================================================================
//  四、Web 服务
// ============================================================================

const app = express();
// 身份识别（老人端密钥 / 子女端配对凭证）+ 配对接口：必须最先注册
const pairing = registerPairs(app, express);

// 通话录音复盘：自带 40mb 的 body 上限，必须注册在全局 express.json 之前
registerCallAudio(app, { getJudge: () => judge, pangu, db, pushTo, sft });

app.use(express.json({ limit: '12mb' }));
app.use(pairing.guard);   // body 里的 elderId 不能冒充别的老人   // 要收 base64 截图，默认 256kb 不够

// 亲情语音盾：子女录的那一句话。必须放在 pairing.guard 之后 ——
// 老人端只能取自己配对的那份，elderId 由身份中间件改写，不认 query 里填的
const voice = registerVoice(app, { dir: path.join(ROOT, 'data', 'voice') });
app.use(express.static(path.join(ROOT, 'public'), { etag: false }));

// ============================================================================
//  AI 接口限流：按 IP、按北京时间每天清零
// ----------------------------------------------------------------------------
//  只拦"花钱"的两个接口（/api/report 截图复审、/api/drill/turn 演练对练）。
//  其余接口不花钱，拦了反而影响演示。
//
//  【为什么超额返回 200 而不是 429】
//    App 里的 DrillNet.request 遇到非 2xx 直接返回 null，
//    老人手机上就会显示"连不上云端，检查一下 WiFi"——
//    可她明明连着网，这是假信息。返回 200 + ok:false，
//    App 原样把 msg 弹出来，客户端一个字都不用改、不用重新打包。
//    同时用 X-RateLimit-* 头把状态告诉懂行的调用方。
//
//  【为什么限流器自己出错时放行】
//    见 RateLimit.js 里的说明：宁可漏扣一次额度，不能让人按了没反应。
// ============================================================================
async function withinQuota(req, res, bucket, perDay, label, tip) {
  if (!perDay || perDay <= 0) return true;

  let r;
  try {
    r = await rateLimit.check(bucket, clientIp(req, TRUST_PROXY), perDay);
  } catch (e) {
    console.warn('[RateLimit] 计数异常，本次放行：', e.message);
    return true;
  }

  res.setHeader('X-RateLimit-Limit', String(r.limit));
  res.setHeader('X-RateLimit-Remaining', String(Math.max(0, r.limit - r.used)));
  res.setHeader('X-RateLimit-Reset', String(Math.ceil(r.resetAt / 1000)));
  if (r.allowed) return true;

  console.warn('[RateLimit] ' + clientIp(req, TRUST_PROXY) + ' 超出「' + label + '」日额度 '
      + r.limit + ' 次，已拒绝');
  res.status(200).json({
    ok: false,
    code: 'RATE_LIMITED',
    msg: '今天的' + label + '次数用完了（每天 ' + r.limit + ' 次），明天零点恢复。' + (tip || ''),
    limit: r.limit,
    used: r.used,
    resetAt: r.resetAt,
  });
  return false;
}

// ---------- 健康检查（部署后第一个要打的接口）----------
// ---------------------------------------------------------------- 构建指纹 --
/**
 * 给"这次跑的是哪份代码"一个可对比的指纹。
 *
 * 【为什么要有】2026-11-20 定：赛题第 3 条要求「用智能体 + Skills 把作品部署到
 *   华为云」，我们现在的部署是手工 scp + systemd。要证明"真的换了一版上去"，
 *   光看 /api/health 返回 200 不够 —— 重启一下也是 200，什么都没变。
 *   所以把 src/*.js 的内容 md5 和最新修改时间暴露出来：
 *   部署前取一次、部署后取一次，两个数一变，就是"文件真被替换了"。
 *   只暴露指纹，不暴露路径与内容，无鉴权的接口上放这个安全。
 */
function buildStamp() {
  const dir = __dirname;
  const h = crypto.createHash('md5');
  let newest = 0;
  let n = 0;
  try {
    const files = fs.readdirSync(dir).filter(f => f.endsWith('.js')).sort();
    for (const f of files) {
      const p = path.join(dir, f);
      h.update(fs.readFileSync(p));
      const m = fs.statSync(p).mtimeMs;
      if (m > newest) newest = m;
      n += 1;
    }
  } catch (e) {
    return { error: String(e.message || e) };
  }
  return {
    codeId: h.digest('hex').slice(0, 12),                                  // 代码内容指纹
    files: n,
    codeAt: newest ? new Date(newest).toISOString() : null,                // 最后一次改动
    startedAt: new Date(Date.now() - process.uptime() * 1000).toISOString(), // 进程启动时刻
    node: process.version,
  };
}
const BUILD = buildStamp();   // 启动时算一次，之后不变

app.get('/api/health', async (req, res) => {  const [rulesVer, stats, statsAll, sftSt] = await Promise.all([
    db.latestRules().catch(() => null),
    db.stats('demo').catch(() => ({ events: 0, alerts: 0 })),
    // 全库口径。迁移 RDS 的验收靠它：清完 demo 后 stats 恒为 0，只剩它能对账。
    db.statsAll().catch(() => null),
    sft.ping(),   // 专用模型的真实状态：没配就说没配，不要装作有
  ]);
  // 【为什么不回 SFT_URL】这个接口没有鉴权，谁都能打。而专用模型跑在校内 GPU 上，
  // 地址本身就是不该出现在公网响应里的东西（脱了校区也访问不到，但没必要白给）。
  // 要核对地址有没有填对，看服务启动日志或 .env，或用 /api/callaudio/ping 的 enabled。
  delete sftSt.url;
  res.json({
    ok: true,
    time: new Date().toISOString(),
    build: BUILD,          // 部署前后各取一次，用于证明"确实换了版本"
    rules: { version: (rulesVer && rulesVer.version) || currentRules.version || 'file', keywords: currentRules.sms_keywords.length },
    storage: { rds: db.online, redis: !!redis },
    model: { enabled: pangu.enabled, model: pangu.model },
    sft: sftSt,
    ocr: ocr.status(),   // 截图上报能不能转成文字，看这里；enabled 只表示配了 AK/SK，不发真请求
    limits: { reportPerDay: REPORT_PER_DAY, drillTurnPerDay: DRILL_TURN_PER_DAY, trustProxy: TRUST_PROXY },
    voice: { families: voice.stats() },   // 有多少位老人的家人录过提醒语音
    stats,        // 演示账号（elder_id='demo'）那一份，子女端演示用
    statsAll,     // 全库总数，迁移验收用；清掉 demo 后 stats 会变 0，这一份不会
  });
});

// ---------- 事件上报：整个系统的唯一入口 ----------
/**
 * POST /api/event
 * body: { elderId, type, ...data }
 * 返回：{ level, ui, pushed, alert? }
 */
app.post('/api/event', async (req, res) => {
  const body = req.body || {};
  const elderId = body.elderId || 'demo';
  const type = body.type;
  if (!type) return res.status(400).json({ ok: false, msg: '缺少 type' });

  try {
    const r = await guard.handle(elderId, type, body);
    res.json({ ok: true, ...r });
  } catch (e) {
    console.error('[event]', e);
    res.status(500).json({ ok: false, msg: e.message });
  }
});

// ---------- 端侧已判定预警的上报 ----------
/**
 * 安卓原生侧判完级之后，把"结论"推上来，云端只做两件事：落库 + 转推子女端。
 *
 * 【为什么不复用 /api/event】
 *   手机上的 Judge 已经判过一次了。如果走 /api/event，云端会拿自己那份 rules
 *   再判一次 —— 两边结论不一致时就会出现"手机已经盖屏了、云端说没事"，
 *   子女端看到的和老人端经历的完全是两回事。所以这个口子只收结论，不重判。
 *
 * 【历史 bug】
 *   Notifier.java 第 221 行一直 POST 的是 /api/alert，但后端从来没有这个路由，
 *   手机端每次上报都是 404，又被 catch 静默吞掉 —— 表现就是
 *   "手机上明明弹了预警，电脑上的子女端一条也收不到"。
 */
/** 时间戳 → HH:MM；不是今天就带上月-日。用于"补发"标注。 */
function stampOf(ts) {
  const d = new Date(ts);
  const now = new Date();
  const hm = String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');
  const sameDay = d.getFullYear() === now.getFullYear()
    && d.getMonth() === now.getMonth() && d.getDate() === now.getDate();
  return sameDay ? hm : `${d.getMonth() + 1}-${d.getDate()} ${hm}`;
}

app.post('/api/alert', async (req, res) => {
  const b = req.body || {};
  const elderId = b.elderId || 'demo';
  const LEVELS = ['watch', 'warn', 'high', 'block'];
  const level = LEVELS.indexOf(String(b.level)) >= 0 ? String(b.level) : 'watch';
  const title = String(b.title || '').slice(0, 120);
  const why = String(b.why || '').slice(0, 500);
  const channel = b.channel === 'push+call' ? 'push+call' : 'push';

  // ---------- 事件归组（功能⑤ 事件回放）----------
  // callId：老人端在通话开始时生成，这一场里的每条上报都带着它。
  // kind：事件类型，子女端据此决定时间轴上的图标和顺序。
  // 两个都做白名单校验：这是会被渲染到页面上的字段，不接受任意字符串。
  const rawCallId = String(b.callId || '');
  const callId = /^[A-Za-z0-9_-]{4,40}$/.test(rawCallId) ? rawCallId : null;
  const KINDS = ['ring', 'offhook', 'ask5', 'code', 'bank', 'shield',
                 'call_child', 'review', 'judge', 'sms', 'install'];
  const kind = KINDS.indexOf(String(b.kind)) >= 0 ? String(b.kind) : null;

  // ---------- 断网补发 ----------
  // 手机上报失败会存本地队列，联网后重发，并带上事件真正发生的时间戳 at。
  // 【为什么必须标出来】补发到达时，子女端如果不加说明，看起来就是
  // "妈妈刚刚打开了手机银行"——那是没发生的事。真实情况是十几分钟前发生的。
  // 【为什么 at 要做边界检查】手机时间可能被改过（老人机常见）。
  // 只接受"过去 7 天内、未来 5 分钟以内"的时间戳，超出就当没传，用服务器时间。
  const rawAt = Number(b.at) || 0;
  const now = Date.now();
  const at = (rawAt > now - 7 * 24 * 3600e3 && rawAt < now + 5 * 60e3) ? rawAt : 0;
  const lagMs = at > 0 ? now - at : 0;
  const lateNote = lagMs > 60000 ? `（断网补发，实际发生于 ${stampOf(at)}）` : '';
  let body = String(b.body || '').slice(0, 500);
  if (lateNote) body = body.slice(0, 460) + lateNote;

  if (!title && !body) {
    return res.status(400).json({ ok: false, msg: 'title 和 body 不能都为空' });
  }

  try {
    // 补发的旧消息按真实发生时间入库，子女端时间线才不会把 18:42 的事排到 21:00
    const id = await db.addAlert({ elderId, level, title, body, why, channel, at, callId, kind });
    const d = new Date();
    const hhmm = String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');

    // 转推给所有开着子女端页面的浏览器（SSE）
    pushTo(elderId, {
      type: 'alert', alertId: id, level, title, body,
      summary: null, why, channel, time: hhmm,
      // 带上归组信息，子女端才能立刻给"正在发生"的这场显示时间轴，
      // 不用等用户刷新页面
      callId, kind,
    });

    // ---------- 阻断/高危：补一句 AI 人话 ----------
    // 【为什么这条路径原来没有摘要】
    // /api/alert 收到的是手机算完的结论（App 本地判定，断网也能用），
    // 云端只落库转推、不重新判级，所以走不到 Guard 里那段摘要逻辑，
    // 子女端看到的阻断卡摘要永远是空的。
    //
    // 【铁律照旧】绝不 await：卡片必须立刻推出去，摘要晚 10 秒到没关系。
    // 先落库再推，刷新才不丢。
    if ((level === 'block' || level === 'high') && pangu.enabled) {
      const lines = [`手机上报：${title}`, `细节：${body}`];
      if (why) lines.push(`判据：${why}`);
      pangu.explain(lines, '妈妈').then(async (s) => {
        if (!s) return;
        await db.setAlertSummary(id, s);
        pushTo(elderId, { type: 'summary', level, alertId: id, summary: s, time: hhmm });
        console.log(`[alert] 摘要回填 #${id} ${s}`);
      }).catch((e) => console.warn('[alert] 摘要失败', e.message));
    }

    res.json({ ok: true, id, pushed: true });
  } catch (e) {
    console.error('[alert]', e);
    res.status(500).json({ ok: false, msg: e.message });
  }
});

/* ---------- 运维告警（仅本机） ----------
   第三票掉线等运维事件由 sft_watch.sh 每 5 分钟探测后调用。
   不对公网开放，也不走老人/子女身份校验；只写固定运维桶 ops-watch，
   避免污染 demo 演示数据。 */
app.post("/api/ops/watch-alert", async (req, res) => {
  const local = ["127.0.0.1", "::1", "::ffff:127.0.0.1"].includes(req.socket.remoteAddress);
  if (!local) return res.status(403).json({ ok: false, msg: "仅限本机调用" });
  const b = req.body || {};
  const level = b.level === "warn" ? "warn" : "watch";
  const title = String(b.title || "").slice(0, 120);
  const body = String(b.body || "").slice(0, 500);
  if (!title && !body) return res.status(400).json({ ok: false, msg: "title 和 body 不能都为空" });
  try {
    const elderId = "ops-watch";
    const id = await db.addAlert({ elderId, level, title, body, why: "", channel: "push" });
    const d = new Date();
    const hhmm = String(d.getHours()).padStart(2, "0") + ":" + String(d.getMinutes()).padStart(2, "0");
    pushTo(elderId, { type: "alert", alertId: id, level, title, body, summary: null, why: "", channel: "push", time: hhmm });
    res.json({ ok: true, id, pushed: true });
  } catch (e) {
    console.error("[ops/watch-alert]", e);
    res.status(500).json({ ok: false, msg: e.message });
  }
});

// ---------- 子女端实时订阅 ----------
app.get('/api/stream', (req, res) => {
  const elderId = req.query.elderId || 'demo';
  res.setHeader('Content-Type', 'text/event-stream');
  res.setHeader('Cache-Control', 'no-cache');
  res.setHeader('Connection', 'keep-alive');
  res.setHeader('X-Accel-Buffering', 'no');   // 关掉 nginx 缓冲
  res.flushHeaders();

  if (!streams.has(elderId)) streams.set(elderId, new Set());
  streams.get(elderId).add(res);

  // 心跳，防止中间层掐断空闲连接
  const hb = setInterval(() => {
    try { res.write(': ping\n\n'); } catch (e) { /* 忽略 */ }
  }, 15000);

  res.on('close', () => {
    clearInterval(hb);
    const set = streams.get(elderId);
    if (set) set.delete(res);
  });
});

// ---------- 子女端历史预警 ----------
app.get('/api/alerts', async (req, res) => {
  const elderId = req.query.elderId || 'demo';
  const limit = Number(req.query.limit || 20);
  res.json({ ok: true, list: await db.listAlerts(elderId, limit) });
});

// ============================================================================
//  子女远程干预：把子女的动作变成老人手机上立刻发生的事
// ----------------------------------------------------------------------------
//  两个动作：
//    nudge —— 老人手机全屏弹蓝屏「女儿正在联系您，请先不要操作」+ 持续振动
//    lock  —— 开一个 30 分钟的风险窗口，这段时间老人打开手机银行就盖红屏
//
//  【为什么指令也要留一份】推送是"尽力而为"：老人手机可能刚好在电梯里、
//    后台被国产 ROM 杀了、SSE 断着。子女按了按钮却什么都没发生，是最糟的体验 ——
//    她会以为"我已经提醒过妈妈了"，然后放心地不再打电话。
//    所以每条指令都存下来，老人端上线后靠 /api/command/poll 把没收到过的补齐。
//
//  【身份】子女端必须带配对凭证（X-Yd-Child），只能指挥自己配对的那位老人。
// ============================================================================
const commands = new Map();      // elderId -> [{id, action, minutes, at}]
let cmdSeq = 1;

app.post('/api/command', async (req, res) => {
  const b = req.body || {};
  const elderId = req.yd.elderId || b.elderId || 'demo';
  const action = String(b.action || '').trim();
  if (action !== 'nudge' && action !== 'lock') {
    return res.status(400).json({ ok: false, msg: 'action 只能是 nudge（提醒）或 lock（锁定转账）' });
  }
  // 时间夹在 5~120 分钟：太短起不到作用，太长等于把老人的手机锁死
  const minutes = Math.min(120, Math.max(5, Number(b.minutes) || 30));
  // 老人屏幕上那句"X 正在联系您"里的 X。子女端不填就叫"家人" ——
  // 我们不知道对面是女儿还是儿子，猜一个就是替用户编造。
  const from = String(b.from || '').trim().slice(0, 12) || '家人';
  const cmd = { id: cmdSeq++, action, minutes, at: Date.now(), from };
  const list = commands.get(elderId) || [];
  list.push(cmd);
  while (list.length > 20) list.shift();   // 只留最近 20 条，内存不涨
  commands.set(elderId, list);

  const online = (streams.get(elderId) || new Set()).size;
  pushTo(elderId, { type: 'command', id: cmd.id, action, minutes, at: cmd.at, from });
  console.log(`[command] ${elderId} ← ${action}${action === 'lock' ? ' ' + minutes + ' 分钟' : ''}（在线端 ${online}）`);

  res.json({
    ok: true, id: cmd.id, action, minutes, online,
    // 这句是给子女端原样显示的：不能明明没送到还说"已提醒"
    msg: online > 0 ? '已送达老人手机' : '已下达，老人手机当前不在线，联网后会自动执行',
  });
});

/** 老人端兜底轮询：把 after 之后没收到过的指令取走 */
app.get('/api/command/poll', (req, res) => {
  const elderId = req.yd.elderId || req.query.elderId || 'demo';
  const after = Number(req.query.after || 0) || 0;
  const list = (commands.get(elderId) || []).filter(c => c.id > after);
  res.json({ ok: true, list, now: Date.now() });
});

// ---------- 熟人标记 ----------
app.post('/api/known', async (req, res) => {
  const elderId = (req.body && req.body.elderId) || 'demo';
  // 不再传 15 分钟：那是"免打扰窗口"，与「点认识不能关防护」的铁律冲突。
  // 现在只记审计（谁、何时、点了认识），没有任何到期时间可被利用。
  const k = await guard.markKnown(elderId);
  res.json({ ok: true, known: k, hint: '已记录。不设免打扰：子女照收提醒，动钱照样阻断。' });
});

// ---------- 重置一场演示 ----------
app.post('/api/reset', async (req, res) => {
  const elderId = (req.body && req.body.elderId) || 'demo';
  await guard.reset(elderId);
  res.json({ ok: true });
});

// ---------- 规则热更新（A 线改完直接生效）----------
app.post('/api/rules', async (req, res) => {
  const body = req.body || {};
  const next = body.rules || body;
  try {
    const j = new Judge(next);            // 这里会跑禁止字段校验，不合法直接抛
    const version = String(body.version || Date.now());
    await db.saveRules(version, next, body.note || '');
    judge = j;
    guard.judge = j;
    currentRules = next;
    res.json({ ok: true, version, keywords: next.sms_keywords.length });
  } catch (e) {
    res.status(400).json({ ok: false, msg: e.message });
  }
});

// ---------- 模型自检 ----------
app.get('/api/pangu/ping', async (req, res) => {
  res.json(await pangu.ping());
});

// ---------- 在页面里填 Key（演示用，生产别这么干）----------
app.post('/api/config', (req, res) => {
  const b = req.body || {};
  if (b.maasKey) pangu.key = b.maasKey;
  if (b.maasUrl) pangu.url = b.maasUrl;
  if (b.maasModel) pangu.model = b.maasModel;
  res.json({ ok: true, enabled: pangu.enabled, model: pangu.model });
});

// ============================================================================
//  一键上传可疑短信：上传 → 识别 → 给结论
//  POST /api/report  { image?: "data:image/png;base64,...", text?, number?, elderId? }
//  返回：{ stage, stageName, isFraud, type, reason, advice, signals, local, reportCount, blacklisted, cost }
// ============================================================================

/** 从 data URL 里拆出 mime 和 base64；格式不对返回 null */
function parseDataUrl(s) {
  const m = String(s || '').match(/^data:(image\/[a-zA-Z0-9.+-]+);base64,([\s\S]+)$/);
  if (!m) return null;
  return { mime: m[1], b64: m[2] };
}

app.post('/api/report', async (req, res) => {
  if (!await withinQuota(req, res, 'report', REPORT_PER_DAY,
      '智能识别', '拿不准的事，先别点链接、别转账，给女儿打个电话。')) return;

  const b = req.body || {};
  const elderId = b.elderId || 'demo';
  // 谁提交的。老人端（App 原生页）传 elder，子女端（网页 role=child）传 child。
  // 白名单校验，不认识的值一律落成 elder，避免脏数据污染统计。
  const reporter = b.reporter === 'child' ? 'child' : 'elder';
  const number = String(b.number || '').trim().slice(0, 32);
  const text = String(b.text || '').trim().slice(0, 1200);

  /* 【2026-11-19 补】号码身份。
     App 端本来就知道这条短信来自陌生号还是通讯录，但云端此前一律按空处理，
     等于「陌生号码 +15 分」「通讯录 −20 分」这两条加权在服务端根本不存在：
     同一条文本，App 判 S2、云端只判 S1，两边对不上账。
     白名单外的一律落成空，保证不传 who 的老版本 App 行为完全不变。
     2026-11-19 实测：1,070 条 Fraud-R1 上，who='' 漏报 18.8%，
     传 stranger 后只看 S0 的话是 4.2%——差出来的就是这 15 分。 */
  const who = ['stranger', 'contact', 'service'].includes(b.who) ? b.who : '';

  /* 【2026-11-19 补】试跑模式。
     评估集跑 1,070 条会把 yd_report/yd_alert 灌满（11-18 就灌了 607 条，
     还得人工按 elder_id='demo' 清）。dryRun=1 时判定照走、模型照调，
     但不落库、不生成预警、不推给子女端。
     配额仍然计次——不然谁加个 dryRun 就能无限刷模型调用。 */
  const dryRun = b.dryRun === true || b.dryRun === 1 || b.dryRun === '1';

  const img = b.image ? parseDataUrl(b.image) : null;
  if (b.image && !img) {
    return res.status(400).json({ ok: false, msg: '图片格式不对，请传 data:image/...;base64,...' });
  }
  if (!img && !text) {
    return res.status(400).json({ ok: false, msg: '图片和文字至少要有一个' });
  }
  const imageBytes = img ? Math.floor(img.b64.length * 0.75) : 0;
  if (imageBytes > 6 * 1024 * 1024) {
    return res.status(413).json({ ok: false, msg: '图片太大（超过 6MB），请压缩后再传' });
  }

  // ---------- 第零层：有截图就先 OCR（和模型并行发，不额外加时）----------
  // 规则只认文字，纯图在没有大模型的情况下判不了 —— 这正是 OCR 要补的位置。
  // 两路并行：总耗时取较慢的那一个，不会因为多接一路变成两份等待。
  const t0 = Date.now();
  const ocrP = (img && ocr.enabled)
    ? ocr.recognize({ imageBase64: img.b64, mime: img.mime }).catch((e) => {
        // OCR 挂了不能让整条上报挂掉：退回"只按文字判"，和接入前的行为一致
        console.warn('[report] OCR 失败，退回只看文字：', e.message);
        return null;
      })
    : Promise.resolve(null);

  // ---------- 第一层：模型复核 ----------
  const ai = await pangu.analyzeSms({
    text,
    imageBase64: img ? img.b64 : null,
    mime: img ? img.mime : undefined,
  });
  const ms = Date.now() - t0;
  const cost = pangu.lastCost || 0;

  const ocrOut = await ocrP;
  const ocrText = ocrOut ? ocrOut.text : '';
  // 用户自己打的字 + 截图里识别出的字一起送进规则。
  // scoreSms 对每个关键词只计一次（遍历词表判 contains），同一句话出现两遍不会翻倍计分。
  const judgeText = [text, ocrText].filter(Boolean).join('\n');

  // ---------- 第二层：本地规则算一遍（不联网、毫秒级）----------
  // who 来自请求体：未知时传空，不硬按"陌生人"加 15 分，
  // 否则正常快递短信也会被抬高（老版本 App 不传 who，行为与接入前一致）。
  const local = judgeText ? judge.scoreSms(judgeText, who, false) : null;

  // 模型挂了就用本地结论兜底 —— 服务不能因为模型挂了就不能用
  if (!ai && !local) {
    return res.status(503).json({ ok: false, msg: '模型不可用，截图里也没识别出文字。请检查 MAAS_KEY，或改用粘贴文字的方式。' });
  }

  const stage = ai ? ai.stage : ({ S0: 0, S1: 1, S2: 2, S3: 3, S4: 4 }[local.stage] || 0);
  const isFraud = ai ? ai.isFraud : local.level !== 'none';
  const result = {
    stage,
    stageName: ai ? ai.stageName : (local.stageName || '无风险'),
    isFraud,
    type: ai ? ai.type : (local.why || '规则命中'),
    reason: ai ? ai.reason : local.why,
    advice: ai ? ai.advice : (isFraud ? '先别转账，打电话确认一下' : '看起来没问题，正常处理即可'),
    signals: ai ? ai.signals : (local.hits || []).slice(0, 4).map(h => h.word),
    // 把 OCR 实况带回去：演示时能当场证明"截图是 OCR 转成文字再判的"，
    // 而不是又偷偷交给大模型看图。没截图或没开通 OCR 时不出现这个字段。
    ...(img ? { ocr: ocrOut
      ? { ok: true, chars: ocrOut.chars, ms: ocrOut.ms, sender: ocrOut.sender || [] }
      : { ok: false, msg: ocr.enabled ? 'OCR 调用失败，本次只按文字判定' : '未配置 OCR' } } : {}),
  };

  // ---------- 落库 + 号码信誉 ----------
  // dryRun 时整段跳过：判定和花费照走，但不写库、不生成预警、不推给子女端。
  // 评估集用它跑，生产库就不会被灌（11-18 一轮灌了 607 条上报 + 598 条告警）。
  let reportCount = 0;
  let blacklisted = false;
  let alert = null;

  if (!dryRun) {
    try {
      await db.addReport({
        elderId, reporter, number,
        source: img ? 'image' : 'text',
        // 存下来的应该是"能看懂的内容"：用户打的字优先，其次 OCR 认出来的字，
        // 都没有才落 '(图片)' —— 否则子女端详情里只有三个字，看不出老人发了什么。
        excerpt: text || (ocrText ? ocrText.slice(0, 200) : '(图片)'),
        imageBytes,
        isFraud, stage: result.stage, type: result.type,
        reason: result.reason, advice: result.advice,
        signals: result.signals,
        localScore: local ? local.score : 0,
        cost,
      });
    } catch (e) { console.warn('[report] 落库失败：', e.message); }

    reportCount = number ? await db.countReports(number).catch(() => 0) : 0;
    blacklisted = reportCount >= 3;   // 同一号码 ≥3 人举报即标红

    // ---------- 高危自动生成一条子女端预警 ----------
    if (result.isFraud && result.stage >= 3) {
      alert = {
        elderId,
        level: result.stage >= 4 ? 'block' : 'high',
        title: `有人给妈妈发了一条${result.type || '诈骗'}短信`,
        body: result.advice,
        // 身份写进 why：子女端时间线不读额外字段，直接显示这段文案，
        // 子女看到「我帮爸爸查的那条」和「爸爸自己查的」能分得清
        why: `${reporter === 'child' ? '子女代传' : '老人上传'} · S${result.stage}${result.stageName} · ${result.reason}`,
        channel: 'upload',
      };
      try {
        alert.id = await db.addAlert(alert);
        /* 【2026-11-09 修】原来这里手写了一条 {type:'alert', alert:{...}} 的嵌套消息，
           而通话链路用的是扁平结构。前端 renderAlert() 按扁平解析，拿到的
           level/title 全是 undefined —— 结果是「短信上报推过去了，子女端却渲染成一张空卡」。
           现在统一走 pushTo，只有一种格式，不再分叉。 */
        const d0 = new Date();
        const hhmm0 = String(d0.getHours()).padStart(2, '0') + ':' + String(d0.getMinutes()).padStart(2, '0');
        pushTo(elderId, {
          type: 'alert',
          alertId: alert.id,
          level: alert.level,
          title: alert.title,
          body: alert.body,
          why: alert.why,
          channel: alert.channel,
          summary: null,
          time: hhmm0,
        });
      } catch (e) { console.warn('[report] 推预警失败：', e.message); }
    }
  }

  res.json({
    ok: true,
    reporter,
    ...result,
    local: local ? { score: local.score, stage: local.stage, stageName: local.stageName, why: local.why, hits: local.hits } : null,
    reportCount,
    blacklisted,
    alert,
    // 试跑时 alert 是 null，但"这条会不会惊动子女"仍要能看出来，
    // 否则评估表少一列关键指标（预警命中率）。
    wouldAlert: !!(result.isFraud && result.stage >= 3),
    ...(dryRun ? { dryRun: true } : {}),
    meta: { ms, cost, tokens: pangu.lastUsage, model: pangu.model, imageBytes, source: img ? 'image' : 'text' },
  });
});

/** 查某个号码的举报次数（号码信誉库） */
app.get('/api/report/stats', async (req, res) => {
  const number = String(req.query.number || '').trim();
  if (!number) return res.status(400).json({ ok: false, msg: '缺少 number' });
  // 分开数：user = 人举报的，shield = 银盾录音复盘判定的。
  // count 保留成两者之和，是为了老版本 App 不用改也能用。
  const s = await db.countReportsSplit(number).catch(() => ({ user: 0, shield: 0, total: 0 }));
  const count = s.total || 0;
  res.json({
    ok: true, number, count,
    user: s.user || 0,
    shield: s.shield || 0,
    blacklisted: count >= 3,
    // 只有"银盾自己判了 ≥3 次"才升级红色：群众举报 3 次也可能是同一件事被三个人转述
    redAlert: (s.shield || 0) >= 3,
  });
});

/** 最近的上报记录 */
app.get('/api/reports', async (req, res) => {
  const limit = Number(req.query.limit || 20);
  res.json({ ok: true, list: await db.listReports(limit) });
});

/**
 * 一次事件的完整过程（功能⑤ 事件回放）。
 *
 *   GET /api/call/events?callId=c1a2b3c4x7z
 *
 * 【为什么路径不叫 /api/event】同名的 POST /api/event 是"老人端事件推流"，
 * 两个语义完全不同，路径撞在一起以后排查会因为看错方法而走冤枉路。
 *
 * 一次诈骗不是一条预警，是七八件事：陌生号响铃 → 接通 → 满 5 分钟复问
 * → 通话中收到验证码 → 挂断后打开手机银行 → 红屏拦住 → 自动打给女儿。
 * 老人端在通话开始时生成 callId，这一场里的每条上报都带上它，
 * 这里按 id 正序返回，子女端就能按发生顺序画一条时间轴。
 *
 * 【谁能查】不再相信调用方传的 elderId。带凭证的只能查自己配对的那位，
 * 匿名的只能查 demo。细节见下面实现处的注释。
 */
app.get('/api/call/events', async (req, res) => {
  const callId = String(req.query.callId || '').trim();
  if (!/^[A-Za-z0-9_-]{4,40}$/.test(callId)) {
    return res.status(400).json({ ok: false, msg: 'callId 格式不对' });
  }

  // 【2026-11-11 修·码道审查第 1 条：越权】
  //
  // 原来这里直接用 req.query.elderId，默认 'demo'。配合上 callId 的
  // "36 进制时间戳 + 3 位随机"格式，攻击成本低到不合理：
  // 时间戳可以猜（误差几分钟内），随机段只有 46656 种，
  // 填个任意 elderId 就能把别人家一整通电话的过程拉走 ——
  // 里面有什么？几时接到陌生来电、聊了多久、收了几条验证码、
  // 挂断后打开过哪个银行、子女的称呼和号码。
  //
  // 现在分两种情况：
  //   · 已认证（带 X-Yd-Child / X-Yd-Elder）：中间件已经把
  //     req.query.elderId 强制覆写成"凭证所属的那位老人"，
  //     调用方在 URL 里写什么都不作数。子女端 App 走的就是这条。
  //   · 匿名：只认 demo。demo 是本机演示数据，公开可读没有风险；
  //     真实家庭的数据匿名一律查不到（返回空列表，不返回 403，
  //     免得这个接口变成"某个 callId 是否存在"的探针）。
  //
  // 为什么不干脆要求必须认证：子女端网页（public/index.html）是纯静态页，
  // 演示现场不配对也要能点开时间轴，堵死了会让答辩时那段最直观的演示做不出来。
  const authed = req.yd && (req.yd.role === 'child' || req.yd.role === 'elder');
  const elderId = authed ? req.yd.elderId : 'demo';

  const list = await db.listEvent(elderId, callId).catch(() => []);
  // 这一场里最高的级别，子女端用来决定时间轴的主题色
  const ORDER = { watch: 1, warn: 2, high: 3, block: 4 };
  const peak = list.reduce((m, a) => Math.max(m, ORDER[a.level] || 0), 0);
  const level = ['', 'watch', 'warn', 'high', 'block'][peak] || 'watch';
  res.json({
    ok: true,
    callId,
    elderId,
    level,
    count: list.length,
    list,
  });
});

// ============================================================================
//  AI 模拟演练（定期演练，功能④）
//  开局 → 4 轮应对 → 成绩单；模型扮骗子，判分由剧本定死
// ============================================================================

app.get('/api/drill/scenarios', (req, res) => {
  res.json({ ok: true, list: drill.listScenarios() });
});

/** 热点库：最近高发什么，可以指定某一类来演 */
app.get('/api/drill/topics', (req, res) => {
  res.json({ ok: true, list: drill.listTopics(), bridges: require('./CaseBank').BRIDGES });
});

/** 案例库：上传过哪些诈骗信息，能拿来衍生剧本 */
app.get('/api/drill/cases', async (req, res) => {
  const limit = Number(req.query.limit || 20);
  res.json({ ok: true, list: await drill.listCases(limit) });
});

// ---------- 定期计划 ----------
app.get('/api/drill/plan', async (req, res) => {
  const stats = await db.drillStats('demo').catch(() => null);
  res.json({ ok: true, plan: drill.getPlan(), stats });
});

app.post('/api/drill/plan', (req, res) => {
  const b = req.body || {};
  res.json({ ok: true, plan: drill.setPlan(b), hint: '改完立刻生效，不用重启' });
});

// ---------- 开一局 ----------
//  body: { mode?: 'auto'|'hot'|'case'|'mix'|'classic', scenario?, hotId?, reportId?, bridge?, elderId? }
//    classic → 用写死的四套剧本
//    hot     → 从热点库抽一类，现编台词
//    case    → 用你上传过的某条诈骗信息做种子
//    mix     → 热点 + 案例跨套路混合（先 A 建信任，再 B 收割）
//    auto    → 有案例就有一半概率用案例，否则用热点
app.post('/api/drill/start', async (req, res) => {
  const b = req.body || {};
  const elderId = b.elderId || 'demo';
  const mode = String(b.mode || '').trim();

  let key = b.scenario;
  if (!key && mode === 'classic') {
    const all = drill.listScenarios();
    key = all[Math.floor(Math.random() * all.length)].key;
  }
  // 不指定场景、也没指定模式 → 交给 Drill 自动挑（热点加权 / 案例优先）
  const opts = {
    mode: mode || 'auto',
    hotId: b.hotId || null,
    reportId: b.reportId || null,
    bridge: b.bridge || null,
    avoid: Array.isArray(b.avoid) ? b.avoid : [],
  };

  try {
    const view = await drill.start(elderId, key, opts);
    res.json({ ok: true, ...view });
  } catch (e) {
    res.status(400).json({ ok: false, msg: e.message });
  }
});

// ---------- 作答 ----------
app.post('/api/drill/turn', async (req, res) => {
  if (!await withinQuota(req, res, 'drill_turn', DRILL_TURN_PER_DAY, '演练对练', '')) return;

  const { drillId, choice } = req.body || {};
  try {
    const r = await drill.turn(drillId, Number(choice));
    res.json(r);
  } catch (e) {
    res.status(400).json({ ok: false, msg: e.message });
  }
});

// ---------- 历史与薄弱环节 ----------
app.get('/api/drill/stats', async (req, res) => {
  const elderId = req.query.elderId || 'demo';
  const [stats, list] = await Promise.all([
    db.drillStats(elderId).catch(() => null),
    db.listDrills(elderId, 10).catch(() => []),
  ]);
  res.json({ ok: true, stats, list, plan: drill.getPlan() });
});

// ---------- 兜底：其余路径都给演示页 ----------
app.get(/^\/(?!api\/).*/, (req, res) => {
  res.sendFile(path.join(ROOT, 'public', 'index.html'));
});

// ============================================================================
//  五、启动
// ============================================================================

(async () => {
  const r = await initRedis();
  if (r) { redis = r; state.redis = r; rateLimit.redis = r; }

  const p = initPool();
  if (p) { pool = p; db.pool = p; await db.init(); }

  // 数据库里有更新版本的规则就用库里的（A 线线上改的优先于文件）
  try {
    const latest = await db.latestRules();
    if (latest && latest.rules) {
      judge = new Judge(latest.rules);
      guard.judge = judge;
      currentRules = latest.rules;
      console.log('[Rules] 使用数据库版本', latest.version);
    }
  } catch (e) { /* 忽略 */ }

  app.listen(PORT, '0.0.0.0', () => {
    console.log('');
    console.log('  银盾 · 云端服务已启动');
    console.log('  ------------------------------------------');
    console.log(`  演示页面  http://localhost:${PORT}/`);
    console.log(`  健康检查  http://localhost:${PORT}/api/health`);
    console.log(`  存储      RDS ${db.online ? '已连接' : '内存降级'} / Redis ${redis ? '已连接' : '内存降级'}`);
    console.log(`  模型      ${pangu.enabled ? pangu.model : '未配置 MAAS_KEY'}`);
    const np = drill.getPlan().nextAt;
    console.log(`  定期演练  ${np ? np.toLocaleString('zh-CN') : '未开启'}`);
    console.log('  ------------------------------------------');
    console.log('');
  });
})();

// ============================================================================
//  六、定期演练调度
// ----------------------------------------------------------------------------
//  每分钟看一次表：到了约定的时间，就给老人端推一条"该演练了"，
//  同时给子女端记一条提醒 —— 演练是"疫苗"，不打就会忘。
// ============================================================================

function pushTo(elderId, payload) {
  const set = streams.get(elderId);
  if (!set) return;
  const line = `data: ${JSON.stringify(payload)}\n\n`;
  for (const r of set) { try { r.write(line); } catch (e) { set.delete(r); } }
}

setInterval(async () => {
  try {
    if (!drill.isDue()) return;
    drill.markFired();
    const plan = drill.getPlan();

    pushTo('demo', {
      type: 'drill.due',
      title: '该做反诈演练了',
      body: '3 分钟，练一练怎么对付骗子。练过的老人，被骗的概率低很多。',
      nextAt: plan.nextAt,
    });

    const alert = {
      elderId: 'demo',
      level: 'watch',
      title: '该提醒妈妈做反诈演练了',
      body: '每周一次，3 分钟。她一个人练，练完您能看到分数。',
      why: '定期演练 · 到点提醒',
      channel: 'drill',
    };
    alert.id = await db.addAlert(alert);
    /* 【2026-11-09 修】这里原来也是 {type:'alert', alert:{...}} 的嵌套格式，
       前端按扁平解析，渲染出来是一张「undefined」的空卡。
       全站只保留一种推送格式，别再分叉。 */
    const dnow = new Date();
    const hhmm2 = String(dnow.getHours()).padStart(2, '0') + ':' + String(dnow.getMinutes()).padStart(2, '0');
    pushTo('demo', {
      type: 'alert',
      alertId: alert.id,
      level: alert.level,
      title: alert.title,
      body: alert.body,
      why: alert.why,
      channel: alert.channel,
      summary: null,
      time: hhmm2,
    });
    console.log('[Drill] 定期演练已触发提醒');
  } catch (e) {
    console.warn('[Drill] 调度失败：', e.message);
  }
}, 60 * 1000);

// 进程级兜底，任何一个未捕获异常都不许把服务带走
process.on('uncaughtException', (e) => console.error('[未捕获异常]', e));
process.on('unhandledRejection', (e) => console.error('[未处理 Promise]', e));

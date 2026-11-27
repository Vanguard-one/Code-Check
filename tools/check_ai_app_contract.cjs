/**
 * ai-assistant-app 前后端契约静态自检（不启动服务、不跑浏览器）
 *
 * 重点抓三类「不会编译报错、只在屏幕上表现为 AI 不回话」的问题：
 *   1. 后端发了前端不认识的事件名 -> 前端 default 分支把 JSON 当正文拼进气泡
 *   2. 接口路径对不上 -> 404 / 静默失败
 *   3. 事件顺序违反 SSE 协议 -> done 之后的 followups 永远收不到
 *
 * 另加一条「前端零改动」证明：把新 index.html 的头部注释与 CONFIG 三行还原后，
 * 必须与上一轮拆分出的 ai-chat-assistant.html 逐字节相等。
 */
'use strict';
const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');
const APP = path.join(ROOT, 'ai-assistant-app');
const JAVA = path.join(APP, 'src', 'main', 'java', 'com', 'psycare', 'ai');
const HTML = path.join(APP, 'src', 'main', 'resources', 'static', 'index.html');
const SRC_HTML = path.join(ROOT, 'ai-consult-standalone', 'ai-chat-assistant.html');

let pass = 0, fail = 0;
function ok(cond, label, detail) {
  if (cond) { pass++; console.log('  [OK]   ' + label); }
  else { fail++; console.log('  [FAIL] ' + label + (detail ? '\n         ' + detail : '')); }
}
function read(p) { return fs.readFileSync(p, 'utf8'); }
function section(t) { console.log('\n' + t); }

const html = read(HTML);
const srcHtml = read(SRC_HTML);
const engine = read(path.join(JAVA, 'service', 'ReplyEngine.java'));
const controller = read(path.join(JAVA, 'controller', 'AiConsultController.java'));
const result = read(path.join(JAVA, 'model', 'Result.java'));
const yml = read(path.join(APP, 'src', 'main', 'resources', 'application.yml'));
const pom = read(path.join(APP, 'pom.xml'));

/* ---------------------------------------------------------------- */
section('[1] SSE 事件名：前端解析集合 vs 后端下发集合');

const frontEvents = [...html.matchAll(/const\s+EV_[A-Z]+\s*=\s*'([a-z]+)'/g)].map(m => m[1]);
const backEvents = [...new Set([...engine.matchAll(/writer\.event\("([a-z]+)"/g)].map(m => m[1]))];
const frontSet = new Set(frontEvents);
const backSet = new Set(backEvents);

ok(frontEvents.length === 10, '前端定义 10 类事件', '实际 ' + frontEvents.length + ' 个: ' + frontEvents.join(','));
ok(backSet.size === 10, '后端下发 10 类事件', '实际 ' + backSet.size + ' 个: ' + backEvents.join(','));

const unknownToFront = backEvents.filter(e => !frontSet.has(e));
ok(unknownToFront.length === 0, '后端事件全部被前端识别（否则 JSON 会被当正文）',
   unknownToFront.length ? '未识别: ' + unknownToFront.join(',') : '');
const neverSent = frontEvents.filter(e => !backSet.has(e));
ok(neverSent.length === 0, '前端 10 类事件后端都能触发（演示路径完整）',
   neverSent.length ? '后端未下发: ' + neverSent.join(',') : '');

/* ---------------------------------------------------------------- */
section('[2] 事件顺序（对照《SSE事件协议.md》第二节）');

const pos = (needle) => engine.indexOf(needle);
ok(pos('writer.event("meta"') < pos('writer.event("token"'), 'meta 最先');
ok(pos('writer.event("citations"') < pos('writer.event("token"'), 'citations 在第一个 token 之前');
ok(pos('writer.event("crisis"') < pos('writer.event("token"'), 'crisis(INPUT) 在 token 之前');
ok(pos('writer.event("override"') < pos('writer.event("done"'), 'override 在 done 之前');
ok(pos('writer.event("recommend"') < pos('writer.event("done"'), 'recommend 在 done 之前');
ok(pos('writer.event("usage"') < pos('writer.event("done"'), 'usage 在 done 之前');
ok(pos('writer.event("done"') < pos('writer.event("followups"'), 'done 之后仍发 followups（绝不提前关流）');
ok(/writer\.event\("done",\s*"\[DONE\]"\)/.test(engine), 'done 的 data 是 [DONE]');
ok(/done 不是流结束|后面最多还有一帧 followups/.test(engine), 'done 语义注释在位');
ok(!/if\s*\(data\.trim\(\)\s*===\s*DONE_MARK\)[\s\S]{0,80}break/.test(html), '前端解析层 done 分支未 break 出循环');
ok(/messages\.value\.length - 1 !== myIdx/.test(html), '前端 onDone/onFollowups 有防串轮次守卫');

/* ---------------------------------------------------------------- */
section('[3] 接口路径：前端请求 vs 后端映射');

function frontPaths(text) {
  const re = /(["'`])(\/ai-consult\/[^"'`]*)\1/g;
  const out = new Set();
  let m;
  while ((m = re.exec(text)) !== null) {
    out.add(m[2].replace(/\$\{sessionId\}/g, '{sessionId}').replace(/\$\{[^}]+\}/g, '{id}'));
  }
  return out;
}
function backPaths(text) {
  const re = /@(?:Post|Get)Mapping\("([^"]+)"\)/g;
  const out = new Set();
  let m;
  while ((m = re.exec(text)) !== null) {
    if (m[1].startsWith('/ai-consult')) out.add(m[1]);
  }
  return out;
}
const fp = frontPaths(html);
const bp = backPaths(controller);
ok(bp.size === 6, '后端映射 6 个 /ai-consult 接口', '实际: ' + [...bp].join(' | '));
for (const p of fp) ok(bp.has(p), '前端路径有后端实现  ' + p);
for (const p of bp) ok(fp.has(p), '后端接口被前端调用  ' + p);

/* ---------------------------------------------------------------- */
section('[4] 返回包装与配置');

ok(/"code"\s*,\s*"msg"\s*,\s*"data"|getCode\(\)|getMsg\(\)|getData\(\)/.test(result) &&
   /private int code/.test(result) && /private String msg/.test(result) && /private T data/.test(result),
   'Result 含 code/msg/data 三字段');
ok(/new Result<>\(200, "ok", data\)/.test(result), '成功 code=200（前端据此判定业务失败）');
ok(/context-path:\s*\/api/.test(yml), '后端 context-path = /api');
ok(/baseUrl: qs\.get\('baseUrl'\) \|\| '\/api'/.test(html), '前端默认 baseUrl = /api（同源）');
ok(/mode: qs\.get\('mode'\) \|\| 'real'/.test(html), '前端默认 mode = real');
ok(/server:\s*\n\s*port:\s*18989/.test(yml), '端口 18989 与原系统一致');
ok(/<version>3\.3\.5<\/version>/.test(pom) && /<java\.version>17<\/java\.version>/.test(pom),
   'Spring Boot 3.3.5 / Java 17 与原项目一致');
// 只查真实代码签名：注释里出现「axios / Pinia / antd」是说明文字，不算残留依赖
ok(!/from\s+['"]@\//.test(html) && !/<a-(modal|textarea|button|spin)\b/.test(html) &&
   !/defineStore\(/.test(html) && !/require\(/.test(html),
   '前端无残留工程依赖（无 @/ 导入 / antd 标签 / Pinia / require）');
ok(/text\/event-stream/.test(html) && /text\/event-stream/.test(read(path.join(JAVA, 'support', 'SseWriter.java'))),
   '两端都按 Content-Type 区分事件流');
ok(/Content-Type 区分事件流|先看 Content-Type/.test(html), '前端有「非事件流按 Result 报错」的兜底');

/* ---------------------------------------------------------------- */
section('[5] 前端页面除注释与 CONFIG 外零改动');

function headComment(text) {
  const a = text.indexOf('<!--');
  const b = text.indexOf('-->', a) + 3;
  return text.slice(a, b);
}
let restored = html.replace(headComment(html), headComment(srcHtml));
restored = restored
  .replace("mode: qs.get('mode') || 'real',            // 'real' = 请求本工程后端；'mock' = 内置演示流",
           "mode: qs.get('mode') || 'mock',            // 'mock' = 内置演示流；'real' = 请求真实后端")
  .replace("baseUrl: qs.get('baseUrl') || '/api',     // 同源相对路径：Spring Boot 自己托管，无跨域",
           "baseUrl: qs.get('baseUrl') || 'http://localhost:18989/api',")
  .replace("token: qs.get('token') || '',             // 可选：Bearer token 仅用于后端区分会话归属",
           "token: qs.get('token') || '',             // JWT，真实模式必填；也可由 localStorage 的 token 提供");
ok(restored === srcHtml, '还原后与上一轮拆分件逐字节相等（界面/状态机/样式/SSE 解析未改）',
   restored === srcHtml ? '' : '长度 src=' + srcHtml.length + ' restored=' + restored.length);
ok(html.length > 400 * 1024, '内联 Vue 运行时与全量 CSS 都在（' + (html.length / 1024).toFixed(1) + ' KB）');
ok(/createApp\(/.test(html) && /text\/x-template/.test(html), 'Vue 挂载与 5 块模板结构完整');

/* ---------------------------------------------------------------- */
section('[6] 工程文件齐备');
const needed = [
  'pom.xml',
  'src/main/resources/application.yml',
  'src/main/resources/static/index.html',
  'src/main/java/com/psycare/ai/AiAssistantApplication.java',
  'src/main/java/com/psycare/ai/config/AiAssistantProperties.java',
  'src/main/java/com/psycare/ai/config/CorsConfig.java',
  'src/main/java/com/psycare/ai/controller/AiConsultController.java',
  'src/main/java/com/psycare/ai/model/Result.java',
  'src/main/java/com/psycare/ai/model/ChatRequest.java',
  'src/main/java/com/psycare/ai/model/OpenRequest.java',
  'src/main/java/com/psycare/ai/model/ConsultSession.java',
  'src/main/java/com/psycare/ai/model/ConsultMessage.java',
  'src/main/java/com/psycare/ai/model/AiConsultVo.java',
  'src/main/java/com/psycare/ai/service/LlmAdapter.java',
  'src/main/java/com/psycare/ai/service/MockLlmAdapter.java',
  'src/main/java/com/psycare/ai/service/ConsultSessionService.java',
  'src/main/java/com/psycare/ai/service/ReplyEngine.java',
  'src/main/java/com/psycare/ai/support/SseWriter.java',
];
for (const f of needed) ok(fs.existsSync(path.join(APP, f)), f);

console.log('\n============================================================');
console.log('契约自检：' + pass + ' 通过 / ' + fail + ' 失败');
console.log('============================================================');
process.exit(fail ? 1 : 0);

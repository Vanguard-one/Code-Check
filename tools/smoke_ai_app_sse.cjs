/**
 * 端到端（除 HTTP）SSE 冒烟：
 *   Java ReplyEngine 真编排出的字节  ->  前端 index.html 里真实的 chatStream() 解析器
 *
 * 不启动 Spring、不跑浏览器。Java 侧样本由 tools/AiAppSmoke.java 生成到
 * ai-assistant-app/target/sse-smoke/*.sse。
 *
 * 重点验证：
 *   - 10 类事件都能被前端按 event: 字段正确分发（error 的 JSON 不会混进正文）
 *   - done 之后到达的 followups 仍然被收到（前端没在 done 处 break）
 *   - 多行 data: 按 \n 还原（正文换行）
 *   - 五类收尾序列与《SSE事件协议.md》第三节一致
 */
'use strict';
const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');
const APP = path.join(ROOT, 'ai-assistant-app');
const HTML = path.join(APP, 'src', 'main', 'resources', 'static', 'index.html');
const SSE_DIR = path.join(APP, 'target', 'sse-smoke');

let pass = 0, fail = 0;
function ok(cond, label, detail) {
  if (cond) { pass++; console.log('  [OK]   ' + label); }
  else { fail++; console.log('  [FAIL] ' + label + (detail ? '\n         ' + detail : '')); }
}

/* ---------- 1) 从 HTML 里抠出前端真实的 chatStream + safeParse ---------- */
const html = fs.readFileSync(HTML, 'utf8');
const start = html.indexOf('async function chatStream(sessionId, content, handlers, signal)');
const end = html.indexOf('const STAGE_FLOW = [');
if (start < 0 || end <= start) throw new Error('无法定位前端 chatStream 源码');
const code = html.slice(start, end);

const EV = ['token', 'meta', 'usage', 'override', 'crisis', 'recommend',
            'citations', 'followups', 'error', 'done'];
const makeChatStream = (fetchImpl) => new Function(
  'getToken', 'api', 'fetch',
  'EV_TOKEN', 'EV_META', 'EV_USAGE', 'EV_OVERRIDE', 'EV_CRISIS',
  'EV_RECOMMEND', 'EV_CITATIONS', 'EV_FOLLOWUPS', 'EV_ERROR', 'EV_DONE',
  'DONE_MARK',
  code + '\nreturn chatStream;'
)(() => '', (p) => p, fetchImpl, ...EV, '[DONE]');

/* ---------- 2) 假 fetch：把 SSE 字节分 3 块返回，故意制造网络分帧 ---------- */
function fakeFetch(bytes) {
  return async () => {
    const cut1 = Math.floor(bytes.length / 3), cut2 = Math.floor(bytes.length * 2 / 3);
    const parts = [bytes.slice(0, cut1), bytes.slice(cut1, cut2), bytes.slice(cut2)];
    const enc = new TextEncoder();
    const chunks = parts.map(p => enc.encode(p));
    let i = 0;
    return {
      ok: true,
      status: 200,
      headers: { get: (k) => k.toLowerCase() === 'content-type' ? 'text/event-stream' : null },
      body: {
        getReader: () => ({
          read: async () => i < chunks.length
            ? { done: false, value: chunks[i++] }
            : { done: true, value: undefined },
        }),
      },
      json: async () => ({}),
    };
  };
}

async function parse(bytes) {
  const events = [];
  const chatStream = makeChatStream(fakeFetch(bytes));
  const h = {};
  for (const name of EV) {
    h['on' + name[0].toUpperCase() + name.slice(1)] = (data) => events.push([name, data]);
  }
  // onDone / onFollowups 的 key 与事件名一致（done/followups），上面已生成
  await chatStream(9001, '冒烟输入', h);
  return events;
}

const seqOf = (events) => events.map(e => e[0]).filter((v, i, a) => a.indexOf(v) === i);
const bodyOf = (events) => events.filter(e => e[0] === 'token').map(e => e[1]).join('');
const one = (events, name) => (events.find(e => e[0] === name) || [])[1];

/* ---------- 3) 逐 case 比对事件序列 ---------- */
const EXPECT = {
  'normal1':   ['meta', 'token', 'usage', 'done', 'followups'],
  'normal2':   ['meta', 'citations', 'token', 'usage', 'done', 'followups'],
  'crisis':    ['meta', 'crisis', 'token', 'usage', 'done'],
  'degrade':   ['meta', 'error', 'token', 'usage', 'done'],
  'guard':     ['meta', 'token', 'crisis', 'override', 'usage', 'done'],
  'recommend': ['meta', 'citations', 'token', 'usage', 'recommend', 'done'],
  'topic':     ['meta', 'citations', 'token', 'usage', 'done', 'followups'],
};

(async () => {
  console.log('\n[1] 五类收尾 + 正常/引用路径的事件序列');
  for (const [name, expected] of Object.entries(EXPECT)) {
    const file = path.join(SSE_DIR, name + '.sse');
    if (!fs.existsSync(file)) { ok(false, name + ' 样本存在'); continue; }
    const events = await parse(fs.readFileSync(file, 'utf8'));
    const seq = seqOf(events);
    ok(JSON.stringify(seq) === JSON.stringify(expected), name + ' 事件序列',
       JSON.stringify(seq) + ' != ' + JSON.stringify(expected));
    ok(bodyOf(events).length > 20, name + ' 正文非空');
    ok(!bodyOf(events).includes('[DONE]'), name + ' [DONE] 未被当正文');

    // meta 一定最先、stage 字段齐全
    ok(seq[0] === 'meta', name + ' meta 最先');
    const meta = one(events, 'meta');
    ok(meta && 'stage' in meta && 'stageStep' in meta && meta.stageTotal === 3,
       name + ' meta 含 stage 字段且 stageTotal=3');
    // done 之后仍能收到 followups（前端不许在 done 处 break）
    const doneIdx = events.findIndex(e => e[0] === 'done');
    const folIdx = events.findIndex(e => e[0] === 'followups');
    ok(folIdx === -1 || folIdx > doneIdx, name + ' followups 排在 done 之后');
    // 不该出现的事件
    if (name !== 'crisis' && name !== 'guard') ok(!seq.includes('crisis'), name + ' 无误报危机态');
    if (name !== 'degrade') ok(!seq.includes('error'), name + ' 无错误事件');
    if (name !== 'guard') ok(!seq.includes('override'), name + ' 无 override');
    if (name !== 'recommend') ok(!seq.includes('recommend'), name + ' 无误触发转介');
    if (['crisis', 'degrade', 'guard', 'recommend'].includes(name)) {
      ok(!seq.includes('followups'), name + ' 排除清单：不生成追问建议');
    }
  }

  console.log('\n[2] 事件内容与服务端判定');
  const crisis = await parse(fs.readFileSync(path.join(SSE_DIR, 'crisis.sse'), 'utf8'));
  ok(one(crisis, 'crisis')?.reason === 'INPUT', '危机短路下发 crisis(INPUT)');
  ok(!seqOf(crisis).includes('citations'), '危机轮次不带引用卡');

  const degrade = await parse(fs.readFileSync(path.join(SSE_DIR, 'degrade.sse'), 'utf8'));
  ok(one(degrade, 'error')?.code === 'LLM_UPSTREAM_ERROR' && one(degrade, 'error')?.retryable === true,
     '降级下发可重试的 LLM_UPSTREAM_ERROR');
  ok(!bodyOf(degrade).includes('LLM_UPSTREAM_ERROR') && !bodyOf(degrade).includes('"code"'),
     'error 事件的 JSON 没有混进气泡正文');

  const guard = await parse(fs.readFileSync(path.join(SSE_DIR, 'guard.sse'), 'utf8'));
  ok(one(guard, 'crisis')?.reason === 'OUTPUT', '输出护栏下发 crisis(OUTPUT)');
  ok(typeof one(guard, 'override') === 'string' && one(guard, 'override').includes('12356'),
     'override 带人工出口 12356，供前端整体覆盖气泡');

  const normal2 = await parse(fs.readFileSync(path.join(SSE_DIR, 'normal2.sse'), 'utf8'));
  const items = one(normal2, 'citations')?.items || [];
  ok(items.length === 2 && items.some(x => x.synthetic === true) && items.some(x => x.denseScore === null),
     '引用卡含合成角标与 denseScore=null（稀疏路命中）');
  const fol = one(normal2, 'followups')?.items || [];
  ok(fol.length === 3 && fol.every(x => x.length <= 20), 'followups 3 条且每条 ≤20 字');

  const recommend = await parse(fs.readFileSync(path.join(SSE_DIR, 'recommend.sse'), 'utf8'));
  // 事件里带的是服务端生成的真实会话 id，不是前端请求里我们随手传的 9001
  ok(typeof one(recommend, 'recommend')?.sessionId === 'number'
     && one(recommend, 'recommend').sessionId > 0,
     'recommend 携带服务端真实 sessionId');
  ok(one(recommend, 'meta')?.stage === 'SUMMARY_REFERRAL', '转介轮次阶段为 SUMMARY_REFERRAL');

  const topic = await parse(fs.readFileSync(path.join(SSE_DIR, 'topic.sse'), 'utf8'));
  ok(one(topic, 'meta')?.stage === 'CHIEF_COMPLAINT' && one(topic, 'meta')?.stageStep === 2,
     '换话题后阶段回退到 CHIEF_COMPLAINT / step 2');

  console.log('\n[3] 多行 data: 还原（SSE 协议约束 3）');
  const multiline = 'event: token\ndata: 第一行\ndata: 第二行\n\nevent: done\ndata: [DONE]\n\n';
  const ml = await parse(multiline);
  ok(bodyOf(ml) === '第一行\n第二行', '正文换行按 \\n 还原', JSON.stringify(bodyOf(ml)));
  ok(seqOf(ml).includes('done'), '同批字节里的 done 也收到');

  console.log('\n[4] 兼容旧后端（无 event: 字段的数据帧）');
  const legacy = await parse('data: 旧后端正文\n\ndata: [DONE]\n\n');
  ok(bodyOf(legacy) === '旧后端正文' && seqOf(legacy).includes('done'),
     '无 event 字段按 token 处理，[DONE] 按 done 处理');

  console.log('\n============================================================');
  console.log('端到端 SSE 冒烟：' + pass + ' 通过 / ' + fail + ' 失败');
  console.log('============================================================');
  process.exit(fail ? 1 : 0);
})().catch(e => { console.error('冒烟异常:', e); process.exit(1); });

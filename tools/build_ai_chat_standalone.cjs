'use strict'
/**
 * 把社区心理健康系统里的「AI 问诊」整页拆成一个自包含的单文件 HTML。
 *
 * 输入（只读，绝不修改）：
 *   psycare-web/src/views/consult/AiChat.vue
 *   psycare-web/src/stores/chat.ts
 *   psycare-web/src/api/consult.ts
 *   psycare-web/src/api/request.ts（仅作为行为参照，用 fetch 重写）
 *   psycare-web/src/components/{IconAi,RoleAvatar,MosaicLens,OrbNoise}.vue
 *   psycare-web/src/styles/{tokens,global}.css
 *   psycare-web/node_modules/vue/dist/vue.global.prod.js（Vue 3 full build，含模板编译器）
 *
 * 输出：ai-consult-standalone/ai-chat-assistant.html
 *
 * 策略要点：
 *   - Vue 运行时整段内联 => file:// 双击即开，零网络依赖
 *   - 组件 template 放在 <script type="text/x-template">，用 textContent 读取，避免任何转义
 *   - <script setup> -> setup()，Pinia store -> reactive 包装，axios -> fetch，antd -> 原生
 *   - 跨业务依赖（测评/推荐医生/路由）收敛成一组 stub，主业务逻辑一行不改
 */

const fs = require('fs')
const path = require('path')

const APP_ROOT = path.resolve(__dirname, '..')
// 本脚本是「从原系统源码重新生成单文件 HTML」的重建工具；产物已随本目录整体迁出、可独立运行。
// 仅重生成时才需要 psycare-web 源码，用环境变量 PSYCARE_WEB 指定其位置即可。
const WEB = process.env.PSYCARE_WEB || 'D:/WorkBuddy/2026-09-23-14-52-33/community-mental-health/psycare-web'
const SRC = path.join(WEB, 'src')
const OUT_DIR = path.join(APP_ROOT, 'ai-consult-standalone')
const OUT = path.join(OUT_DIR, 'ai-chat-assistant.html')
const ts = require(path.join(WEB, 'node_modules', 'typescript'))

function read(p) { return fs.readFileSync(p, 'utf8') }
function must(cond, msg) { if (!cond) throw new Error('[build] ' + msg) }
function rep(s, from, to, label) {
  must(s.indexOf(from) >= 0, '替换未命中: ' + label)
  return s.split(from).join(to)
}

/* ---------------- SFC 三段拆解 ---------------- */
function sfc(file) {
  const s = read(path.join(SRC, file))
  const t0 = s.indexOf('<template>')
  // 根 template 内部有嵌套 <template v-if>，必须取最后一个闭合标签
  const t1 = s.lastIndexOf('</template>')
  must(t0 >= 0 && t1 > t0, 'template 缺失: ' + file)
  const sc0 = s.indexOf('<script setup lang="ts">')
  const sc1 = sc0 >= 0 ? s.indexOf('</script>', sc0) : -1
  const st0 = s.indexOf('<style scoped>')
  const st1 = st0 >= 0 ? s.lastIndexOf('</style>') : -1
  return {
    template: s.slice(t0 + '<template>'.length, t1),
    script: sc0 >= 0 ? s.slice(sc0 + '<script setup lang="ts">'.length, sc1) : '',
    style: st0 >= 0 ? s.slice(st0 + '<style scoped>'.length, st1) : '',
  }
}

/* ---------------- TS -> JS ---------------- */
function stripImports(code) {
  const lines = code.split('\n')
  const out = []
  let skipping = false
  for (const line of lines) {
    if (!skipping && /^\s*import\s/.test(line)) {
      const singleLine = /from\s+['"][^'"]+['"]\s*;?\s*$/.test(line) || /^\s*import\s+['"][^'"]+['"]\s*;?\s*$/.test(line)
      if (!singleLine) skipping = true
      continue
    }
    if (skipping) {
      if (/from\s+['"][^'"]+['"]\s*;?\s*$/.test(line)) skipping = false
      continue
    }
    out.push(line)
  }
  return out.join('\n')
}

function ts2js(code) {
  code = stripImports(code)
  code = code.replace(/^\s*export\s+/gm, '')
  return ts.transpileModule(code, {
    fileName: 'module.ts',
    reportDiagnostics: false,
    compilerOptions: {
      target: ts.ScriptTarget.ES2020,
      module: ts.ModuleKind.ESNext,
      removeComments: false,
      isolatedModules: true,
      noUseStrict: true,
    },
  }).outputText
}

/** withDefaults(defineProps<...>(), {...}) -> const props = __props */
function stripPropsMacro(script, label) {
  const start = script.indexOf('const props = withDefaults(')
  must(start >= 0, 'props 宏未找到: ' + label)
  const endMark = '\n)'
  const end = script.indexOf(endMark, start)
  must(end > start, 'props 宏结束未找到: ' + label)
  return script.slice(0, start) + 'const props = __props' + script.slice(end + endMark.length)
}

function indent(code, n) {
  const pad = ' '.repeat(n)
  return code.split('\n').map((l) => (l.trim() ? pad + l : l)).join('\n')
}

function childComponent(name, tplId, scriptRaw, propsDef, extraReturn, preTransform) {
  let s = stripPropsMacro(scriptRaw, name)
  if (preTransform) s = preTransform(s)
  const js = ts2js(s)
  return [
    'const ' + name + ' = {',
    "  name: '" + name + "',",
    '  props: ' + propsDef + ',',
    "  template: tpl('" + tplId + "'),",
    // script 里已经由 stripPropsMacro 写入了 `const props = __props`，此处不可再声明
    '  setup(__props) {',
    indent(js, 4),
    '    return { ' + extraReturn.join(', ') + ' };',
    '  }',
    '};',
  ].join('\n')
}

/* ---------------- 读源码 ---------------- */
const main = sfc('views/consult/AiChat.vue')
const iconAi = sfc('components/IconAi.vue')
const roleAvatar = sfc('components/RoleAvatar.vue')
const mosaic = sfc('components/MosaicLens.vue')
const orb = sfc('components/OrbNoise.vue')
const consultRaw = read(path.join(SRC, 'api/consult.ts'))
const chatStoreRaw = read(path.join(SRC, 'stores/chat.ts'))
const tokensCss = read(path.join(SRC, 'styles/tokens.css'))
const globalCss = read(path.join(SRC, 'styles/global.css'))
const vueRuntime = read(path.join(WEB, 'node_modules/vue/dist/vue.global.prod.js'))
must(vueRuntime.indexOf('</script') < 0, 'Vue 运行时含 </script，需要转义')

/* ---------------- 主 template 裁剪 ---------------- */
let mainTpl = main.template

function cut(startMark, endMark, replacement, label) {
  const a = mainTpl.indexOf(startMark)
  must(a >= 0, '裁剪起点未命中: ' + label)
  const b = mainTpl.indexOf(endMark, a + startMark.length)
  must(b > a, '裁剪终点未命中: ' + label)
  mainTpl = mainTpl.slice(0, a) + replacement + mainTpl.slice(b)
}

const reportPlaceholder = [
  '      <div v-else-if="activeNav === \'report\'" class="chat-report">',
  '        <div class="report-inner">',
  '          <div class="report-state">',
  '            <div class="empty-orb is-small" aria-hidden="true">',
  '              <span class="orb-halo"></span>',
  '              <OrbNoise class="orb-field" :density="120" :dot-size="105" :speed="32" :spin-turns="1" :dpr-cap="2" />',
  '            </div>',
  '            <h2 class="rs-title">报告功能未接入</h2>',
  '            <p class="rs-desc">独立版只保留 AI 问诊小助手。测评报告属于其他业务模块，请接回原系统查看。</p>',
  '            <div class="rs-ops">',
  '              <button type="button" class="btn btn-primary" @click="goChatView">回到对话</button>',
  '            </div>',
  '          </div>',
  '        </div>',
  '      </div>',
  '',
  '      <!--',
  '        医生视图（顶部第二枚按钮）。独立版保留导航与容器，内容占位。',
  '        结构与「报告」逐层对齐，输入浮层同样被 v-if 卸载。',
  '      -->',
].join('\n')

const doctorPlaceholder = [
  '      <div v-else-if="activeNav === \'doctor\'" class="chat-doctors">',
  '        <div class="doctors-inner">',
  '          <header class="report-head">',
  '            <h2 class="report-heading">为你推荐的医生</h2>',
  '          </header>',
  '          <div class="report-state">',
  '            <h2 class="rs-title">医生推荐未接入</h2>',
  '            <p class="rs-desc">独立版只保留 AI 问诊小助手。医生推荐与测评数据属于其他业务模块，请接回原系统查看。</p>',
  '            <div class="rs-ops">',
  '              <button type="button" class="btn btn-primary" @click="goChatView">回到对话</button>',
  '            </div>',
  '          </div>',
  '        </div>',
  '      </div>',
  '',
].join('\n')

cut(
  '      <div v-else-if="activeNav === \'report\'" class="chat-report">',
  '      <div v-else-if="activeNav === \'doctor\'" class="chat-doctors">',
  reportPlaceholder,
  '报告视图 -> 占位',
)
cut(
  '      <div v-else-if="activeNav === \'doctor\'" class="chat-doctors">',
  '      <footer v-if="activeNav === \'chat\'" ref="footRef" class="chat-input">',
  doctorPlaceholder,
  '医生视图 -> 占位',
)
cut(
  '      <!--\n        关联测评 / 最近一次测评。',
  '      <!--\n        危机出口（条件触发）。',
  '',
  '右栏关联测评卡 -> 删除',
)
cut('      <!-- AI 推荐医生 -->', '      <!-- 边界声明 -->', '', '右栏推荐医生卡 -> 删除')

mainTpl = rep(mainTpl,
  '            <a-textarea\n' +
  '              ref="composerRef"\n' +
  '              v-model:value="input"\n' +
  '              :auto-size="{ minRows: 1, maxRows: 4 }"\n' +
  '              placeholder="说说你的感受…"\n' +
  '              :disabled="!chat.canSend"\n' +
  '              @pressEnter="onSend"\n' +
  '            />',
  '            <textarea\n' +
  '              ref="composerRef"\n' +
  '              v-model="input"\n' +
  '              class="composer-input"\n' +
  '              rows="1"\n' +
  '              placeholder="说说你的感受…"\n' +
  '              :disabled="!chat.canSend"\n' +
  '              @keydown="onComposerKeydown"\n' +
  '              @input="autoGrow"\n' +
  '            ></textarea>',
  'a-textarea -> 原生 textarea')

mainTpl = rep(mainTpl,
  '    <a-modal v-model:open="clearOpen" :footer="null" :width="468" centered title="清空会话">',
  '    <div v-if="clearOpen" class="cm-mask" @click.self="clearOpen = false">\n' +
  '      <div class="cm-modal" role="dialog" aria-modal="true" aria-label="清空会话">\n' +
  '        <div class="cm-modal-head">\n' +
  '          <h3>清空会话</h3>\n' +
  '          <button type="button" class="cm-close" aria-label="关闭" @click="clearOpen = false">×</button>\n' +
  '        </div>',
  'a-modal 开始标签 -> 原生遮罩')
mainTpl = rep(mainTpl, '    </a-modal>', '      </div>\n    </div>', 'a-modal 结束标签 -> 原生遮罩')

mainTpl = rep(mainTpl,
  ':title="promptsReady ? `填入输入框：${q}` : undefined"',
  ":title=\"promptsReady ? '填入输入框：' + q : undefined\"",
  '追问 chip title 表达式（避免模板字面量）')

must(mainTpl.indexOf('<a-button') < 0, '仍有 a-button 未移除')
must(mainTpl.indexOf('<a-spin') < 0, '仍有 a-spin 未移除')
must(mainTpl.indexOf('<a-textarea') < 0, '仍有 a-textarea 未移除')
must(mainTpl.indexOf('<a-modal') < 0, '仍有 a-modal 未移除')

/* ---------------- CSS ---------------- */
const mainCss = main.style
  .replace(/:deep\(\.ant-input([^)]*)\)/g, '.composer-input$1')
const css = [
  '/* ============ 设计 token（tokens.css 原样） ============ */',
  tokensCss,
  '',
  '/* ============ 全局重置（global.css 原样） ============ */',
  globalCss,
  '',
  '/* ============ AI 问诊页 scoped CSS（原样，:deep 已展开） ============ */',
  mainCss,
  '',
  '/* ============ RoleAvatar / MosaicLens / OrbNoise 样式 ============ */',
  roleAvatar.style,
  mosaic.style,
  orb.style,
  '',
  '/* ============ 独立版补充样式（仅补 antd 原先提供的外壳） ============ */',
  read(path.join(__dirname, 'ai_chat_standalone_extra.css')),
].join('\n')

/* ---------------- API 层 ---------------- */
let consultJs = ts2js(consultRaw)
consultJs = rep(consultJs, "fetch('/api/ai-consult/chat'", "fetch(api('/ai-consult/chat')", 'chatStream 的 fetch 地址')
consultJs = rep(consultJs, "localStorage.getItem('token')", 'getToken()', 'chatStream 的 token 读取')

/* ---------------- chat store ---------------- */
let chatStoreJs = ts2js(chatStoreRaw)
chatStoreJs = rep(chatStoreJs, "const useChatStore = defineStore('chat', () => {", 'function createChatStore() {', 'defineStore -> 普通工厂')
const lastBrace = chatStoreJs.lastIndexOf('})')
must(lastBrace > 0, 'chat store 结尾未找到')
chatStoreJs = chatStoreJs.slice(0, lastBrace) + '}' + chatStoreJs.slice(lastBrace + 2)

/* ---------------- 主组件 script ---------------- */
let mainScript = ts2js(main.script)

/* 自动收集所有顶层声明，生成 setup() 的 return，避免漏掉模板绑定 */
const declared = new Set()
for (const m of mainScript.matchAll(/^(?:const|let|var|function|async function)\s+([A-Za-z_$][\w$]*)/gm)) {
  declared.add(m[1])
}
const injected = [
  '    /* ---- 独立版新增：原生 textarea 的自动增高与回车发送 ---- */',
  '    function onComposerKeydown(e) {',
  "      if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); onSend(); }",
  '    }',
  '    function autoGrow(ev) {',
  '      const el = (ev && ev.target) || composerRef.value;',
  '      if (!el) return;',
  "      el.style.height = 'auto';",
  '      const lh = parseFloat(getComputedStyle(el).lineHeight) || 24;',
  "      el.style.height = Math.min(lh * 4, el.scrollHeight) + 'px';",
  '    }',
  '    watch(input, () => nextTick(() => autoGrow()));',
  '    onMounted(() => nextTick(() => autoGrow()));',
].join('\n')
const returnNames = [...new Set([...declared, 'onComposerKeydown', 'autoGrow'])]
  .filter((n) => /^[A-Za-z_$][\w$]*$/.test(n))
const returnStmt = [
  '    return {',
  returnNames.map((n) => '      ' + n).join(',\n'),
  '    };',
].join('\n')
mainScript = mainScript + '\n' + injected + '\n' + returnStmt

/* ---------------- 子组件 JS ---------------- */
let uidSeed = 0
const iconAiJs = [
  'const IconAi = {',
  "  name: 'IconAi',",
  "  template: tpl('tpl-iconai')",
  '};',
].join('\n')

const roleAvatarJs = childComponent(
  'RoleAvatar', 'tpl-roleavatar', roleAvatar.script,
  "{ role: { type: String, default: 'user' }, size: { type: Number, default: 0 }, src: { type: String, default: '' } }",
  [
    'props',
    'role: computed(() => props.role)',
    'src: computed(() => props.src)',
    'showImg', 'gradId', 'themeStyle', 'onImgError',
  ],
  (s) => s.replace(/useId\(\)/g, '__uid()'),
)

const mosaicJs = childComponent(
  'MosaicLens', 'tpl-mosaic', mosaic.script,
  '{' + [
    "background: { type: String, default: '' }",
    "color1: { type: String, default: '' }",
    "color2: { type: String, default: '' }",
    'speed: { type: Number, default: 100 }',
    'size: { type: Number, default: 200 }',
    'angle: { type: Number, default: 0 }',
    'tileSize: { type: Number, default: 6 }',
    'hover: { type: Number, default: 75 }',
    'reach: { type: Number, default: 288 }',
    'dprCap: { type: Number, default: 2 }',
  ].join(', ') + '}',
  ['rootEl', 'canvasEl'],
)

const orbJs = childComponent(
  'OrbNoise', 'tpl-orb', orb.script,
  '{' + [
    'width: { type: Number, default: 0 }',
    'height: { type: Number, default: 0 }',
    "dotColor: { type: String, default: '' }",
    'density: { type: Number, default: 300 }',
    'dotSize: { type: Number, default: 100 }',
    'speed: { type: Number, default: 50 }',
    'spinTurns: { type: Number, default: 1 }',
    'ball: { type: Object, default: () => ({}) }',
    'pointer: { type: Object, default: () => ({}) }',
    'dprCap: { type: Number, default: 2 }',
    'fill: { type: Number, default: 0.415 }',
    'interactive: { type: Boolean, default: false }',
  ].join(', ') + '}',
  ['props', 'rootEl', 'canvasEl', 'rootStyle', 'interactive: computed(() => props.interactive)'],
)

/* ---------------- 手写运行时片段 ---------------- */
const configJs = [
  '  /* ==================== 配置（唯一需要改的地方） ==================== */',
  '  const qs = new URLSearchParams(location.search);',
  '  const CONFIG = {',
  "    mode: qs.get('mode') || 'mock',            // 'mock' = 内置演示流；'real' = 请求真实后端",
  "    baseUrl: qs.get('baseUrl') || 'http://localhost:18989/api',",
  "    token: qs.get('token') || '',             // JWT，真实模式必填；也可由 localStorage 的 token 提供",
  '  };',
  "  if (qs.get('token')) localStorage.setItem('token', qs.get('token'));",
  '  function api(p) { return CONFIG.baseUrl.replace(/\\/+$/, \'\') + p; }',
  '  function getToken() { return CONFIG.token || localStorage.getItem(\'token\') || \'\'; }',
  '  function __uid() { return \'wb-uid-\' + (++__uidSeed); }',
  '  let __uidSeed = 0;',
].join('\n')

const toastJs = [
  '  /* ==================== 轻量提示（替代 ant-design-vue 的 message） ==================== */',
  '  const toast = (function () {',
  '    let host = null;',
  '    function show(text, kind) {',
  '      if (!host) { host = document.createElement(\'div\'); host.className = \'wb-toast-host\'; document.body.appendChild(host); }',
  '      const el = document.createElement(\'div\');',
  '      el.className = \'wb-toast is-\' + kind;',
  '      el.textContent = text;',
  '      host.appendChild(el);',
  "      setTimeout(() => { el.classList.add('is-out'); setTimeout(() => el.remove(), 300); }, 2800);",
  '    }',
  '    return { error: (m) => show(m, \'error\'), success: (m) => show(m, \'success\'), info: (m) => show(m, \'info\') };',
  '  })();',
  '  const message = toast;',
].join('\n')

const httpJs = [
  '  /* ==================== HTTP 层（axios -> 原生 fetch，行为对齐 api/request.ts） ==================== */',
  '  function authHeaders(withJson) {',
  '    const h = {};',
  '    if (withJson) h[\'Content-Type\'] = \'application/json\';',
  '    const t = getToken();',
  '    if (t) h[\'Authorization\'] = \'Bearer \' + t;',
  '    return h;',
  '  }',
  '  async function parseBody(res) {',
  '    try { return await res.json(); } catch { return null; }',
  '  }',
  '  async function get(url, params) {',
  '    let u = api(url);',
  '    if (params) u += \'?\' + new URLSearchParams(params).toString();',
  '    const res = await fetch(u, { headers: authHeaders(false) });',
  '    const body = await parseBody(res);',
  '    if (!res.ok) { const m = (body && body.msg) || (\'HTTP \' + res.status); toast.error(m); throw new Error(m); }',
  '    // 业务失败走 HTTP 200 + body.code（见项目硬约定 #63）',
  '    if (body && typeof body === \'object\' && \'code\' in body && body.code !== 200) {',
  '      const m = body.msg || \'请求失败\'; toast.error(m); throw new Error(m);',
  '    }',
  '    return body && \'data\' in body ? body.data : body;',
  '  }',
  '  async function postRaw(url, data) {',
  '    const res = await fetch(api(url), {',
  "      method: 'POST',",
  '      headers: authHeaders(data !== undefined),',
  '      body: data !== undefined ? JSON.stringify(data) : undefined,',
  '    });',
  '    const body = await parseBody(res);',
  '    if (!res.ok) { const m = (body && body.msg) || (\'HTTP \' + res.status); toast.error(m); throw new Error(m); }',
  '    return body;',
  '  }',
  '  function unwrapResult(body) {',
  '    if (body && typeof body === \'object\' && \'data\' in body && \'code\' in body) return body.data;',
  '    return body;',
  '  }',
].join('\n')

const mockJs = [
  '  /* ==================== 演示模式：内置 SSE 流（无需后端即可完整交互） ==================== */',
  '  const Mock = (function () {',
  '    let turn = 0;',
  '    const sleep = (ms) => new Promise((r) => setTimeout(r, ms));',
  '    const STAGES = [',
  "      { stage: 'OPENING', stageLabel: '建立联结', stageStep: 1, stageGoal: '共情、确认来意，问一个最关键的问题' },",
  "      { stage: 'CHIEF_COMPLAINT', stageLabel: '主诉澄清', stageStep: 2, stageGoal: '追问程度与生活影响' },",
  "      { stage: 'SUMMARY_REFERRAL', stageLabel: '建议转介', stageStep: 3, stageGoal: '复述、给建议' },",
  '    ];',
  '    const USAGE = { promptTokens: 128, completionTokens: 96, cachedTokens: 0, reasoningTokens: 12, totalTokens: 236 };',
  '    function replyFor(text, n) {',
  "      if (n === 1) return '谢谢你愿意说出来。' + (text.length > 12 ? '你提到的这些，' : '') + '我想先确认一下：这种感觉大概持续多久了？最近有没有哪件事让它变得更明显一些？不用急着说清楚，按你的节奏来就好。';",
  "      if (n === 2) return '我大概明白了。听起来它已经不只是「那天心情不好」，而是会连着影响睡眠和白天做事的状态。这阵子你身边有没有能说上几句话的人？另外想问一句：如果今晚只能试一件小事，你更希望先让身体松一点，还是先把脑子里的念头理一理？';",
  "      return '我把我们聊到的放在一起看：困扰主要集中在入睡和白天紧绷，你已经撑了一段时间，也一直在自己想办法。可以先从一件很小的事开始——固定一个上床时间、睡前把手机放远一点，做不到也没关系。如果这个状态再持续两周，或者明显影响到吃饭、上班，找专业人士聊一次会更稳妥。需要我为你推荐合适的医生吗？';",
  '    }',
  '    async function emit(h, text) {',
  '      for (let i = 0; i < text.length; i += 3) {',
  '        h.onToken && h.onToken(text.slice(i, i + 3));',
  '        await sleep(26);',
  '      }',
  '    }',
  '    return {',
  '      async openSession() { return { sessionId: 9001 }; },',
  '      async closeSession() {},',
  '      async clearMessages() { return 0; },',
  '      async listSessions() {',
  '        return [{ sessionId: 9001, status: \'OPEN\', assessmentId: null, messageCount: 0,',
  '          lastMessage: null, lastAt: null, createdAt: null }];',
  '      },',
  '      async sessionDetail(id) {',
  '        return { sessionId: id, status: \'OPEN\', stage: \'OPENING\', stageLabel: \'建立联结\',',
  '          stageStep: 1, summary: null, messages: [] };',
  '      },',
  '      async chatStream(sid, content, h) {',
  '        turn += 1;',
  '        const stage = STAGES[Math.min(turn - 1, 2)];',
  '        h.onMeta && h.onMeta(Object.assign({ sessionId: sid, userMessageId: turn,',
  "          traceId: 'mock-' + turn, model: 'mock-assistant', stageTotal: 3 }, stage));",
  '        // 首帧延迟：让「等待态 + 慢提示」有机会出现',
  '        await sleep(1200);',
  '        const text = String(content || \'\').trim();',
  "        const crisis = ['不想活', '自杀', '活不下去', '结束生命', '伤害自己'].some((w) => text.includes(w));",
  '        const failing = /报错|error|失败测试/i.test(text);',
  "        const agreeing = /^(好的|好|可以|需要|嗯|是的|行)/.test(text) && turn >= 3;",
  '        if (crisis) {',
  "          h.onCrisis && h.onCrisis({ reason: 'INPUT' });",
  "          await emit(h, '我听到你说的了，这几句话听起来很重。你不需要一个人扛着。现在就请联系专业人员：全国心理援助热线 12356，或北京心理危机干预中心 010-82951332。如果身边有人能陪你，先让他们待在你旁边。');",
  '          h.onUsage && h.onUsage(USAGE);',
  '          h.onDone && h.onDone();',
  '          return; // 危机轮次不生成 followups',
  '        }',
  '        if (failing) {',
  "          h.onError && h.onError({ code: 'LLM_UPSTREAM_ERROR', msg: '模型服务繁忙，请稍后重试', retryable: true });",
  "          await emit(h, '这会儿没能连上模型，先别急。你可以稍后点「重试」，也可以随时找医生聊一聊，或拨打全国心理援助热线 12356。');",
  '          h.onUsage && h.onUsage(USAGE);',
  '          h.onDone && h.onDone();',
  '          return; // 降级轮次不生成 followups',
  '        }',
  '        if (turn >= 2) {',
  '          h.onCitations && h.onCitations({ items: [{',
  '            chunkId: 14, docId: 1, docTitle: \'睡眠与情绪自助手册\',',
  '            section: \'第二章 · 睡前放松\', snippet: \'规律作息与放松训练对入睡困难有稳定帮助…\',',
  '            score: 0.72, denseScore: 0.81, synthetic: false,',
  '          }] });',
  '        }',
  '        await emit(h, replyFor(text, turn));',
  '        h.onUsage && h.onUsage(USAGE);',
  '        if (agreeing) h.onRecommend && h.onRecommend({ sessionId: sid });',
  '        h.onDone && h.onDone();   // 正文结束即解锁输入',
  '        await sleep(900);',
  "        h.onFollowups && h.onFollowups({ items: ['能给我一个今晚就能试的具体做法吗？', '这种情况需要去看医生吗？', '我该怎么跟家人开口说这件事？'] });",
  '      },',
  '    };',
  '  })();',
].join('\n')

const stubJs = [
  '  /* ==================== 跨业务适配层（可插拔 stub，不含任何测评/推荐/路由实现） ==================== */',
  '  // 这一段是「原有业务」被剥离后留下的接缝。做新助手时，把下面几个函数换成自己的数据源即可；',
  '  // 对话主链路（store / SSE / 状态机）完全不依赖它们。',
  '  const Placeholder = { template: \'<div class="report-state"><p class="rs-desc">该模块未接入独立版。</p></div>\' };',
  '  function useRoute() { return { query: {} }; }',
  '  function useRouter() { return { push: (p) => toast.info(\'独立版未接入该页面：\' + p) }; }',
  '  function useAssessmentStore() {',
  '    return {',
  '      // 原 Pinia store 的属性在组件里是解包后的普通数组，这里必须给数组而不是 ref',
  '      history: [], scales: [],',
  '      findHistory: () => undefined,',
  '      loadScales: () => {}, loadHistory: () => Promise.resolve(),',
  '    };',
  '  }',
  '  async function getLatestReport() { return null; }',
  '  async function getRecommendDoctors() { return []; }',
  '  function formatMatchBasis() { return \'\'; }',
  "  const RISK_LEVEL_DESC = { A: '低风险', B: '中风险', C: '高风险', D: '危机' };",
  '  const AssessmentReport = Placeholder;',
  '  const RecommendedDoctors = Placeholder;',
  '  const RiskLevelTag = Placeholder;',
].join('\n')

const apiWrapJs = [
  '  /* ==================== 服务请求层：真实实现 / 演示实现的统一开关 ==================== */',
  '  const ConsultApi = (function () {',
  consultJs,
  '    return { openSession, closeSession, clearMessages, chatStream, listSessions, sessionDetail, STAGE_FLOW, STAGE_TOTAL };',
  '  })();',
  "  const pick = (name) => (...args) => (CONFIG.mode === 'mock' ? Mock[name](...args) : ConsultApi[name](...args));",
  '  const apiFacade = {',
  '    openSession: pick(\'openSession\'),',
  '    closeSession: pick(\'closeSession\'),',
  '    clearMessages: pick(\'clearMessages\'),',
  '    chatStream: pick(\'chatStream\'),',
  '    listSessions: pick(\'listSessions\'),',
  '    sessionDetail: pick(\'sessionDetail\'),',
  '    STAGE_FLOW: ConsultApi.STAGE_FLOW,',
  '    STAGE_TOTAL: ConsultApi.STAGE_TOTAL,',
  '  };',
  '  const { openSession, closeSession, chatStream, listSessions, sessionDetail, STAGE_FLOW, STAGE_TOTAL } = apiFacade;',
  '  const clearMessagesApi = apiFacade.clearMessages;',
].join('\n')

const appJs = [
  '(function () {',
  "'use strict';",
  '  const { createApp, ref, computed, reactive, watch, nextTick, onMounted, onBeforeUnmount } = Vue;',
  '  function tpl(id) { return document.getElementById(id).textContent; }',
  '',
  configJs,
  '',
  toastJs,
  '',
  httpJs,
  '',
  mockJs,
  '',
  apiWrapJs,
  '',
  '  /* ==================== 对话状态机（stores/chat.ts 原逻辑，Pinia -> reactive） ==================== */',
  chatStoreJs,
  '  function useChatStore() { return reactive(createChatStore()); }',
  '',
  stubJs,
  '',
  '  /* ==================== 内联子组件 ==================== */',
  iconAiJs,
  '',
  roleAvatarJs,
  '',
  mosaicJs,
  '',
  orbJs,
  '',
  '  /* ==================== 主组件：AI 问诊小助手（前端唯一入口） ==================== */',
  '  const AiChat = {',
  "    name: 'AiChat',",
  '    components: { IconAi, RoleAvatar, MosaicLens, OrbNoise,',
  '      AssessmentReport, RecommendedDoctors, RiskLevelTag },',
  "    template: tpl('tpl-main'),",
  '    setup() {',
  indent(mainScript, 6),
  '    },',
  '  };',
  '',
  "  createApp(AiChat).mount('#app');",
  '})();',
].join('\n')

/* ---------------- 组装 HTML ---------------- */
const headNote = [
  '<!--',
  '  AI 问诊小助手 · 独立单文件模块',
  '  ============================================================================',
  '  来源：community-mental-health / psycare-web（Vue 3 + TS + Vite + Pinia + antd-vue）',
  '  本文件把 views/consult/AiChat.vue 整页拆出来，去掉了其他页面、菜单、路由与',
  '  测评/推荐医生等业务，只渲染 AI 问诊小助手。原有界面、问答交互、状态处理、',
  '  样式和 SSE 服务请求逻辑全部保留。',
  '',
  '  【怎么跑】',
  '    双击本文件即可，零依赖、零构建、可离线。Vue 3.5 full build 已内联在下方。',
  '    默认 mode=mock：内置演示 SSE 流，可完整体验空态、等待态、流式输出、',
  '    追问建议、RAG 引用卡、危机态、错误与重试、推荐分析动画。',
  '',
  '  【接真实后端】',
  '    方式一（改代码）：把 CONFIG.mode 改成 \'real\'，按需设置 baseUrl / token。',
  '    方式二（不改代码）：地址栏加 ?mode=real&token=<JWT>&baseUrl=http://localhost:18989/api',
  '    ⚠️ file:// 页面请求 http://localhost:18989 属于跨域，需要后端允许 CORS；',
  '       用本地静态服务（如 vite / nginx）同源托管时无需额外配置。',
  '    ⚠️ 后端 context-path 是 /api，baseUrl 必须包含它。',
  '',
  '  【怎么继续开发新助手】',
  '    文件按分区组织，顺序即依赖顺序：配置 -> 提示 -> HTTP -> 演示流 -> 服务请求层',
  '    -> 状态机(stores/chat.ts) -> 适配层 stub -> 4 个子组件 -> 主组件 -> createApp。',
  '    换模型/换接口：改「服务请求层」里的 chatStream；换界面：改 tpl-main；',
  '    换状态规则：改「对话状态机」；去掉演示：删 Mock 并把 CONFIG.mode 固定为 real。',
  '  ============================================================================',
  '-->',
].join('\n')

const html = [
  '<!DOCTYPE html>',
  '<html lang="zh-CN">',
  '<head>',
  '  <meta charset="UTF-8">',
  '  <meta name="viewport" content="width=device-width, initial-scale=1.0">',
  '  <title>AI 问诊小助手 · 独立模块</title>',
  headNote,
  '  <style>',
  css,
  '  </style>',
  '</head>',
  '<body>',
  '  <div id="app"></div>',
  '',
  '  <!-- ============ Vue 3.5 full build（含模板编译器，整段内联，无外部依赖） ============ -->',
  '  <script>',
  vueRuntime,
  '  </script>',
  '',
  '  <!-- ============ 组件模板：text/x-template + textContent，零转义 ============ -->',
  '  <script type="text/x-template" id="tpl-main">',
  mainTpl,
  '  </script>',
  '  <script type="text/x-template" id="tpl-iconai">',
  iconAi.template,
  '  </script>',
  '  <script type="text/x-template" id="tpl-roleavatar">',
  roleAvatar.template,
  '  </script>',
  '  <script type="text/x-template" id="tpl-mosaic">',
  mosaic.template,
  '  </script>',
  '  <script type="text/x-template" id="tpl-orb">',
  orb.template,
  '  </script>',
  '',
  '  <!-- ============ 模块逻辑 ============ -->',
  '  <script>',
  appJs,
  '  </script>',
  '</body>',
  '</html>',
  '',
].join('\n')

fs.mkdirSync(OUT_DIR, { recursive: true })
fs.writeFileSync(OUT, html, 'utf8')
console.log('生成:', OUT)
console.log('大小:', (Buffer.byteLength(html, 'utf8') / 1024).toFixed(1), 'KB')
console.log('主模板行数:', mainTpl.split('\n').length, '| 主 script 行数:', mainScript.split('\n').length)
console.log('setup return 绑定数:', returnNames.length)

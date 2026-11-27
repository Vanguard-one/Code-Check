'use strict'
/** 单文件 HTML 自检：JS 语法 / Vue 模板编译 / setup 绑定覆盖 / 残留 antd 标签 */
const fs = require('fs')
const path = require('path')
const APP_ROOT = path.resolve(__dirname, '..')
// 深度模板编译自检才需要原系统 psycare-web 的 node_modules；可用环境变量 PSYCARE_WEB 指定位置。
const WEB = process.env.PSYCARE_WEB || 'D:/WorkBuddy/2026-09-23-14-52-33/community-mental-health/psycare-web'
const HTML = path.join(APP_ROOT, 'ai-consult-standalone', 'ai-chat-assistant.html')
const { compile } = require(path.join(WEB, 'node_modules/@vue/compiler-dom'))

const html = fs.readFileSync(HTML, 'utf8')
let fail = 0
function ok(cond, msg, extra) {
  if (cond) console.log('  PASS  ' + msg)
  else { console.log('  FAIL  ' + msg + (extra ? ' -> ' + extra : '')); fail++ }
}

/* --- 拆出各段 --- */
const scriptChunks = html.split('<script>')
ok(scriptChunks.length === 3, '存在两段无 type 的 script（Vue 运行时 + 模块逻辑）', '实际 ' + (scriptChunks.length - 1))
const vueSrc = scriptChunks[1].split('</script>')[0]
const appJs = scriptChunks[2].split('</script>')[0]

const tpls = {}
const tplRe = /<script type="text\/x-template" id="([^"]+)">([\s\S]*?)<\/script>/g
let m
while ((m = tplRe.exec(html))) tpls[m[1]] = m[2]
const css = html.split('<style>')[1].split('</style>')[0]

console.log('\n[1] 结构与残留检查')
ok(Object.keys(tpls).length === 5, '5 个 x-template 块', Object.keys(tpls).join(','))
ok(css.indexOf(':deep(') < 0, 'CSS 中无 :deep() 残留')
ok(css.indexOf('.ant-input') < 0, 'CSS 中无 .ant-input 残留')
ok(css.indexOf('.composer-input') > 0, 'CSS 已改写到 .composer-input')
for (const tag of ['a-button', 'a-textarea', 'a-modal', 'a-spin', 'router-link', 'router.push']) {
  const all = Object.values(tpls).join('\n')
  ok(all.indexOf('<' + tag) < 0 && all.indexOf(tag + '(') < 0, '模板中无 ' + tag + ' 残留')
}
ok(appJs.indexOf('defineStore(') < 0, '无 Pinia defineStore 残留')
ok(appJs.indexOf('from \'axios\'') < 0 && appJs.indexOf('axios.') < 0, '无 axios 残留')
ok(vueSrc.length > 100000, 'Vue full build 已内联', vueSrc.length + ' 字节')

console.log('\n[2] JS 语法检查')
try { new Function(appJs); ok(true, '模块逻辑语法合法') }
catch (e) { ok(false, '模块逻辑语法合法', e.message) }
try { new Function(vueSrc); ok(true, 'Vue 运行时语法合法') }
catch (e) { ok(false, 'Vue 运行时语法合法', e.message) }

console.log('\n[3] Vue 运行时可用性')
const Vue = new Function(vueSrc + '\nreturn (typeof Vue !== "undefined") ? Vue : undefined;')()
ok(!!Vue && Vue.version, 'Vue 版本可读取', Vue && Vue.version)
ok(typeof Vue.compile === 'function', 'Vue 含模板编译器 compile()')
ok(typeof Vue.createApp === 'function', 'Vue 含 createApp()')

console.log('\n[4] 逐块模板编译（compiler-dom function mode，生成可执行 render）')
for (const [id, tpl] of Object.entries(tpls)) {
  const errs = []
  let compiled
  try {
    compiled = compile(tpl, { mode: 'function', hoistStatic: true, onError: (e) => errs.push(e.message) })
  } catch (e) { errs.push(e.message) }
  ok(errs.length === 0, id + ' 无编译错误', errs.join(' | '))
  try {
    const render = new Function('Vue', compiled.code)(Vue)
    ok(typeof render === 'function', id + ' render 可执行 (' + tpl.split('\n').length + ' 行)')
  } catch (e) {
    ok(false, id + ' render 可执行', e.message)
  }
}

console.log('\n[5] 主模板 _ctx 绑定覆盖')
const mainCode = compile(tpls['tpl-main'], { mode: 'module' }).code
const ctxNames = new Set([...mainCode.matchAll(/_ctx\.([A-Za-z_$][\w$]*)/g)].map((x) => x[1]))
// appJs 里最后一个 return { ... }; 即 setup 的返回清单
const rb = appJs.lastIndexOf('    return {')
const re = appJs.indexOf('    };', rb)
const returnBody = appJs.slice(rb, re)
const returned = new Set([...returnBody.matchAll(/^\s+([A-Za-z_$][\w$]*)\s*,?\s*$/gm)].map((x) => x[1]))
const components = new Set(['IconAi', 'RoleAvatar', 'MosaicLens', 'OrbNoise', 'AssessmentReport', 'RecommendedDoctors', 'RiskLevelTag', 'Transition'])
const builtins = new Set(['$slots', '$attrs', '$emit', '$props', '$options', '$refs', '$el', '$forceUpdate', '$nextTick', '$watch'])
const missing = [...ctxNames].filter((n) => !returned.has(n) && !components.has(n) && !builtins.has(n))
console.log('  _ctx 引用数:', ctxNames.size, '| setup return 数:', returned.size)
ok(missing.length === 0, '所有模板绑定都在 setup return 中', missing.join(', '))

console.log('\n[6] 关键运行时符号存在性（静态）')
for (const sym of ['createChatStore', 'useChatStore', 'chatStream', 'openSession', 'clearMessagesApi',
  'get', 'postRaw', 'unwrapResult', 'CONFIG', 'Mock', 'ConsultApi', 'toast', 'message',
  'MosaicLens', 'OrbNoise', 'RoleAvatar', 'IconAi', 'AiChat', 'onComposerKeydown', 'autoGrow']) {
  ok(appJs.indexOf(sym) >= 0, '符号 ' + sym)
}

console.log('\n[7] 产物统计')
console.log('  文件:', HTML)
console.log('  大小:', (Buffer.byteLength(html, 'utf8') / 1024).toFixed(1), 'KB')
console.log('  CSS 行数:', css.split('\n').length)
console.log('  结论:', fail === 0 ? '全部通过' : fail + ' 项失败')
process.exit(fail === 0 ? 0 : 1)

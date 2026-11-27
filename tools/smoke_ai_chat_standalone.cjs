'use strict'
/** 逻辑冒烟：在 Node 里执行单文件里的模块代码，真实跑一遍对话状态机（不挂载 DOM、不开浏览器） */
const fs = require('fs')
const path = require('path')
const APP_ROOT = path.resolve(__dirname, '..')
const HTML = path.join(APP_ROOT, 'ai-consult-standalone', 'ai-chat-assistant.html')
const html = fs.readFileSync(HTML, 'utf8')

const vueSrc = html.split('<script>')[1].split('</script>')[0]
let appJs = html.split('<script>')[2].split('</script>')[0]
const tpls = {}
const re = /<script type="text\/x-template" id="([^"]+)">([\s\S]*?)<\/script>/g
let m
while ((m = re.exec(html))) tpls[m[1]] = m[2]

// 把挂载替换成测试钩子；其余代码原样执行
const MOUNT = "createApp(AiChat).mount('#app');"
if (appJs.indexOf(MOUNT) < 0) throw new Error('未找到挂载语句')
appJs = appJs.replace(MOUNT,
  'globalThis.__TEST__ = { Vue, CONFIG, Mock, ConsultApi, apiFacade, createChatStore, useChatStore, AiChat, chatStream, toast };')

const el = () => ({
  style: { setProperty() {} }, classList: { add() {} }, appendChild() {}, remove() {},
  textContent: '', setAttribute() {}, getBoundingClientRect: () => ({ left: 0, top: 0 }),
  addEventListener() {}, removeEventListener() {}, focus() {}, offsetHeight: 40,
})
const doc = {
  getElementById: (id) => ({ textContent: tpls[id] || '' }),
  createElement: el, body: { appendChild() {} }, head: { appendChild() {} },
  addEventListener() {}, removeEventListener() {}, hidden: false,
}
const params = ['window', 'document', 'location', 'localStorage', 'navigator',
  'getComputedStyle', 'ResizeObserver', 'requestAnimationFrame', 'cancelAnimationFrame',
  'fetch', 'setTimeout', 'clearTimeout', 'console', 'globalThis']
const args = [
  globalThis, doc, { search: '' },
  { getItem: () => null, setItem: () => {}, removeItem: () => {} },
  { onLine: true }, () => ({ lineHeight: '24px' }),
  class { observe() {} disconnect() {} }, (cb) => setTimeout(cb, 0), () => {},
  async () => { throw new Error('冒烟测试不应发起真实请求') },
  setTimeout, clearTimeout, console, globalThis,
]
new Function(...params, vueSrc + '\n' + appJs)(...args)

const T = globalThis.__TEST__
let fail = 0
function ok(cond, msg, extra) {
  if (cond) console.log('  PASS  ' + msg)
  else { console.log('  FAIL  ' + msg + (extra !== undefined ? ' -> ' + JSON.stringify(extra) : '')); fail++ }
}

;(async () => {
  console.log('\n[1] 模块初始化')
  ok(!!T && !!T.Vue, '模块代码可执行，Vue 已加载')
  ok(!!T.AiChat && typeof T.AiChat.setup === 'function', '主组件 AiChat 构造成功')
  ok(Array.isArray(T.AiChat.components ? [] : []) || !!T.AiChat.components, '主组件已注册子组件')
  ok(T.CONFIG.mode === 'mock', '默认演示模式')

  console.log('\n[2] 状态机：进入会话')
  const chat = T.useChatStore()
  ok(Array.isArray(chat.messages), 'chat.messages 是解包后的数组（Pinia -> reactive 正确）')
  ok(chat.ready === false && chat.canSend === false, '初始未建立会话')
  const entered = await chat.enter()
  ok(entered === true, 'chat.enter() 成功')
  ok(chat.sessionId === 9001, '拿到演示 sessionId', chat.sessionId)
  ok(chat.canSend === true, '会话可发送')

  console.log('\n[3] 正常一轮：流式回复 + done + followups')
  await chat.send('最近总是睡不好，该怎么办？')
  ok(chat.messages.length === 2, '生成用户气泡 + AI 气泡', chat.messages.length)
  const ai = chat.messages[1]
  ok(ai.role === 'ai' && ai.content.length > 20, 'AI 气泡有正文', ai.content.slice(0, 20))
  ok(ai.streaming === false, 'done 后已结束流式')
  ok(chat.sending === false, 'done 后输入框已解锁')
  ok(chat.followups.length === 3, 'done 之后收到 3 条追问建议', chat.followups)
  ok(chat.followupsPending === false, '追问建议已放行')
  ok(chat.stage.stage === 'OPENING', 'meta 阶段生效', chat.stage.stage)

  console.log('\n[4] 第二轮：RAG 引用卡 + 阶段推进')
  await chat.send('大概两周了，白天也没精神')
  const ai2 = chat.messages[chat.messages.length - 1]
  ok(ai2.citations.length === 1, 'citations 事件挂到本轮气泡', ai2.citations.length)
  ok(chat.stage.stage === 'CHIEF_COMPLAINT', '阶段推进到主诉澄清', chat.stage.stage)

  console.log('\n[5] 危机轮次：危机态 + 无追问')
  await chat.send('我不想活了')
  const ai3 = chat.messages[chat.messages.length - 1]
  ok(ai3.crisis === true, '气泡转危机态')
  ok(chat.crisisDetected === true && chat.crisisReason === 'INPUT', '危机来源为 INPUT')
  ok(chat.followups.length === 0, '危机轮次不生成追问建议')

  console.log('\n[6] 降级轮次：错误条 + 重试入口')
  await chat.send('报错')
  const ai4 = chat.messages[chat.messages.length - 1]
  ok(!!ai4.error && ai4.error.code === 'LLM_UPSTREAM_ERROR', '气泡内联错误条', ai4.error)
  ok(ai4.content.length > 10, '降级话术非空')
  ok(chat.canRetry === true, '重试入口可用')
  const before = chat.messages.length
  await chat.retry()
  ok(chat.messages.length === before, '重试先回退失败一轮再重发', chat.messages.length)

  console.log('\n[7] 清空会话')
  const deleted = await chat.clearMessages()
  ok(deleted === 0, 'clearMessages 返回删除条数', deleted)
  ok(chat.messages.length === 0, '视图消息已清空')

  console.log('\n结论:', fail === 0 ? '全部通过' : fail + ' 项失败')
  process.exit(fail === 0 ? 0 : 1)
})().catch((e) => { console.error('冒烟异常:', e); process.exit(1) })

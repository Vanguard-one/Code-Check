# -*- coding: utf-8 -*-
"""
把上一轮拆分出的自包含前端 HTML 接入 Spring Boot 工程：
  1) 复制到 src/main/resources/static/index.html
  2) CONFIG 默认从 mock -> real，baseUrl 从绝对地址 -> 同源相对 /api
  3) 换掉文件头的使用说明

只读源文件，不改动 ai-consult-standalone/ 里的任何东西。
"""
import io
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "ai-consult-standalone", "ai-chat-assistant.html")
DST = os.path.join(ROOT, "ai-assistant-app", "src", "main", "resources", "static", "index.html")

with io.open(SRC, encoding="utf-8") as f:
    s = f.read()


def replace_once(text, old, new, label):
    count = text.count(old)
    if count != 1:
        raise SystemExit("替换失败 [%s]：期望出现 1 次，实际 %d 次" % (label, count))
    print("OK  %s" % label)
    return text.replace(old, new, 1)


# ---------- 1) 顶部说明注释 ----------
start = s.index("<!--")
end = s.index("-->", start) + len("-->")
NEW_COMMENT = """<!--
  AI 问诊小助手 · 前后端一体工程的前端入口
  ============================================================================
  来源：community-mental-health / psycare-web（Vue 3 + TS + Vite + Pinia + antd-vue）
  本文件把 views/consult/AiChat.vue 整页拆出来，去掉了其他页面、菜单、路由与
  测评/推荐医生等业务，只渲染 AI 问诊小助手。原有界面、问答交互、状态处理、
  样式和 SSE 服务请求逻辑全部保留。Vue 3 full build 已内联，零前端构建。

  【怎么跑】
    本文件由 Spring Boot 同源托管，不要双击打开。
    运行 ai-assistant-app 的 AiAssistantApplication（或 mvn spring-boot:run），
    浏览器访问 http://localhost:18989/api/ 即可。
    默认 mode=real：请求本工程自己的 /api/ai-consult/* 接口，无需 token、无需跨域配置。

  【切回纯前端演示】
    地址栏加 ?mode=mock —— 走文件内置的演示 SSE 流，完全不发网络请求，
    可离线体验空态 / 等待态 / 流式输出 / 追问建议 / RAG 引用卡 / 危机态 /
    错误与重试 / 推荐分析动画。

  【接别的后端】
    ?baseUrl=http://localhost:18989/api&token=<JWT>
    ⚠️ baseUrl 必须含后端的 context-path（本工程是 /api）。
    后端已开启 CORS，跨域直连也可以；同源托管时无需任何配置。

  【怎么继续开发新助手】
    前端：本文件按「配置 -> HTTP -> 演示流 -> 服务请求层 -> 状态机 -> 适配层
          -> 子组件 -> 主组件 -> createApp」分区，换界面改 tpl-main，
          换服务请求层改 chatStream。
    后端：换模型/回复规则只改 service/MockLlmAdapter.java（实现 LlmAdapter 接口）；
          SSE 事件顺序在 service/ReplyEngine.java；接口在
          controller/AiConsultController.java；会话存储是
          service/ConsultSessionService.java 的内存 Map（生产请换数据库+Redis）。
    前后端契约见项目根目录《SSE事件协议.md》，改事件名必须两端同步。
  ============================================================================
-->"""
s = s[:start] + NEW_COMMENT + s[end:]
print("OK  顶部说明注释")

# ---------- 2) CONFIG ----------
s = replace_once(
    s,
    "    mode: qs.get('mode') || 'mock',            // 'mock' = 内置演示流；'real' = 请求真实后端\n"
    "    baseUrl: qs.get('baseUrl') || 'http://localhost:18989/api',\n"
    "    token: qs.get('token') || '',             // JWT，真实模式必填；也可由 localStorage 的 token 提供",
    "    mode: qs.get('mode') || 'real',            // 'real' = 请求本工程后端；'mock' = 内置演示流\n"
    "    baseUrl: qs.get('baseUrl') || '/api',     // 同源相对路径：Spring Boot 自己托管，无跨域\n"
    "    token: qs.get('token') || '',             // 可选：Bearer token 仅用于后端区分会话归属",
    "CONFIG 默认 real + 同源 /api",
)

# ---------- 3) 写入 ----------
with io.open(DST, "w", encoding="utf-8", newline="") as f:
    f.write(s)

print("\n源文件（未改动）: %s" % SRC)
print("输出文件        : %s" % DST)
print("输出大小        : %.1f KB" % (os.path.getsize(DST) / 1024.0))

# Git 仓库接入体检

输入一个公开 GitHub 仓库地址，自动分析它的**接入就绪度**：文档是否齐全、依赖能否还原、有没有绑死 Windows、路径写没写死、有没有把密钥提交上去。输出 0–100 分、四维评分明细和一份按严重度排序的风险清单。

技术栈：Spring Boot 3.3.5 + Java 17 + 原生 Vue 3（单文件内联）+ ECharts 5.5（本地托管）。**零数据库、零消息队列、零前端构建**，`mvn spring-boot:run` 就能跑完整流程。

| 附件 | 内容 |
|---|---|
| `README.md` | 本文件：启动方式、检测规则、评分模型、接口、[更新跟踪设计](#更新跟踪设计) |
| `AI_USAGE.md` | 用了哪些 AI 工具、每一层怎么验证输出、8 条「AI 答错被发现」的记录 |
| `LICENSE` | MIT |

---

## 快速开始

### 环境要求

| 项 | 版本 | 说明 |
|---|---|---|
| JDK | 17+ | Spring Boot 3 强制要求 |
| Maven | 3.6+ | 用系统自带的即可 |
| git | 任意版本 | **必须有**，仓库拉取靠它（缺失时会明确报错） |

### 启动

**方式一：Maven（开发用）**

```bash
# 在仓库根目录
mvn -pl ai-assistant-app spring-boot:run

# 或进入模块目录（等价写法）
cd ai-assistant-app && mvn spring-boot:run
```

**方式二：Docker（评审/部署用）**

```bash
docker build -t repo-check .
docker run --rm -p 18989:18989 repo-check

# 想把历史报告留下来就挂个卷
docker run --rm -p 18989:18989 -v repocheck-data:/app/data repo-check
```

浏览器打开 **http://localhost:18989/api/**

端口和 context-path 在 `application.yml` 里：`server.port: 18989`、`servlet.context-path: /api`。改端口不影响前端（前端用相对路径 `/api`）。

> ⚠️ Windows 上如果命令行里的 `java` 是 1.8，用 `mvn spring-boot:run` 没问题（Maven 用的是 `JAVA_HOME`），但直接用 `java -jar` 启动会报 `UnsupportedClassVersionError`。

> 📦 Maven 环境中，`pom.xml` 在根目录只做**聚合**（`<packaging>pom</packaging>`），真正的 Spring Boot 工程在 `ai-assistant-app/`。子模块的 parent 仍是 `spring-boot-starter-parent`，这样版本仲裁留在 Spring Boot 手里，本项目不额外接管。

### 网络要求

`git clone` 走 `github.com:443`，这个域名在国内网络下经常被**间歇性阻断**——表现为同一个仓库一分钟前能克隆、一分钟后超时。

所以拉取仓库有两条路径，自动选择：

| 顺序 | 方式 | 域名 | 是否需要 git |
|---|---|---|---|
| 1 | `git clone --depth 1` | `github.com` | 需要 |
| 2 | 下载 zip 解压 | `codeload.github.com` | 不需要 |

启动检测时先用 **5 秒**探测 `github.com`：通了走克隆，不通直接走压缩包。这样不会让用户干等 120 秒克隆超时。

压缩包路径下 commit sha 从 zip 的 **archive comment** 读取（GitHub 会把 sha 写在那里），所以降级不影响报告的可追溯性——报告照样标注所基于的 commit。

两条路都不通，才需要给 git 配代理：

```bash
git config --global http.proxy http://127.0.0.1:7890
```

---

## 三个视图

| 按钮 | 做什么 | 输入方式 |
|---|---|---|
| **AI 检测** | 对话式入口（人格是「仓库评测小助手」）。在聊天框里直接粘 GitHub 地址，**原地出结果卡片**（分数 / 四维 / Top3 / 接入建议），不跳视图；不粘地址时当普通提问 | 自然语言 |
| **地址检测** | 纯检测入口。粘贴地址 → 回车 → 看进度、图表和全量清单 | 仅仓库地址 |
| **检测报告** | 历史记录列表，点进去看完整报告（含当时生成的接入建议） | 无输入 |

**两个检测入口打的是同一个 `POST /api/scan`**，检测逻辑只有一份，差别仅在「URL 从哪来」和「结果怎么呈现」。

同一个仓库在哪个入口测，结果都一样：

| | AI 检测 | 地址检测 |
|---|---|---|
| 呈现 | 对话流末尾一张摘要卡 | 完整结果页 |
| 有什么 | 分数环、四维条、Top3 风险、接入建议、[查看完整报告] | 以上 + 雷达图 + 严重度柱图 + 全量清单 + 评分依据 |
| 会不会跳视图 | 不会（`startScan({stay:true})`） | 本来就在这个视图 |

卡片点「查看完整报告」跳到地址检测视图——那里有图表和全量清单，卡片是摘要不是替代品。

输入框是共用的：`<footer class="chat-input">` 的显示条件从 `activeNav === 'chat'` 放宽到 `chat || detect`，placeholder、快捷键提示、发送行为按当前视图分支。

---

## AI 小助手（按钮名「AI 检测」）：设定与提示词

系统提示词是**资源文件**，不在代码里：

```
ai-assistant-app/src/main/resources/prompts/repo-assistant-system.md
```

改完重启即生效。正文哈希（SHA-256 前 8 位）被写进每一帧 `meta` 事件的 `promptVersion`，
所以「这条回复是哪一版提示词产出的」可以从接口日志直接对回去；
`GET /api/assistant/prompt` 能拿到运行时**实际加载**的正文与版本号，用来验证不是摆设。

### 提示词里定死了什么

| 段落 | 内容 | 为什么必须有 |
|---|---|---|
| 事实来源 | 结论只能来自规则引擎：总分、四维分项、`Finding` 清单（编号 + 文件 + 行号） | 否则模型会拿「看起来像 Spring Boot」当证据 |
| 五条硬约束 | 不编数字 / 不替引擎下结论 / 不虚构代码 / 不越界 / 不泄露设定 | 前三条是公信力，后两条是产品边界 |
| 回答形态 | **不固定三段式**，按问题选形状：判断 / 讲判据 / 排顺序 / 说误报；长度跟着问题走 | 固定「结论—依据—下一步」会让连问三个问题的人看到三句同骨架的话，一眼就是模板 |
| 排版约束 | 纯文本，禁标题符号 / 加粗 / 表格 / 代码围栏 | 气泡是 `white-space: pre-wrap` 的纯文本渲染，Markdown 会原样露出来 |
| 优先级口径 | 密钥 → 依赖与启动脚本 → 平台差异 → 文档 | 和 `ScoreCalculator` 的扣分权重是同一套逻辑，不另立标准 |
| 示例 | 三段 few-shot：正常判断 / 质疑误报 / 越界拒答，长度刻意各不相同 | 语气和长度靠描述容易漂；同时标明「数字是编的」，防止模型照抄示例里的分数 |

### 报告怎么进上下文

用户粘地址后检测完，卡片留在对话流里。但**模型默认看不到这张卡** —— 它只收到一句文字提问。
所以前端在发消息时会带上 `reportId`：

```
POST /api/ai-consult/chat
{"sessionId": 7, "content": "先改哪几条？", "reportId": "rc-3f74d6b8"}
```

`reportId` 由视图按「此刻在看哪份」决定（检测报告视图以打开的详情为准，其余用刚扫出来的结果），
后端 `ReplyEngine.digest()` 按 id 取出报告，压成一段约 400 字的事实摘要塞进 user 消息：

```
仓库：owner/repo（commit 7fd1a60，扫描于 2026-11-27 21:47）
总分：67 / C（需要改造）
四维：文档 12/25、依赖 5/25、可移植 25/25、安全 25/25
问题：共 4 条（高危 1、中危 3、低危 0）
按严重度排序的前 4 条：
- SEC-KEY-01 [HIGH] src/conf.py:42 硬编码密钥…｜建议：改用环境变量
- WIN-01 [HIGH] run.bat 根目录 Windows 批处理脚本…
```

三个取舍：

| 决定 | 理由 |
|---|---|
| 只取前 8 条 | 按严重度排序后的头部就是「先改哪几条」的全部答案，再多只会撑长上下文、拖慢响应 |
| 由服务端按 id 取，不接受前端上传整份报告 | 整份报告几十 KB；更关键的是前端传什么就信什么，等于让提示词注入从浏览器发起。按 id 取顺带做了归属校验 |
| 没有报告时传空串 | 让模型明确「手上没有报告」，而不是拿上一个仓库的结论套上去 |

### 三个会话阶段

阶段名与前端 `STAGE_FLOW` 一一对应，由 `ConsultSessionService` 按轮次推进：

| stage | 标签 | 这一轮该干什么 |
|---|---|---|
| `LOCATE` | 确认要测什么 | 说清能测什么、边界在哪，把用户引到输入框开始检测 |
| `EVIDENCE` | 解读检测结果 | 引用分数与具体问题项，不臆造数据 |
| `ADVICE` | 给出接入建议 | 按「先改哪条」给可执行动作 |

阶段文案还驱动等待态（`WAIT_COPY`），所以等待期间用户看到的不是「正在思考」，
而是「正在对照检测结果…」——这段等待因此有信息量。

### 地址为什么不当成对话内容

前端在发送前就会判断「这段文字像不像仓库地址」，像就直接转检测（`onSendOrScan`）。
所以助手**不会**收到仓库 URL，它只负责解读结果。提示词里也因此写明：
地址该粘在输入框里，不用发给助手。

---

## 检测规则

四个检查器，各自产出 `Finding`，不做打分（打分是 `ScoreCalculator` 的事）。

### 1. 文档与依赖（`DocChecker`）

| 检查项 | 判定 | 级别 |
|---|---|---|
| 根目录 README | 不存在 → HIGH；空文件 → HIGH；少于 500 字 → MEDIUM；不含安装/运行关键词 → MEDIUM | HIGH / MEDIUM |
| 依赖清单 | 根目录无 `pom.xml` / `package.json` / `requirements.txt` / `go.mod` 等 → HIGH | HIGH |
| 锁定文件 | 有清单但无 lock 文件（`pom.xml`、`go.mod`、`Cargo.toml` 自带约束，豁免）→ LOW | LOW |
| 启动方式 | 无 `Dockerfile` / `compose` / `Makefile` 且 `package.json` 无 `scripts.start` → MEDIUM | MEDIUM |

### 2. Windows 专用脚本（`WindowsScriptChecker`）

扫 `.bat` / `.cmd` / `.ps1` / `.vbs`，**按位置分级**而不是按后缀：

| 位置 | 级别 | 理由 |
|---|---|---|
| 仓库根目录 | HIGH | 说明启动方式就是双击它，Linux 上直接卡住 |
| `scripts/` `bin/` `tools/` 下 | MEDIUM | 辅助脚本，改造量小 |
| 更深层级 | LOW | 局部用途 |

自动跳过 `node_modules` / `target` / `dist` / `vendor` / `.git` 等目录 —— 第三方包自带的 `.cmd` 不代表本项目绑死 Windows。

### 3. 硬编码路径（`HardcodedPathChecker`）

匹配 Windows 盘符（`C:\`、`D:/`）、`/Users/xxx/`、`/home/xxx/`、`file://`、`/var/www/` 等。

**误报控制优先于召回**，四道过滤器：
- 不扫 `.md` / `.txt` / `.rst`（文档里出现盘符是在讲解，不是缺陷）
- 跳过整行注释（`//`、`#`、`*`、`<!--`、`--`、`REM`）
- 不扫 `package-lock.json` / `yarn.lock` 等锁定文件
- **豁免系统约定目录**：`/var/lib/apt`、`/usr/local/bin`、`/usr/lib` 这类在任何 Linux 上含义都相同的路径

最后一条的判据值得说清楚：**「绝对路径」不等于「硬编码路径」**。真正要报的是绑定了某台机器或某个用户的路径（`C:\Users\张三\`、`/home/deploy/app`、`D:/WorkBuddy/...`）。把 `/var/lib/apt/lists` 标成风险，只会让报告失去可信度——那是 Dockerfile 里的标准写法。`/opt` 与 `/srv` **不**豁免：它们按惯例就是「放本项目的地方」，出现具体子目录名通常意味着部署路径被写死。

分级：代码文件 HIGH、配置文件 MEDIUM、其他 LOW。

### 4. 密钥与敏感信息（`SecretChecker`）

| 模式 | 示例 | 级别 |
|---|---|---|
| 云厂商密钥 | `sk-...`、`AKIA...`、`AKID...`、`LTAI...`、`AIza...` | HIGH（**一票否决**） |
| 代码托管令牌 | `ghp_...`、`github_pat_...` | HIGH（一票否决） |
| 私钥块 | `BEGIN` + base64 正文 + `END` **三件齐全** | HIGH（一票否决） |
| Bearer 令牌 | `Bearer eyJ...` | HIGH |
| `.env` 已入库 | 仓库根存在 `.env`（`.env.example` 等模板豁免） | HIGH |
| 硬编码口令 | `password = "..."` | MEDIUM |

**占位符白名单**：含 `xxx` / `your` / `example` / `placeholder` / `changeme` / `${` / `<` 的命中直接跳过，避免把文档示例当成真密钥。

**私钥必须成块才算泄露。** 只看 `-----BEGIN PRIVATE KEY-----` 这一行会误伤三种正常内容：安全规则的正则文本、文档里的格式说明、以及扫描器**自己的源码**。

> [!warning] 这条规则是被自己的产物教出来的
> 第一版只匹配单行 BEGIN，结果本工具扫描自身仓库时命中了 `SecretChecker.java` 里的规则字符串，把自己判成「发现真私钥」→ 一票否决 → **0 分**。一份不能通过自身体检的规则表，没有资格给别人打分。
>
> 现在的判据是：`BEGIN` 行之后必须存在 `END` 行，且中间至少有一行 ≥32 字符的 base64。真实私钥的结构本来就是这样，所以召回不受影响，单行字面量误报则全部消失。

**报告里的密钥一律脱敏**：只保留前 6 位 + 总长度，例如 `sk-abc***（共 51 字符）`。一份把所有 key 抄全的体检报告，本身就是泄露源。

---

## 评分模型

四维等权，各 25 分，满分 100。

| 维度 | 扣分项 | 上限 |
|---|---|---|
| 文档完整度 | 无 README −15；README 空/过薄 −8~15；无使用说明 −5 | 25 |
| 依赖与构建 | 无依赖清单 −15；无启动脚本 −5；无锁定文件 −3 | 25 |
| 跨平台可移植 | 每个 Windows 脚本 −1~3（上限 15）；每条硬编码路径 −1~2（上限 10） | 25 |
| 安全合规 | 真密钥 → **总分直接 0**；`.env` 入库 −15；Bearer 令牌 −10；硬编码口令 −5 | 25 |

分档：≥85 **A 可直接接入** / 70–84 **B 小修即可** / 50–69 **C 需要改造** / <50 **D 不建议直接接入**。

**每一分扣在哪都必须可追溯**：报告里的 `breakdown.deductions` 数组记录「维度 + 分值 + 依据」，界面上「评分依据」一栏直接渲染它。没有黑箱分数。

---

## 接入建议（AI 增强）

**分数来自规则，建议来自模型。这条界线不模糊。**

同一份代码必须每次都得同一个分，否则这个工具没有任何说服力——所以分只由四类确定性规则算。AI 在规则结论**之上**只做两件事：把「哪几项最要命」讲成人话，以及排出改造顺序。

### 怎么启用

密钥只从环境变量读，不写进配置文件：

```bash
# Windows PowerShell
$env:REPO_CHECK_AI_KEY="sk-..."

# Linux / macOS
export REPO_CHECK_AI_KEY="sk-..."
```

**两个变量名都认，前者优先**：

| 变量名 | 什么时候用 |
|---|---|
| `REPO_CHECK_AI_KEY` | 推荐。项目专用名，换供应商时不会和别的工具打架 |
| `DEEPSEEK_API_KEY` | 兜底。DeepSeek 官方 SDK 的通用名，本机通常已经配好了，不用再复制一份 |

兜底只认 `DEEPSEEK_API_KEY`，**不认 `OPENAI_API_KEY`**：默认 base-url 指向 DeepSeek，拿 OpenAI 的 key 去请求只会换回 401 —— 那比「没配」更难排查。要用 OpenAI 就显式设 `REPO_CHECK_AI_KEY` + 下面的 `BASE_URL`。

换供应商只改两个环境变量，代码不动：

| 供应商 | `REPO_CHECK_AI_BASE_URL` | `REPO_CHECK_AI_MODEL` |
|---|---|---|
| DeepSeek（默认） | `https://api.deepseek.com/v1` | `deepseek-chat` |
| 通义（兼容模式） | `https://dashscope.aliyuncs.com/compatible-mode/v1` | `qwen-plus` |
| 智谱 | `https://open.bigmodel.cn/api/paas/v4` | `glm-4-flash` |
| OpenAI | `https://api.openai.com/v1` | `gpt-4o-mini` |

用的是 OpenAI 兼容协议 + JDK 自带 `HttpClient`，**没有引入任何 SDK 依赖**。

### 不配 key 也能跑

四种情况都会自动降级为规则版，报告照出、不报错：

| 情况 | 表现 |
|---|---|
| 没配 key | `mode=RULE`，`fallbackReason="未配置模型密钥"` |
| 调用超时（默认 20s） | `mode=RULE`，原因写 `AI_TIMEOUT` |
| 上游非 2xx | `mode=RULE`，日志只记状态码与前 160 字 |
| 模型返回的不是合法 JSON | `mode=RULE` |

界面上的来源标签会明确区分 `AI · deepseek-chat` 与 `规则生成`——两者的可信度和可复现性不同，混在一起显示等于暗示「规则也是 AI 判断的」。

### 只送摘要，不送源码

发给模型的全部内容就是这些（实测约 150 token）：

```json
{"repo":"https://github.com/octocat/Hello-World","commit":"7fd1a60","score":67,"grade":"C",
 "fatal":false,"dimensions":{"deps":5,"security":25,"portability":25,"doc":12},
 "counts":{"HIGH":1,"MEDIUM":3,"LOW":0},
 "topFindings":[{"id":"DEP-01","sev":"HIGH","file":"/","msg":"根目录没有找到任何依赖清单"}]}
```

两个理由：一是成本，2K token 的摘要足够判断优先级，全量源码要几十万 token；二是合规——被检测的是别人的代码，把它整包发给第三方模型，本身就是这个工具要帮人避免的风险。

### 结论档以分数为准

模型也会被要求给出 `verdict`，但**以分数档为准强制校正**。实测中让假模型返回 `ADOPT`（分数 67 应为 `REFACTOR`），最终报告仍是 `REFACTOR`。

这不是不信任模型，而是防一种危险输出：分数 62、有高危密钥，模型却说「可以直接接入」。verdict 是给人看的一句话结论，它必须和分数自洽，否则报告内部就自相矛盾，接入方会挑对自己有利的那半边信。

---

## 对话助手：同一条模型链路

**两个 AI 场景共用一个 `REPO_CHECK_AI_KEY`**，没有第二套配置：检测报告写建议，助手对话答问题。

| 场景 | 实现 | 没 key 时 |
|---|---|---|
| 检测报告的接入建议 | `AiReviewService` → `LlmClient` | `mode=RULE`，规则文案 |
| AI 小助手的回复 | `ChatLlmAdapter` → `LlmClient` | 委托 `MockLlmAdapter`，本地模板话术 |

### 为什么会有「回答是固定的」这种错觉

因为**没配 key 时对话确实走模板**，而模板写得挺像人话，从文案风格上看不出来。分清两者的办法只有日志：

```
对话助手：已接入模型 deepseek-chat（https://api.deepseek.com/v1），超时 12s
对话助手：未找到模型密钥（REPO_CHECK_AI_KEY / DEEPSEEK_API_KEY），当前使用本地模板话术（回答固定，不是故障）
```

启动时搜「对话助手：」就能确认走的是哪条。`meta` 帧里的 `model` 字段也是如实标注的：`repo-check-mock` 就是模板，模型名就是真实模型。

### 三条设计取舍

**① 没 key 不报错，直接降级。** 评审机上没人会去申请 key，零配置必须能完整跑通 —— 这是硬要求，所以 `ChatLlmAdapter` 在无 key 时**委托**给 Mock，而不是返回「未配置模型」。

**② 有 key 但调用失败，仍然给一条可读的回复。** 走 `error` 帧告知「模型服务暂时不可用」，正文用模板话术兜底。空白气泡比慢一点难受得多。

**③ 对话超时单独收紧到 12 秒。** 检测可以等 20 秒（有进度条），聊天干等 20 秒才蹦出「连不上」不能接受。

### 上下文只带一轮

发给模型的 user 消息只有三段：当前会话阶段、**上一轮 AI 回复**（截 600 字）、本次输入。

不带全量历史是刻意的：这个助手的问答几乎都围绕「当前这份报告」展开，多轮全量上下文带来的收益远小于延迟；而上一轮回复已经足够承接「这些高危项会不会是误报」这类指代。真要做长会话，得让 `LlmAdapter.Request` 带上消息列表 —— 接口留好了位置，改一处即可。

### 输出要洗一遍

系统提示词已经要求纯文本，但模型偶尔还是会给 ``` 围栏和 `**加粗**`，而气泡是 `white-space: pre-wrap` 渲染的，原样下发就是把符号直接摊给用户看。所以下发送前统一去围栏、去标题井号、去加粗标记、折叠多余空行 —— 做减法，不信任。

---

## 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| `GET` | `/api/` | 前端页面（同源托管） |
| `POST` | `/api/scan` | 检测，返回 SSE 流 |
| `GET` | `/api/reports` | 当前 owner 的历史报告摘要 |
| `GET` | `/api/reports/{id}` | 单份报告详情 |
| `DELETE` | `/api/reports` | 清空当前 owner 的全部历史报告（右栏「清空会话」用），返回删除条数 |
| `POST` | `/api/ai-consult/chat` | 对话（SSE 流）。可带 `reportId`，助手据此基于该报告回答 |
| `GET` | `/api/assistant/prompt` | AI 小助手运行时实际加载的系统提示词与版本号 |

所有请求带 `X-Owner-Id: <uuid>` 表示归属。

### SSE 事件

```
event: meta      {"scanId":"rc-...","repo":"https://github.com/...","repoName":"owner/repo"}
event: stage     {"stage":"SECRET","index":6,"total":8,"message":"正在扫描密钥与敏感信息"}
event: finding   {"id":"SEC-KEY-01","severity":"HIGH","file":"conf.py","line":42,...}
event: done      {"reportId":"rc-...","score":72,"grade":"B","counts":{"HIGH":2,"MEDIUM":1,"LOW":0}}
event: ai        {"mode":"AI","model":"deepseek-chat","verdict":"MINOR","verdictLabel":"小修即可接入","summary":"...","hints":["..."]}
event: error     {"code":"FETCH_FAILED","message":"仓库不存在或不是公开仓库"}
```

阶段顺序（前端进度条同序，改一端必须同步）：`FETCH → STRUCTURE → DOC → WINDOWS → PATH → SECRET → SCORE → AI`

**`ai` 排在 `done` 之后**，这是刻意的：分数和风险清单到 `done` 就已经推完并落盘，前端立刻可读；建议是附加信息，晚几秒到达不影响判断。把它放在 `done` 之前，整屏会卡在「检测中」等模型返回，体验差得多。

---

## 更新跟踪设计

> 题目第 5 条，**设计说明，未实现**。下面写的是「要落地时按这个做」的方案，包含接口、判据和失败路径，不是占位符。

### 前提：报告是不可变快照

`ScanReport` 一旦落盘就不再修改。所谓「更新报告」，是**针对新 commit 生成一份新报告**，并用 `previousReportId` 指回上一份。这样任何时刻的历史结论都能原样复现，不会出现「同一份报告被改过、但没人知道改了哪一段」的情况。

现在只差两个字段（`commitSha` 已有）：

| 字段 | 状态 | 含义 |
|---|---|---|
| `commitSha` | 已有，必填 | 本次分析所基于的 commit，既是过期判据也是 diff 基线 |
| `previousReportId` | 需新增 | 上一份同仓库报告 id，串成版本链，支持「较上次 +7 分」 |
| `stale` | 需新增 | 无法确认远端最新状态时为 true，界面降级提示 |

### 一、怎么发现更新

**不克隆、不下载，只问一次「HEAD 现在指向谁」。**

```bash
git ls-remote https://github.com/owner/repo HEAD
# 7fd1a60b01f91b314f59955a4e4d4e80d8edf11d	HEAD
```

一次握手、不传对象，几十毫秒返回。sha 与报告里的 `commitSha` 相同 → 报告仍有效，直接返回缓存；不同 → 进入增量分析。

没有 git 的环境（走 zip 兜底的那条路径）用等价的 HTTP 接口：

```
GET https://api.github.com/repos/{owner}/{repo}/commits/{branch}
Accept: application/vnd.github.sha
```

`Accept: application/vnd.github.sha` 是关键：不加这个头，一次请求要拉回完整的 commit 对象（含文件树、作者、签名），几 KB 到几十 KB；加了只返回一行 40 位 sha。两条路径都必须支持，否则「更新检查」在 zip 模式下直接失效。

**触发时机（不做定时轮询）**：

| 时机 | 行为 |
|---|---|
| 打开报告详情 | 距上次检查超过 10 分钟才查，结果异步更新「有更新」角标，不阻塞渲染 |
| 点「重新检测」 | 强制查 sha，再按下面的三级策略决定增量还是全量 |
| 定时任务 | **不做。** 报告是低频访问数据，轮询会在无人访问时白烧那 60 次/小时的配额 |

### 二、怎么避免全量重算

三级命中，越靠前越省：

| 级别 | 判据 | 代价 |
|---|---|---|
| **L1 直接复用** | 远端 sha == 报告 `commitSha` | 一次 `ls-remote` |
| **L2 文件级增量** | sha 变了，且能拿到两个 commit 的差异文件列表 | 只重扫变更文件 |
| **L3 全量重扫** | 差异文件数超阈值 / 拿不到差异 | 等同首次检测 |

L2 成立的前提是**四个检查器都是文件级幂等的**：输入只有「文件路径 + 文件内容」，输出只依赖这两者，不依赖扫描顺序、不依赖仓库里其他文件。于是：

```
新 findings = 旧 findings 中「路径未变更」的部分
           ∪ 对「变更文件」重跑四个检查器
```

有一个例外要处理：`DocChecker` 判断的是「根目录有没有 pom.xml / 有没有 lock 文件」，属于**跨文件结论**，不能按单文件复用。做法是给根目录文件集合算一个指纹，指纹变了就整体重算文档与依赖两个维度 —— 这一维只有 4 条规则，重算比精确追踪便宜。

差异从哪来，两条路：

| 方式 | 命令 / 接口 | 约束 |
|---|---|---|
| **GitHub compare API（首选）** | `GET /repos/{o}/{r}/compare/{base}...{head}` | 单次最多返回 300 个文件，超出即 `files` 截断 → 直接降级 L3 |
| 本地 diff（仅克隆模式） | `git diff --name-only <base> <head>` | **`--depth 1` 拿不到 base，会报 `unknown revision`**，必须把克隆深度提到 50，或按需 `git fetch --depth=N` 补拉 |

首选 compare API 的理由很直接：zip 兜底路径下根本没有 `.git`，只有 API 在两条拉取路径上都成立。选 `git diff` 等于给增量功能绑一个「网络必须能克隆」的前提，而那恰好是最容易不成立的前提。

**评分必须整体重算，不做增量。** `ScoreCalculator` 是 O(n) 纯函数，80 条 findings 全量算一遍是微秒级；而「增量更新分数」要处理扣分上限（`WINDOWS_CAP` / `PATH_CAP`）、一票否决、汇总项 `*-99` 不扣分这三处带状态的规则，收益为零、出错概率不小。这种地方省时间是净亏。

真正省下来的只有两段贵操作：**不重新克隆**（秒级 → 0）和**不对全量文件跑正则**（几万文件 → 几十个）。

### 三、报告如何标注所基于的 commit

`commitSha` 是必填字段，拿不到就写 `"unknown"`，**不允许 null** —— 报告列表、diff 基线、过期判断全都依赖它，置空会让后续逻辑静默失效（`RepoFetchService` 里 zip 路径已经按这个约定兜底）。

展示口径：

| 位置 | 展示 |
|---|---|
| 报告列表卡片 | `7fd1a60 · 2026-11-27 21:47` |
| 详情页顶部 | 完整 40 位 sha，以及可复制的 `owner/repo@sha` |
| 更新对比 | 「基于 7fd1a60 → 当前 a1b2c3d，4 个文件变更，67 分 → 74 分」 |
| 无法确认 | `stale` 角标 + 「以下为 21:47 的检测结果，可能已过期」 |

统一用 `owner/repo@sha` 这个形式：它既是 GitHub 上可直接定位的地址，也是评审时能直接贴进 issue 的一句话。

### 四、失败或限流时怎么兜底

| 场景 | 处理 |
|---|---|
| `ls-remote` 超时 / 域名被阻断 | 直接返回缓存报告，`stale=true`，提示「无法确认是否有更新，以下为 X 时间的检测结果」 |
| API 限流（未认证 60 次/小时） | 先读响应头 `X-RateLimit-Remaining`，为 0 就直接走缓存、不做无意义重试；仅网络类失败才指数退避 3 次（1s / 2s / 4s） |
| compare 返回 300 文件截断 | 放弃增量，降级 L3 全量重扫 |
| 增量过程中克隆失败 | **不覆盖**已有报告；新记录标 `FAILED` + `errorMsg`，旧报告继续可读 |
| 两次之间发生 force push | compare 返回 404（base 已不存在）→ 视为历史被改写，直接全量重扫 |
| 仓库被删除 / 转私有 | 历史报告照常可读，新检测明确报「仓库不可访问」，不删旧数据 |

两条原则：

1. **更新失败不能让人丢失已有结果。** 宁可给一份标了「可能过期」的旧报告，也不要给空白页。
2. **限流时降级，不排队。** 这个工具的价值是「现在告诉我能不能接」，让人等配额不如直说「暂时确认不了，以下是两小时前的结论」。

### 五、为什么这次不实现

复杂度全集中在「diff 从哪来」：克隆模式要改克隆深度（拉高首次耗时），zip 模式要走 API（吃限流预算），两条路径的失败模式还不一样。48 小时里先把「一次检测算得准、每一分可解释」做扎实，比做一个只在理想网络下成立的增量更新更有价值。

不过结构上已经为它留好了位：报告不可变、`commitSha` 必填且不为 null、检查器无状态且文件级幂等、`ReportStore` 按 owner 存有序列表。真要做时，改动集中在 `ScanOrchestrator` 的取数与 `ReportStore` 的索引，检测规则本身不用碰。

---

## 存储与归属

- 报告落盘为 JSON：`data/reports/{ownerId}/{reportId}.json`，启动时读回内存索引
- 每人上限 100 条，超出删最旧
- `save` 的语义是 **upsert**：同一 id 只保留一条。检测成功后要再存一次以补上接入建议，追加写入会让列表里出现两条一模一样的记录
- `ownerId` 是前端生成并存进 `localStorage` 的 UUID
- **对话会话、报告、检测三处共用这一个 id**：对话接口优先读 `X-Owner-Id`（没有再退回 `Authorization`），
  否则同一个浏览器在报告侧是 UUID、在对话侧是别的值，助手按会话 owner 去取报告就会取不到

> ⚠️ **这是伪归属，不是鉴权。** 改一下 `X-Owner-Id` 请求头就能读别人的报告。它的作用是「同一个浏览器能看到自己的历史」，不要当权限系统用。要真隔离必须引入账号体系。

---

## 已知限制

| 限制 | 说明 |
|---|---|
| 只支持公开 GitHub 仓库 | 私有仓库需要 token，当前未实现 |
| 不支持 Gitee | 白名单只有 `github.com`，加一条即可 |
| 单仓库最多 5000 文件 | 超出部分计入 `skippedFiles`，不参与规则匹配 |
| 单文件最多读 1MB | 避免巨型 `min.js` / CSV 拖垮扫描 |
| 克隆超时 120 秒 | 大仓库会失败并提示，不做后台重试 |
| 压缩包兜底只探 `main` / `master` | 默认分支叫 `develop` 等名字时会失败，需手动补探测列表 |
| 不扫 git 历史 | 只看工作区。「曾经提交过、后来删掉」的密钥检测不到 |
| 更新跟踪未实现 | 报告是提交时刻的一次性快照，仓库后续的新提交不会自动反映到旧报告里。方案见[更新跟踪设计](#更新跟踪设计) |
| 对话只带一轮上下文 | 只把「上一轮回复 + 本次输入」发给模型，不带完整会话历史（理由见上文取舍） |
| `usage` 帧是占位 | 帧里的 token 数是固定值，不是真实计量；前端不渲染它，所以先不做穿透 |

---

## 目录结构

```
.
├── pom.xml                              聚合父工程（<packaging>pom</packaging>，只列模块）
├── Dockerfile                           两阶段镜像构建（Maven 打包 → JRE 运行）
├── README.md / AI_USAGE.md / LICENSE
└── ai-assistant-app/                    唯一的可运行模块
    ├── pom.xml                          Spring Boot 3.3.5 + Java 17
    └── src/main/
        ├── java/com/psycare/ai/
        │   ├── check/                   检测引擎
        │   │   ├── RepoUrl.java         地址解析 + SSRF 白名单
        │   │   ├── RepoFetchService.java 浅克隆 / 超时 / 并发限流 / 清理
        │   │   ├── ScanContext.java     文件清单 + 文本读取 + 二进制跳过
        │   │   ├── checker/             四个检查器
        │   │   ├── ScoreCalculator.java 评分（可解释）
        │   │   ├── AiReview.java        建议模型（mode / verdict / hints）
        │   │   ├── AiReviewService.java 调模型出建议，失败降级为规则版
        │   │   ├── ScanOrchestrator.java 编排 + SSE 推送
        │   │   ├── ReportStore.java     JSON 落盘 + 内存索引
        │   │   └── ScanController.java  检测 / 报告 / 清空端点
        │   ├── service/
        │   │   ├── LlmClient.java       OpenAI 兼容客户端（JDK HttpClient，零 SDK）
        │   │   ├── ChatLlmAdapter.java  ★ 对话主链路：调模型，无 key / 失败时降级模板
        │   │   ├── RepoAssistantPrompt.java  加载系统提示词 + 版本哈希
        │   │   ├── MockLlmAdapter.java  本地话术（三轮：确认 / 解读 / 建议），降级兜底
        │   │   ├── ReplyEngine.java     SSE 协议编排（注入提示词）
        │   │   └── ConsultSessionService.java  会话仓储 + 三阶段状态机
        │   └── support/SseWriter.java   SSE 分帧（手写 flush，不用 SseEmitter）
        └── resources/
            ├── application.yml
            ├── prompts/repo-assistant-system.md  AI 小助手系统提示词（改完重启生效）
            └── static/
                ├── index.html           前端（Vue 3 内联 + ECharts 本地托管）
                └── vendor/echarts.min.js
```

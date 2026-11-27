# Git 仓库接入体检

输入一个公开 GitHub 仓库地址，自动分析它的**接入就绪度**：文档是否齐全、依赖能否还原、有没有绑死 Windows、路径写没写死、有没有把密钥提交上去。输出 0–100 分、四维评分明细和一份按严重度排序的风险清单。

技术栈：Spring Boot 3.3.5 + Java 17 + 原生 Vue 3（单文件内联）+ ECharts 5.5（本地托管）。**零数据库、零消息队列、零前端构建**，`mvn spring-boot:run` 就能跑完整流程。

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
| **AI 小助手** | 对话式入口。在聊天框里直接粘 GitHub 地址，**原地出结果卡片**（分数 / 四维 / Top3 / 接入建议），不跳视图；否则当普通提问 | 自然语言 |
| **地址检测** | 纯检测入口。粘贴地址 → 回车 → 看进度、图表和全量清单 | 仅仓库地址 |
| **检测报告** | 历史记录列表，点进去看完整报告（含当时生成的接入建议） | 无输入 |

**两个检测入口打的是同一个 `POST /api/scan`**，检测逻辑只有一份，差别仅在「URL 从哪来」和「结果怎么呈现」。

同一个仓库在哪个入口测，结果都一样：

| | AI 小助手 | 地址检测 |
|---|---|---|
| 呈现 | 对话流末尾一张摘要卡 | 完整结果页 |
| 有什么 | 分数环、四维条、Top3 风险、接入建议、[查看完整报告] | 以上 + 雷达图 + 严重度柱图 + 全量清单 + 评分依据 |
| 会不会跳视图 | 不会（`startScan({stay:true})`） | 本来就在这个视图 |

卡片点「查看完整报告」跳到地址检测视图——那里有图表和全量清单，卡片是摘要不是替代品。

输入框是共用的：`<footer class="chat-input">` 的显示条件从 `activeNav === 'chat'` 放宽到 `chat || detect`，placeholder、快捷键提示、发送行为按当前视图分支。

---

## AI 小助手：设定与提示词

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
| 回答结构 | 结论先行 → 依据（≤3 条）→ 下一步 | 开发者要的是一句判断和一条动作，不是议论文 |
| 排版约束 | 纯文本，禁标题符号 / 加粗 / 表格 / 代码围栏 | 气泡是 `white-space: pre-wrap` 的纯文本渲染，Markdown 会原样露出来 |
| 优先级口径 | 密钥 → 依赖与启动脚本 → 平台差异 → 文档 | 和 `ScoreCalculator` 的扣分权重是同一套逻辑，不另立标准 |
| 示例 | 两轮 few-shot：正常解读 + 越界拒答 | 语气与拒答口径靠描述容易漂，靠例子稳定 |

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

## 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| `GET` | `/api/` | 前端页面（同源托管） |
| `POST` | `/api/scan` | 检测，返回 SSE 流 |
| `GET` | `/api/reports` | 当前 owner 的历史报告摘要 |
| `GET` | `/api/reports/{id}` | 单份报告详情 |
| `DELETE` | `/api/reports` | 清空当前 owner 的全部历史报告（右栏「清空会话」用），返回删除条数 |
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

题目第 5 条，**设计说明，未实现**。

### 怎么发现更新

不重新克隆。用 `git ls-remote <url> HEAD` 取远端最新 commit sha，与报告里记录的 `commitSha` 比对：

```bash
git ls-remote https://github.com/owner/repo HEAD
# 输出: 7fd1a60b01f91b314f59955a4e4d4e80d8edf11d    HEAD
```

这条命令只走一次轻量握手，不下载对象，几十毫秒返回，成本可以忽略。sha 相同 → 报告仍有效，直接返回缓存；不同 → 进入增量分析。

### 怎么避免全量重算

关键前提：**四个检查器都是文件级幂等的** —— 同样的文件内容，产出的 `Finding` 集合必然相同。所以：

1. 拿两个 commit 之间的变更文件列表：
   ```bash
   git diff --name-only <oldSha> <newSha>
   ```
2. 只对变更文件重跑检查器，未变更文件的 findings 从旧报告里**按路径直接复用**
3. 合并后重算评分 —— 评分是 O(n) 的纯函数，重算 80 条 findings 和重算 8 条没有区别

省掉的是最贵的两段：克隆新仓库、对全量文件做正则扫描。

> ⚠️ **浅克隆拿不到两个 commit 就没法 diff**。`--depth 1` 只保留最新提交，`git diff` 会报 `unknown revision`。两个解法：克隆深度提到 50（够覆盖日常提交），或改用 GitHub compare API（`/repos/{owner}/{repo}/compare/{base}...{head}`）。这是实现时必须先决定的，不能等出错才发现。

### 报告如何标注所基于的 commit

`ScanReport.commitSha` 是必填字段，拿不到就写 `unknown`，**不允许 null** —— 前端列表、`git diff`、更新判断全都依赖它，置空会让后续逻辑静默失效。

界面上每条报告卡片、每个详情页都展示 commit 短 sha 和扫描时间，用户任何时候都知道「这份结论对应哪一版代码」。

### 失败或限流时怎么兜底

| 场景 | 处理 |
|---|---|
| `ls-remote` 超时 / 网络不可达 | 直接返回缓存报告，标 `stale: true`，界面提示「无法确认是否有更新，以下为 X 时间的检测结果」 |
| GitHub API 限流（未认证 60 次/小时） | 指数退避重试 3 次（1s / 2s / 4s），仍失败则同上走缓存 |
| 克隆超时或失败 | 返回上次成功报告 + 失败原因，不覆盖已有报告 |
| 两次扫描之间仓库被删除/转私有 | 保留历史报告可读，新扫描明确报「仓库不可访问」 |

核心原则：**更新失败不能让人丢失已有的检测结果**。宁可展示一份标注了「可能过期」的旧报告，也不要给一个空白页。

---

## 存储与归属

- 报告落盘为 JSON：`data/reports/{ownerId}/{reportId}.json`，启动时读回内存索引
- 每人上限 100 条，超出删最旧
- `ownerId` 是前端生成并存进 `localStorage` 的 UUID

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
        │   │   ├── RepoAssistantPrompt.java  加载系统提示词 + 版本哈希
        │   │   ├── MockLlmAdapter.java  助手话术（三轮：确认 / 解读 / 建议）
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

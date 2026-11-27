# AI 使用说明

记录这个项目里 AI 参与的部分、怎么验证它的输出、以及它出错被发现的实例。

---

## 一、用了哪些工具

| 工具 | 用途 |
|---|---|
| WorkBuddy（AI Coding Agent） | 主力。方案设计、后端引擎编码、前端视图改造、文档初稿 |
| 本地 Chrome（截图核对） | 三个视图的真实渲染。AI 说「已适配」不算数，点开看到才算 |
| Maven / curl / git | 编译、SSE 逐帧校验、工作区还原 —— 确定性工具，用来裁断 AI 的输出是否成立 |

**AI 没有参与的部分**：技术选型判断（为什么不用数据库、为什么手写 SSE、为什么用规则引擎而不是 LLM 主检测）、检测规则的阈值取舍、误报控制策略。这些是人工决策，AI 只负责实现。

---

## 二、怎么验证 AI 的输出

不信任"已完成"这类自述，每一层都用可执行的手段验。

### 1. 编译层

```bash
mvn -o compile
```

最低门槛。AI 生成的 Java 代码经常有类型推断问题（比如 `Map.of` 参数超过 10 个会编译失败）。

### 2. 模板层

前端是单文件 HTML，Vue 模板写错不会在编译期暴露。用官方编译器单独校验：

```javascript
const { compile } = require('@vue/compiler-dom')
compile(templateSource, { onError: e => { throw e } })
```

这一步抓出了「`v-else-if` 与 `v-if` 不连续」这类只有运行时才报错的问题。

### 3. 接口层

对真实仓库跑端到端，检查每一帧 SSE：

```bash
curl -s -N -X POST http://localhost:18989/api/scan \
  -H "Content-Type: application/json" \
  -H "X-Owner-Id: smoke01" \
  -d '{"repoUrl":"https://github.com/octocat/Hello-World"}'
```

验证点不只是"有没有返回"：
- 8 帧 `stage`（`FETCH → STRUCTURE → DOC → WINDOWS → PATH → SECRET → SCORE → AI`）的 `index` 是否连续、顺序是否与前端进度条一致
- `done` 帧的 `score` / `grade` 与详情接口的 `breakdown` 是否自洽（四维之和 == 总分）
- 报告文件是否真的落到 `data/reports/` 下
- 换一个 `X-Owner-Id` 请求同一份报告，必须返回 404（归属隔离）

### 4. 渲染层

跑起来看，不看 AI 的描述。三个视图各过一遍，各看各的重点：

| 视图 | 看什么 |
|---|---|
| AI 检测（对话） | 发一个仓库地址，结果卡是否**原地**出现（不跳视图）；卡上的分数、Top3 与报告详情是否一致 |
| 地址检测 | 进度条 8 步是否都点亮；雷达图与柱图有没有数据；**切走再切回**是否还是两张图 |
| 检测报告 | 列表是否时间倒序；卡片上的 commit 短 sha 与扫描时间是否正确；点进去详情分数与列表一致 |

图表是这里最容易翻车的地方：`v-if` 把容器卸载后，ECharts 实例仍持有旧 DOM，切视图回来就是一块空白。这种问题编译不报错、接口全 200，只有真的点两下才暴露。

---

## 三、AI 答错并被发现的记录

### 记录 1：评分函数把总分截断到 50 分

**AI 生成的代码**

```java
doc = clamp(doc);
deps = clamp(deps);
int total = fatal ? 0 : doc + deps + portability + security;
total = clamp(total);          // ← 问题在这
...
private static int clamp(int v) {
    if (v < 0) return 0;
    return Math.min(v, ScoreBreakdown.DIMENSION_MAX * 2);   // 上限 50
}
```

**错在哪**

同一个 `clamp` 被用于两个语义完全不同的对象：单个维度（上限 25）和总分（上限 100）。它取了个中间值 `25 × 2 = 50` 当上限，结果**任何仓库的分数都不可能超过 50**——所有项目都会被判成「D 不建议接入」。

**怎么发现的**

写完评分代码后手工推演了一个满分场景：四个维度都拿 25，`total = 100`，然后过一遍 `clamp` → 返回 50。数字对不上，立刻定位。

**修法**

拆成两个函数，把语义写进名字里：

```java
private static int clampDim(int v)   { return Math.max(0, Math.min(v, 25)); }
private static int clampTotal(int v) { return Math.max(0, Math.min(v, 100)); }
```

**教训**：AI 倾向于复用"看起来一样"的代码，但上下限这种约束一旦被抽成通用函数，语义就丢了。凡是数值边界，宁可写两遍也不要共用一个魔法上限。

---

### 记录 2：前端读了一个后端不存在的字段

**AI 生成的前端模板**

```html
commit {{ scan.result.commit ? scan.result.commit.slice(0, 7) : 'unknown' }}
```

**错在哪**

后端 `ScanReport` 的字段叫 `commitSha`，`done` 帧里叫 `commit`，而详情接口返回的是完整对象（只有 `commitSha`）。前端在 `done` 之后会去拉详情、用详情覆盖 `scan.result`，此时 `commit` 字段已经不存在 —— 界面永远显示 `unknown`。

**怎么发现的**

在页面上直接看到「commit unknown」。如果是纯文本 review，`commit` 和 `commitSha` 长得很像，很容易滑过去。

**修法**

```html
commit {{ scan.result.commitSha ? scan.result.commitSha.slice(0, 7) : 'unknown' }}
```

**教训**：跨端字段名不能靠"看起来对"。这类错误编译器抓不到、单测覆盖不到（因为没人给展示层写断言），只有真跑起来看界面才能发现。

---

### 记录 3：排序比较器写成了无意义嵌套

**AI 生成的代码**

```java
findings.sort((a, b) -> {
    int cmp = Integer.compare(severityWeight(b.getSeverity()), severityWeight(a.getSeverity()));
    return cmp != 0 ? cmp : Integer.compare(a.getId().compareTo(b.getId()), 0);
});
```

**错在哪**

`Integer.compare(a.getId().compareTo(b.getId()), 0)` —— 把 `compareTo` 的结果（已经是 -1/0/1）再包一层 `Integer.compare(..., 0)`，逻辑上恰好等价于原值，但完全是冗余包装。更要紧的是同一段代码里还有一处：

```java
for (Finding f : findings) {
    if (findings.indexOf(f) >= LIVE_FINDING_LIMIT) break;   // O(n²) 且语义错误
}
```

`indexOf` 按**相等性**找下标。如果两条 finding 的字段完全一致（同一个文件同一行报同一类问题），`indexOf` 永远返回第一次出现的下标，截断逻辑就失效了 —— 本该推 10 条，实际可能推 1 条就 break。

**怎么发现的**

读代码时觉得"这个循环在数数，为什么要用 indexOf"，改成显式计数器才符合直觉。

**修法**

```java
int live = 0;
for (Finding f : findings) {
    if (live >= LIVE_FINDING_LIMIT) break;
    send(sse, "finding", f);
    live++;
}
```

**教训**：AI 写循环时容易把「我要第 n 个」误写成「我要找这个元素的下标」。涉及计数就用计数器，别用查找。

---

### 记录 4：安全扫描器把自己的规则文本判成「真私钥」，自测 0 分

这一条是**工具扫自己**扫出来的，也是最值得记录的一条 —— 它同时暴露了检测规则的判据错误，和「我没做自测」这个流程缺口。

**AI 生成的代码**

```java
private static final Pattern[] KEY_PATTERNS = {
        Pattern.compile("\\bsk-[A-Za-z0-9_-]{20,}\\b"),
        // ...
        Pattern.compile("-----BEGIN (?:RSA |EC |OPENSSH |DSA |PGP )?PRIVATE KEY-----"),
};
```

**错在哪**

这条规则只证明「文本里出现过这几个词」，证明不了「这里有一份私钥」。于是它命中了三类完全正常的内容：

1. 安全工具自己的规则表 —— 就是上面这行源码本身；
2. 脱敏函数里的返回值常量 `return "-----BEGIN PRIVATE KEY-----";`；
3. 文档里讲解格式的示例行。

而私钥命中是**一票否决**（`ScoreCalculator` 里 `SEC-KEY-*` → 总分直接 0）。把这个仓库的 GitHub 地址输进自己的工具，结果是 **0 分 / D 级**。

**怎么发现的**

不是靠读代码，是靠**用工具测自己**。这一步本该在写完检测器时立刻做 —— 「规则能不能通过自身的体检」是安全类工具最基本的一致性检查，我当时跳过了。

**修法**

把私钥改成「成块判定」：`BEGIN` 之后必须存在 `END`，且中间至少有一行 ≥32 字符的 base64。

```java
Matcher begin = PK_BEGIN.matcher(text);
if (!begin.find()) return 0;
Matcher end = PK_END.matcher(text);
if (!end.find(begin.end())) return 0;          // 没有 END → 是说明文字
// 中间还得有像样的 base64 正文
for (String line : text.substring(begin.end(), end.start()).split("\n")) {
    String t = line.trim();
    if (t.length() >= PK_BODY_MIN && BASE64_BODY.matcher(t).matches()) return 行号;
}
return 0;
```

真实私钥的结构本来就是这样，所以**召回没有损失**。用一个临时目录写了三个文件验证：

| 文件 | 内容 | 期望 | 实测 |
|---|---|---|---|
| `rule-text.txt` | 单行 `-----BEGIN PRIVATE KEY-----` 加中文说明 | 不报 | 不报 ✅ |
| `only-begin.env` | 只有 BEGIN，没有正文和 END | 不报 | 不报 ✅ |
| `leaked.pem` | BEGIN + 两行 base64 + END | 报警 | `SEC-KEY-01` ✅ |

修完再扫自己：**0 finding / 100 分 / A 级**（修之前是 1 finding / 0 分 / D 级）。

**教训**：安全规则不能只匹配「特征词出现过」，要匹配「这个东西的结构成立」。单行字面量在源码、文档、测试夹具里随处可见，而真凭据一定是完整结构。判断结构比判断关键词贵一点点，但它是唯一不会自伤的写法。

**顺带修掉的同类问题**：硬编码路径规则把 `Dockerfile` 里的 `/var/lib/apt/lists` 报成 MEDIUM。判据同样是错的 —— 「绝对路径」不等于「硬编码路径」，要报的是绑定了某台机器或某个用户的路径。现在豁免 `/var/lib/apt`、`/usr/local/bin` 这类跨 Linux 含义固定的系统目录，`/opt` 与 `/srv` 保持报警（那里按惯例就是放项目的地方）。

---

### 记录 5：AI 把「复用现有界面」做成了「重画界面」

**当时的指令**

「改成仓库体检工具，**前端复用原项目的骨架**（玻璃拟态导航、马赛克背景、对话布局），用不到的代码删掉。」

**AI 做了什么**

后端检测引擎是对的。前端不是 —— 它按「新功能需要新界面」的思路重画了一版：导航项、布局、配色全换，原有对话组件也被简化掉了。

**错在哪**

把「复用骨架、替换业务」理解成了「以实现需求为先，界面可以重来」。需求里那句「复用原项目代码结构」被当成了风格建议，而不是硬约束。

这是 AI 协作里最常见的一类偏差：**它优先满足「做出一个能跑的东西」，而不是「在既有东西上做最小的改动」**。前者是它被训练的目标，后者需要它先理解「什么不能动」。

**怎么发现的**

用户打开页面，第一句话是「这不是我要的样子」。而我这边所有自测都是通过的 —— 接口通、页面不白屏、三个按钮都能点。问题是这些验证只回答「能不能用」，没有一条能回答「是不是原来那个东西」。**结构性约束没有可自动化的验收信号，只能靠人看。**

**怎么修的**

```bash
git log --oneline    # 定位改造前的基线 8d38f87
git -c core.autocrlf=false checkout 8d38f87 -- \
  ai-assistant-app/src/main/resources/static/index.html
```

只还原前端，后端改造全部保留。`core.autocrlf=false` 不是可选项：Windows 上默认的换行符转换会让还原出来的文件整体变成「全文重写」，`git diff` 从此看不出真实改动，之后每次 review 都得重读那八千行。

**教训**：凡是「在既有产物上改造」的任务，先跑一次 `git status` 记住干净状态，并在动手前把「哪些文件不许碰」写死。AI 对「复用」的默认理解是「参考它的风格」，不是「在它上面改」—— 这个歧义必须靠提示消除，等它自己领会不可靠。

---

### 记录 6：把「留好了扩展点」当成「已经接上」

**现象**

用户打开 AI 小助手，问什么都得到同一套说辞，第一反应是「没配 key 吧」。但查配置、查 key、查网络都没问题 —— 因为对话链路根本没有一行代码调模型：`ReplyEngine` 注入的 `LlmAdapter` 只有一个实现 `MockLlmAdapter`，`plan()` 按轮次返回三段写死的话术。

**为什么没被发现**

`LlmAdapter` 的注释写着「接真实模型时**唯一需要替换的地方**」，`LlmClient` 也确实写好了、也确实在用（检测报告的接入建议走它）。于是「模型能力已经具备」成立，但「对话用了模型」不成立 —— **这两个判断被混成了一件**。

验收时我测的是「有 key 时报告里的建议是不是 AI 生成的」，没测「聊天回复是不是模型生成的」，因为在我脑子里它们是同一条链路。

**怎么发现的**

用户直接使用产品，一句话戳破：「ai 助手好像不能用，回答的都是固定的答案」。

**修法**

新增 `ChatLlmAdapter`（`@Primary`）：把 `systemPrompt` 作为 messages[0]、`LlmClient` 作为传输；无 key 时委托 Mock，调用失败时用 Mock 兜底。同时补了一条启动日志，把「走模型还是走模板」写在脸上：

```
对话助手：已接入模型 deepseek-chat（https://api.deepseek.com/v1），超时 12s
对话助手：未找到模型密钥（REPO_CHECK_AI_KEY / DEEPSEEK_API_KEY），当前使用本地模板话术（回答固定，不是故障）
```

**教训**：接口留好 ≠ 功能接好。凡是存在「真实 / 降级」双路径的地方，验收必须**分别证明两条路径都跑通**，并且要有一个可观测信号（这里是启动日志 + `meta.model`）能区分它们。否则用户看到的永远是同一种表象，出了问题只能靠猜 —— 而猜错的方向恰恰是「以为没配 key」。

---

### 记录 7：改了身份来源，却只改了一半

**背景**

为了让助手能引用刚扫出来的报告，后端要按「会话 owner」去取报告。为此把对话接口的 owner 改成优先读 `X-Owner-Id`（与报告、检测保持一致），并给前端发消息的请求补了这个头。

**错在哪**

只给**发消息**那一个请求加了头。`openSession` / `listSessions` 仍然走原来的 `authHeaders()`，不带这个头。结果同一个浏览器在服务端是两个身份：开会话时是 `anonymous`，发消息时是 UUID → `403 无权访问该会话`。

更糟的是前端不看错误类型，非事件流响应一律兜底成「（对话中断，未能收到任何回复）」。

**怎么发现的**

用户只回了一句「显示对话中断」。这句话指向网络，实际是身份。最后靠 curl 手工复现才定位：

```
1) 不带 owner 头开会话  -> sessionId=9001（owner=anonymous）
2) 带 owner 头发消息    -> {"code":403,"msg":"无权访问该会话"}
```

**修法**

把 `X-Owner-Id` 放进统一的 `authHeaders()`，所有对话请求共用；`chatStream` 直接复用 `authHeaders(true)`，不再自己拼头。顺手把兜底文案改成能区分「会话失效」与「网络断开」——前者提示刷新页面，后者才是查网络。

**教训**

身份 / 租户这类横切字段不能按接口一个个加：**漏一个，表现就是「功能坏了，但报错指向别处」**。要么放进统一出口，要么别改。另外，兜底文案写得太笼统，等于把自己的排查成本转嫁给用户。

---

### 记录 8：同一份报告被存了两次，列表里出现两份

**现象**

一次检测，报告列表出现两条完全一样的记录：同 id、同时间、同分数。

**怎么定位的**

先看磁盘：`data/reports/<owner>/` 里只有一个 JSON 文件。再看接口：

```
GET /api/reports -> 2 条，id 都是 rc-7d49452b9c43，scannedAt 也一样
```

磁盘 1 份、内存索引 2 条 —— 说明 `save` 被调了两次，而列表读的是索引。

**错在哪**

`ScanOrchestrator` 在检测成功后确实会存两次：分数算完存一次（让 `done` 之后立刻能查到），接入建议生成完再存一次（补 `aiReview` 字段）。而 `ReportStore.save()` 的实现是 `list.add(0, report)` —— 只追加，不判断这个 id 是否已在列表里。磁盘文件因为同名被覆盖，索引却留下两条。

**修法**

`save` 改成按 id 的 upsert：

```java
list.removeIf(r -> Objects.equals(report.getId(), r.getId()));
list.add(0, report);
```

顺带补了同类的第二处风险：`fail()` 会把报告状态改成 `FAILED`。如果异常发生在「已经成功落盘」之后（例如生成建议时出错），就会把一份用户已经看过的 91 分报告改写成「检测失败」。现在加了一道判断：状态已经是 `SUCCESS` 就保留原报告，只记日志。

**教训**

`save` 这个名字天然有歧义 —— 是「插入一条新记录」还是「写入/更新这条记录」？只要存在「先存一次让用户看见、完成后再补字段」的流程，就必须是后者。**凡是有二次写入的地方，写入接口必须按 id 幂等**；否则重复不会在写入处暴露，而是在列表里暴露，排查要多绕一层。

---

## 四、AI 用对了的地方（同样是人工判断的结果）

以下决策是人工定的，AI 只执行，列出来是为了说明「不是所有东西都能交给 AI」：

| 决策 | 为什么不让 AI 定 |
|---|---|
| **规则引擎做检测，AI 只写建议** | 检测结果必须可复现、可解释、可回归测试。让 LLM 判"这段代码有没有风险"，同一份代码两次跑可能两个结论，报告就失去可信度 |
| **结论档（verdict）以分数为准，模型无权改判** | 模型会给出「可以直接接入」而分数只有 62、且存在高危密钥的情况。这一句话一旦发出去，接入方会挑对自己有利的半边信。实测用一个假模型故意返回 `ADOPT`，报告仍落在 `REFACTOR` |
| **只送摘要，不送源码** | 被检测的是别人的代码，整包发给第三方模型，本身就是这个工具要帮人避免的那类风险。实测请求体约 150 token |
| **ECharts 的数据必须来自规则引擎** | AI 生成图表配置会给不存在的字段、编造数据点。图上的数字必须和报告数字同源，AI 只能写文案 |
| **密钥片段必须脱敏** | AI 初版是把命中的完整字符串放进 `snippet`。这份报告给谁看就等于把 key 给谁，必须只留前 6 位 |
| **`git clone` 用参数数组而非拼命令** | SSRF / 命令注入是安全问题，不能指望 AI"顺手注意" |
| **历史报告落文件而非内存** | 内存 Map 实现最快，但重启丢数据。这是交付标准问题，不是技术问题 |
| **AI 建议放在 `done` 之后推送** | 放前面会让整屏卡在「检测中」等模型返回。分数先到、建议后到，两条时间线分开 |

---

## 五、验证清单（可复现）

| 步骤 | 命令 | 期望 |
|---|---|---|
| 编译 | `mvn -o compile` | exit 0 |
| 启动 | `cd ai-assistant-app && mvn spring-boot:run` | `Tomcat started on port 18989` |
| 页面 | `curl -o /dev/null -w "%{http_code}" localhost:18989/api/` | 200 |
| 检测 | `curl -N -X POST .../api/scan -d '{"repoUrl":"..."}'` | 依次输出 meta/stage×8/finding/done/ai |
| 接入建议 | 同上，看 `event: ai` 帧 | `mode=RULE`（无 key）或 `mode=AI`（有 key），含 summary + 3-5 条 hints |
| 对话（无 key） | 启动后问「这个仓库要先改什么」 | 启动日志出现「未找到模型密钥」；回答是模板三段 |
| 对话（有 key） | 配 key 重启，问同一句 | 日志出现「已接入模型 …」；回答随提问变化，且不含 `**` / ``` 等 Markdown 符号 |
| 报告上下文 | 先在对话里扫一个仓库，再追问「第 2 条具体怎么改」 | 回答点名该仓库的文件与行号，而不是泛泛讲「先改密钥」 |
| 落盘 | `ls data/reports/*/` | 有 `.json` 文件，且含 `aiReview` 字段 |
| 隔离 | 换 `X-Owner-Id` 请求同一 id | 404 |
| 渲染 | 浏览器打开三个视图各点一遍并截图 | 均非白屏；AI 检测的结果卡、检测页建议块、雷达图都正常 |

### 接入建议的两条路径都验证过

| 场景 | 做法 | 结果 |
|---|---|---|
| 无 key | 正常启动，跑一次检测 | `mode=RULE`，`fallbackReason="未配置模型密钥"`，仍产出 3 条具体建议 |
| 有 key（本地假 OpenAI 服务） | 起一个返回固定 JSON 的 HTTP 服务，把 `ai.base-url` 指过去 | `mode=AI`，代码围栏被正确剥离，**模型给的 `ADOPT` 被强制校正为分数档 `REFACTOR`** |

第二条是拿假模型测的，不是拿真 key：要验证的是「请求构造 + 响应解析 + 结论校正」这三段逻辑，而不是模型答得好不好。换成真 key 时这三段不变。

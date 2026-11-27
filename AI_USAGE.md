# AI 使用说明

记录这个项目里 AI 参与的部分、怎么验证它的输出、以及它出错被发现的实例。

---

## 一、用了哪些工具

| 工具 | 用途 |
|---|---|
| WorkBuddy（AI Coding Agent） | 主力。方案设计、后端引擎编码、前端视图改造、文档生成 |
| Chrome Headless | 截图验证三个视图的实际渲染（不依赖 AI 自述"应该没问题"） |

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
curl -s -N -X POST http://localhost:19001/api/scan \
  -H "Content-Type: application/json" \
  -H "X-Owner-Id: smoke01" \
  -d '{"repoUrl":"https://github.com/octocat/Hello-World"}'
```

验证点不只是"有没有返回"：
- 七帧 `stage` 的顺序是否与前端进度条一致
- `done` 帧的 `score` / `grade` 与详情接口的 `breakdown` 是否自洽（四维之和 == 总分）
- 报告文件是否真的落到 `data/reports/` 下
- 换一个 `X-Owner-Id` 请求同一份报告，必须返回 404（归属隔离）

### 4. 渲染层

无头浏览器截图，看图说话，不看 AI 的描述：

```bash
chrome --headless=new --screenshot=shot.png --window-size=1440,1200 \
  "http://localhost:19002/api/"
```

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

截图验证时肉眼看到「commit unknown」。如果是纯文本 review，`commit` 和 `commitSha` 长得很像，很容易滑过去。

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
| 启动 | `mvn spring-boot:run` | `Tomcat started on port 18989` |
| 页面 | `curl -o /dev/null -w "%{http_code}" localhost:18989/api/` | 200 |
| 检测 | `curl -N -X POST .../api/scan -d '{"repoUrl":"..."}'` | 依次输出 meta/stage×8/finding/done/ai |
| 接入建议 | 同上，看 `event: ai` 帧 | `mode=RULE`（无 key）或 `mode=AI`（有 key），含 summary + 3-5 条 hints |
| 落盘 | `ls data/reports/*/` | 有 `.json` 文件，且含 `aiReview` 字段 |
| 隔离 | 换 `X-Owner-Id` 请求同一 id | 404 |
| 渲染 | Chrome Headless 截图 | 三视图均非白屏，AI 小助手卡片与检测页建议块正常 |

### 接入建议的两条路径都验证过

| 场景 | 做法 | 结果 |
|---|---|---|
| 无 key | 正常启动，跑一次检测 | `mode=RULE`，`fallbackReason="未配置模型密钥"`，仍产出 3 条具体建议 |
| 有 key（本地假 OpenAI 服务） | 起一个返回固定 JSON 的 HTTP 服务，把 `ai.base-url` 指过去 | `mode=AI`，代码围栏被正确剥离，**模型给的 `ADOPT` 被强制校正为分数档 `REFACTOR`** |

第二条是拿假模型测的，不是拿真 key：要验证的是「请求构造 + 响应解析 + 结论校正」这三段逻辑，而不是模型答得好不好。换成真 key 时这三段不变。

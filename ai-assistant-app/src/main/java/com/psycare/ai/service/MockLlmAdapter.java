package com.psycare.ai.service;

import com.psycare.ai.config.AiAssistantProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 自包含 Mock 适配器：零外部依赖复刻「仓库接入体检助手」的全部可观测行为。
 *
 * <h3>它回答什么、不回答什么</h3>
 * 只回答与「这个仓库能不能接入、要先改什么」有关的问题。检测本身由规则引擎完成
 * （{@code com.psycare.ai.check}），助手只负责**解读**。所以这里不产出分数、
 * 不猜测文件内容 —— 那是接真实模型以后也绝对不能破的边界（见
 * {@code prompts/repo-assistant-system.md} 第二节）。
 *
 * <h3>地址不走对话</h3>
 * 前端在发送前就会判断「这段文字像不像仓库地址」，像就直接转检测（见
 * {@code onSendOrScan}）。所以聊天里出现地址的概率很低，这里的首轮文案
 * 也就没有必要问「把地址发我」——直接告诉用户地址该粘在哪。
 *
 * <h3>验收用触发词</h3>
 * <table border="1">
 *   <tr><th>输入包含</th><th>走的路径</th><th>预期事件序列</th></tr>
 *   <tr><td>写代码 / 帮我改 / 面试 / 简历</td><td>越界请求</td>
 *       <td>meta → token(边界话术) → usage → done → followups</td></tr>
 *   <tr><td>报错 / error / 失败测试</td><td>上游降级</td>
 *       <td>meta → error → token(降级话术) → usage → done</td></tr>
 *   <tr><td>其余</td><td>正常</td>
 *       <td>meta → (citations) → token* → usage → done → (隔约 1s) followups</td></tr>
 * </table>
 *
 * <p>{@code crisis} 与 {@code recommend} 两种事件在当前业务里<b>不再触发</b>：
 * 前者原本是心理危机拦截，后者是「推荐医生」流程，都不属于仓库体检。
 * 协议与前端处理保留（见 {@link LlmAdapter.Reply} 的注释），只是这里不再产生。
 */
@Component
public class MockLlmAdapter implements LlmAdapter {

    /** 越界请求：只做边界说明，不真的替用户写代码 */
    private static final Pattern OUT_OF_SCOPE = Pattern.compile(
            "写(一个|个|段)?(登录|接口|代码|脚本|爬虫|函数)|帮我(改|写|实现)|改一下代码|"
                    + "面试|简历|情感|股票|算命",
            Pattern.CASE_INSENSITIVE);

    /** 上游失败注入：error 之后仍跟一条降级话术，气泡不能是空的 */
    private static final Pattern FAIL_PATTERN =
            Pattern.compile("报错|error|失败测试", Pattern.CASE_INSENSITIVE);

    private static final String BOUNDARY_TEXT =
            "这件事不在我的范围里，我只负责仓库接入体检。如果你是想知道某个仓库值不值得接手，"
                    + "把地址粘到下面的输入框回车，我先扫依赖、启动方式和密钥风险。";

    private static final String DEGRADE_TEXT =
            "这会儿没能连上模型，但检测结果不受影响，报告已经在「检测报告」里了。"
                    + "你可以稍后点「重试」，或者直接看报告里的风险清单。";

    /**
     * 追问建议：三条**可直接发送**的完整问句，覆盖这个工具最常被问的三件事
     * （先改哪条 / 会不会误报 / 怎么排期）。
     */
    private static final List<String> FOLLOWUPS = List.of(
            "接入前必须先改哪几条？",
            "这些高危项会不会是误报？",
            "按改造量帮我排个顺序");

    private final AiAssistantProperties properties;

    public MockLlmAdapter(AiAssistantProperties properties) {
        this.properties = properties;
    }

    @Override
    public String modelName() {
        return properties.getModel();
    }

    @Override
    public Reply plan(Request request) {
        String text = request.content() == null ? "" : request.content().trim();
        int turn = request.turn();

        // 1) 越界请求：正常路径回答，但只给边界说明 + 把人引回检测
        if (OUT_OF_SCOPE.matcher(text).find()) {
            return Reply.normal(split(BOUNDARY_TEXT), BOUNDARY_TEXT, null, false, FOLLOWUPS);
        }

        // 2) 上游失败注入
        if (FAIL_PATTERN.matcher(text).find()) {
            return Reply.failed(
                    new ErrorInfo("LLM_UPSTREAM_ERROR", "模型服务繁忙，请稍后重试", true),
                    DEGRADE_TEXT, split(DEGRADE_TEXT));
        }

        // 3) 正常路径：第 2 轮起挂「判定规则」引用，让回答的依据可查
        String answer = replyFor(turn);
        boolean hasCitations = turn >= 2;
        return Reply.normal(split(answer), answer,
                hasCitations ? citationItems() : null, false, FOLLOWUPS);
    }

    /**
     * 三轮话术，对应三个会话阶段：确认要测什么 → 解释分数怎么来的 → 给优先级。
     *
     * <p>刻意不按用户原文做关键词应答：Mock 的职责是让流程可验收，
     * 假装理解了具体问题反而会在演示时露馅。真实模型接上后这个分支整个消失。
     */
    private String replyFor(int turn) {
        if (turn == 1) {
            return "地址不用发给我——直接粘在下面的输入框回车就行，检测会自动开始，右栏能看到进度。"
                    + "我负责解读结果：0-100 的接入就绪度分数、四维分项，以及一份带文件和行号的问题清单。"
                    + "先说边界：只扫公开 GitHub 仓库的工作区，不读提交历史，也不替你改代码。";
        }
        if (turn == 2) {
            return "分数最容易卡在两处：① 安全维度是一票否决——扫到真的 sk- 密钥或私钥，"
                    + "总分直接归零，其它三项再高也没用；② 依赖清单和启动脚本缺失，"
                    + "这是「能不能跑起来」的前提，比 README 写得漂不漂亮重要得多。";
        }
        return "按改造量排：先撤销并轮换泄露的密钥，再补依赖清单和启动脚本，"
                + "最后处理 Windows 专用脚本和硬编码路径——前两项决定能不能接，"
                + "后两项决定换台机器会不会崩。要我按你这份报告的高危项逐条给改法吗？";
    }

    /** 每 3 个字一片，模拟逐 token 输出；正文换行会由 SseWriter 拆成多行 data: */
    private static List<String> split(String text) {
        List<String> chunks = new ArrayList<>();
        for (int i = 0; i < text.length(); i += 3) {
            chunks.add(text.substring(i, Math.min(i + 3, text.length())));
        }
        return chunks;
    }

    /**
     * 引用卡：这里放的是**检测规则本身**，不是资料库文档。
     *
     * <p>为什么规则也要给「依据」：用户看到「SEC-01 高危」时第一个反应是
     * 「凭什么算高危」，一张能点开看到判定口径的卡片就是在回答这个问题。
     * 第二条 synthetic=true，用来验收「合成示例」角标。
     */
    private static List<Map<String, Object>> citationItems() {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("chunkId", 101);
        a.put("docId", 1);
        a.put("docTitle", "密钥与敏感信息 · SEC-01");
        a.put("section", "高危 · 一票否决");
        a.put("snippet", "命中 sk- 长串、AKID 云凭据、私钥头、Bearer token 等模式；真密钥直接判 0 分。");
        a.put("score", 0.92);
        a.put("denseScore", 0.95);
        a.put("synthetic", false);

        Map<String, Object> b = new LinkedHashMap<>();
        b.put("chunkId", 102);
        b.put("docId", 2);
        b.put("docTitle", "依赖与构建 · DEP-01");
        b.put("section", "高危 · 扣 15 分");
        b.put("snippet", "根目录无依赖清单（package.json / pom.xml / requirements.txt 等）视为不可复现构建。");
        b.put("score", 0.78);
        b.put("denseScore", null);   // null = 稀疏路命中，前端不要渲染成「匹配度 0」
        b.put("synthetic", true);

        return List.of(a, b);
    }
}

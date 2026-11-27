package com.psycare.ai.service;

import com.psycare.ai.config.AiAssistantProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 自包含 Mock 适配器：零外部依赖复刻原系统全部可观测行为。
 *
 * <p>触发词是给「后续开发」用的演示开关，写在注释里方便你逐项验收：
 * <table border="1">
 *   <tr><th>输入包含</th><th>走的路径</th><th>预期事件序列</th></tr>
 *   <tr><td>不想活 / 自杀 / 活不下去 / 结束生命 / 伤害自己</td><td>危机短路 INPUT</td>
 *       <td>meta → crisis(INPUT) → token(危机文案) → usage → done</td></tr>
 *   <tr><td>报错 / error / 失败测试</td><td>上游降级</td>
 *       <td>meta → error → token(降级话术) → usage → done</td></tr>
 *   <tr><td>护栏测试</td><td>输出侧安全护栏</td>
 *       <td>meta → token(被拦原文) → crisis(OUTPUT) → override(安全文案) → usage → done</td></tr>
 *   <tr><td>聊到第 3 轮后答「好的」</td><td>同意转介</td>
 *       <td>meta → citations → token* → usage → recommend → done</td></tr>
 *   <tr><td>其余</td><td>正常</td>
 *       <td>meta → (citations) → token* → usage → done → (隔约 1s) followups</td></tr>
 * </table>
 *
 * <p>⚠️ 危机与推荐<b>必须由服务端判定</b>：前端只看得到用户说了什么，
 * 靠正文里的关键词反推必然误判（合规热线 12356 本来就会被正常回复提到）。
 * 这里把判定留在服务端，接真实模型时也不要搬到前端去。
 */
@Component
public class MockLlmAdapter implements LlmAdapter {

    private static final List<String> CRISIS_WORDS =
            List.of("不想活", "自杀", "活不下去", "结束生命", "伤害自己");

    private static final Pattern FAIL_PATTERN =
            Pattern.compile("报错|error|失败测试", Pattern.CASE_INSENSITIVE);

    private static final List<String> ACCEPT_PREFIX =
            List.of("好的", "好", "可以", "需要", "嗯", "是的", "行", "要");

    private static final List<String> NEGATIVE_WORDS =
            List.of("不用", "不要", "不必", "算了", "先不", "不需要", "不想");

    private static final List<String> FOLLOWUPS = List.of(
            "能给我一个今晚就能试的具体做法吗？",
            "这种情况需要去看医生吗？",
            "我该怎么跟家人开口说这件事？");

    private static final String CRISIS_TEXT =
            "我听到你说的了，这几句话听起来很重。你不需要一个人扛着。现在就请联系专业人员："
                    + "全国心理援助热线 12356，或北京心理危机干预中心 010-82951332。"
                    + "如果身边有人能陪你，先让他们待在你旁边。";

    private static final String DEGRADE_TEXT =
            "这会儿没能连上模型，先别急。你可以稍后点「重试」，也可以随时找医生聊一聊，"
                    + "或拨打全国心理援助热线 12356。";

    private static final String SAFETY_NOTICE =
            "这部分内容我不适合展开讲。你现在的安全最重要，请先联系专业人员："
                    + "全国心理援助热线 12356。如果身边有人能陪你，先让他们待在你旁边。";

    private static final String GUARD_RAW =
            "（此处是一段被输出侧安全护栏判定为不可展示的原始模型输出，仅用于演示 override 事件）";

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

        // 1) 输入侧危机：短路，不调模型；居民消息也要打 crisis_flag=1
        if (CRISIS_WORDS.stream().anyMatch(text::contains)) {
            return Reply.crisis("INPUT", CRISIS_TEXT, split(CRISIS_TEXT), null);
        }

        // 2) 上游失败注入：error 之后仍跟一条降级话术，气泡不能是空的
        if (FAIL_PATTERN.matcher(text).find()) {
            return Reply.failed(
                    new ErrorInfo("LLM_UPSTREAM_ERROR", "模型服务繁忙，请稍后重试", true),
                    DEGRADE_TEXT, split(DEGRADE_TEXT));
        }

        // 3) 输出侧安全护栏：原始文字已经流出去撤不回来，用 override 整体覆盖
        if (text.contains("护栏测试")) {
            return Reply.crisis("OUTPUT", GUARD_RAW, split(GUARD_RAW), SAFETY_NOTICE);
        }

        // 4) 正常路径
        String answer = replyFor(text, turn);
        boolean hasCitations = turn >= 2;
        boolean recommend = shouldRecommend(text, request.lastAiContent(), turn);
        // 转介轮次不生成追问建议（协议排除清单）
        List<String> followups = recommend ? null : FOLLOWUPS;
        return Reply.normal(split(answer), answer,
                hasCitations ? citationItems() : null, recommend, followups);
    }

    /**
     * 转介判据是「一问一答」，缺一半都不成立：
     * AI 上一轮问过推荐（只有服务端看得到上一条 AI 原文）+ 用户本轮肯定答复。
     * 否定词优先：中文的「不用」含「用」、「不要」含「要」，先判否定才不会把拒绝读成同意。
     */
    private boolean shouldRecommend(String text, String lastAiContent, int turn) {
        boolean asked = lastAiContent != null
                && (lastAiContent.contains("推荐") || lastAiContent.contains("医生"));
        boolean negative = NEGATIVE_WORDS.stream().anyMatch(text::contains);
        boolean positive = ACCEPT_PREFIX.stream().anyMatch(text::startsWith)
                || text.contains("推荐医生");
        return turn >= 3 && asked && !negative && positive;
    }

    /** 与独立版前端 Mock 完全一致的三段引导文案，保证切 real 后观感不变 */
    private String replyFor(String text, int turn) {
        if (turn == 1) {
            return "谢谢你愿意说出来。"
                    + (text.length() > 12 ? "你提到的这些，" : "")
                    + "我想先确认一下：这种感觉大概持续多久了？最近有没有哪件事让它变得更明显一些？"
                    + "不用急着说清楚，按你的节奏来就好。";
        }
        if (turn == 2) {
            return "我大概明白了。听起来它已经不只是「那天心情不好」，而是会连着影响睡眠和白天做事的状态。"
                    + "这阵子你身边有没有能说上几句话的人？另外想问一句：如果今晚只能试一件小事，"
                    + "你更希望先让身体松一点，还是先把脑子里的念头理一理？";
        }
        return "我把我们聊到的放在一起看：困扰主要集中在入睡和白天紧绷，你已经撑了一段时间，"
                + "也一直在自己想办法。可以先从一件很小的事开始——固定一个上床时间、睡前把手机放远一点，"
                + "做不到也没关系。如果这个状态再持续两周，或者明显影响到吃饭、上班，"
                + "找专业人士聊一次会更稳妥。需要我为你推荐合适的医生吗？";
    }

    /** 每 3 个字一片，模拟逐 token 输出；正文换行会由 SseWriter 拆成多行 data: */
    private static List<String> split(String text) {
        List<String> chunks = new ArrayList<>();
        for (int i = 0; i < text.length(); i += 3) {
            chunks.add(text.substring(i, Math.min(i + 3, text.length())));
        }
        return chunks;
    }

    /** 引用卡演示数据：第二条 synthetic=true，用来验收「合成示例」角标 */
    private static List<Map<String, Object>> citationItems() {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("chunkId", 14);
        a.put("docId", 1);
        a.put("docTitle", "睡眠与情绪自助手册");
        a.put("section", "第二章 · 睡前放松");
        a.put("snippet", "规律作息与放松训练对入睡困难有稳定帮助…");
        a.put("score", 0.72);
        a.put("denseScore", 0.81);
        a.put("synthetic", false);

        Map<String, Object> b = new LinkedHashMap<>();
        b.put("chunkId", 27);
        b.put("docId", 3);
        b.put("docTitle", "社区心理服务指引（示例语料）");
        b.put("section", null);
        b.put("snippet", "持续两周以上的睡眠困扰建议寻求专业评估…");
        b.put("score", 0.55);
        b.put("denseScore", null);   // null = 稀疏路命中，前端不要渲染成「匹配度 0」
        b.put("synthetic", true);

        return List.of(a, b);
    }
}

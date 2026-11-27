package com.psycare.ai.service;

import com.psycare.ai.config.AiProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 对话链路的真实模型适配器。
 *
 * <p>为什么需要它：{@link ReplyEngine} 之前只拿到 {@link MockLlmAdapter} 一个实现，
 * 于是「AI 小助手」无论有没有 key 都在念三段固定话术 —— 用户第一反应是「没接 key 吧」，
 * 实际是这条链路压根没接模型（只有检测报告的接入建议走了模型）。
 *
 * <p>设计上刻意让 Mock 继续存在，而不是删掉：
 * <ul>
 *   <li><b>没有 key 时</b>直接委托给 Mock —— 评审机上没人会申请 key，零配置必须能跑通；</li>
 *   <li><b>有 key 但调用失败时</b>用 Mock 的话术兜底，而不是甩一句「服务繁忙」，
 *       这样用户至少还能读到一条有内容的回复。</li>
 * </ul>
 *
 * <p>接口契约没有改：{@code plan()} 仍是一次同步调用返回整段剧本，
 * 由 {@link ReplyEngine} 切成 token 帧下发。真流式要改 Engine 与前端三处，
 * 收益只是首字快一秒，不值（理由同 {@link LlmClient} 的类注释）。
 */
@Component
@Primary
public class ChatLlmAdapter implements LlmAdapter {

    private static final Logger log = LoggerFactory.getLogger(ChatLlmAdapter.class);

    /**
     * 对话单独收紧到 12 秒。
     *
     * <p>检测报告等 20 秒可以接受（有进度条），聊天里等 20 秒才蹦出「连不上」不行。
     * 国内直连部分供应商本来就不稳，宁可早点降级。
     */
    private static final int CHAT_TIMEOUT_SECONDS = 12;

    /** 一次回复的字符上限：按 10 字一片切成 token 帧。 */
    private static final int TOKEN_CHARS = 10;

    /** 上一轮回复只喂前 600 字，防止上下文越滚越长把响应拖慢。 */
    private static final int LAST_ANSWER_CLIP = 600;

    /** 降级时给前端 error 帧看的话，用户可读，且不暴露上游细节。 */
    private static final String DEGRADE_MSG = "模型服务暂时不可用，已切换本地话术";

    private final LlmClient client;
    private final AiProperties props;
    private final MockLlmAdapter template;

    public ChatLlmAdapter(LlmClient client, AiProperties props, MockLlmAdapter template) {
        this.client = client;
        this.props = props;
        this.template = template;
    }

    /**
     * 启动即播报走的是哪条路径。
     *
     * <p>这条日志是给「为什么回答是固定的」这个问题准备的：没有它，
     * 用户只能从文案风格去猜，而猜错的概率很高（模板话术写得也挺像人话）。
     */
    @PostConstruct
    void announce() {
        if (client.available()) {
            log.info("对话助手：已接入模型 {}（{}），超时 {}s",
                    props.getModel(), props.getBaseUrl(), CHAT_TIMEOUT_SECONDS);
        } else {
            log.warn("对话助手：未找到模型密钥（REPO_CHECK_AI_KEY / DEEPSEEK_API_KEY），"
                    + "当前使用本地模板话术（回答固定，不是故障）");
        }
    }

    @Override
    public String modelName() {
        // 这里必须如实反映产出方，否则前端 / 日志会把模板话术记成模型产出
        return client.available() ? props.getModel() : template.modelName();
    }

    @Override
    public Reply plan(Request request) {
        if (!client.available()) {
            return template.plan(request);
        }
        try {
            String text = plainText(client.complete(
                    request.systemPrompt(), userPrompt(request), 0, CHAT_TIMEOUT_SECONDS));
            if (text.isBlank()) {
                throw new LlmClient.LlmException("AI_EMPTY", "模型返回空内容");
            }
            // 真实模型不给 citations / recommend / followups：前两者业务上已不触发，
            // followups 交给前端静态兜底，避免模型编出点不动的假问题
            return Reply.normal(chunk(text), text, null, false, null);
        } catch (LlmClient.LlmException e) {
            log.warn("对话助手降级: code={} msg={}", e.getCode(), e.getMessage());
            return degrade(request, e.getCode());
        } catch (RuntimeException e) {
            log.warn("对话助手异常，降级为本地话术", e);
            return degrade(request, "AI_UNAVAILABLE");
        }
    }

    /** 降级路径：error 帧说明原因，正文用模板话术兜底，气泡不会是空的。 */
    private Reply degrade(Request request, String code) {
        String text = template.plan(request).finalText();
        return Reply.failed(new ErrorInfo(code, DEGRADE_MSG, true), text, chunk(text));
    }

    /**
     * 拼本轮 user 消息。
     *
     * <p>只带「阶段 + 上一轮回复 + 本次输入」，不灌全量历史：
     * 一是 {@link Request} 里本来就只有这些；二是这个助手的问答几乎都是
     * 围绕「当前这份报告」的单轮追问，多轮全量上下文带来的收益远小于延迟。
     * 上一轮回复已足够承接「这些高危项会不会是误报」这类指代。
     */
    private static String userPrompt(Request r) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("【当前会话阶段】").append(stageName(r.stage())).append('\n');
        String last = r.lastAiContent();
        if (last != null && !last.isBlank()) {
            sb.append("【你上一轮的回答，仅供衔接，不要重复】\n")
                    .append(last.length() <= LAST_ANSWER_CLIP ? last
                            : last.substring(0, LAST_ANSWER_CLIP) + "…")
                    .append('\n');
        }
        // 报告放在用户输入之前：模型对「最后出现的事实」注意力最强，
        // 而这一段正是回答唯一允许引用的事实来源
        String report = r.reportContext();
        if (report != null && !report.isBlank()) {
            sb.append("【当前检测报告（用户刚扫的这个仓库，回答必须基于它）】\n")
                    .append(report).append('\n');
        }
        sb.append("【用户本次输入】\n").append(r.content() == null ? "" : r.content().trim());
        return sb.toString();
    }

    private static String stageName(String stage) {
        if (stage == null) {
            return "未知";
        }
        return switch (stage) {
            case "LOCATE" -> "LOCATE（确认要测什么）";
            case "EVIDENCE" -> "EVIDENCE（解读检测结果）";
            case "ADVICE" -> "ADVICE（给出接入建议）";
            default -> stage;
        };
    }

    /**
     * 把模型输出洗成纯文本。
     *
     * <p>系统提示词已经要求「禁 Markdown」，但模型偶尔仍会给围栏和加粗，
     * 而气泡是 {@code white-space: pre-wrap} 的纯文本渲染 —— 原样下发就是把
     * {@code **} 和 ``` 直接摊给用户看。这里做减法而不是信任。
     */
    static String plainText(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replaceAll("(?m)^\\s*```[A-Za-z]*\\s*$", "");
        s = s.replaceAll("\\*\\*([^*\\n]+)\\*\\*", "$1");
        s = s.replaceAll("(?m)^#{1,6}\\s*", "");
        s = s.replaceAll("\n{3,}", "\n\n");
        return s.trim();
    }

    /** 按固定字数切片，模拟逐字输出。切点落在字符上，不会切坏 UTF-16 代理对之外的内容。 */
    private static List<String> chunk(String text) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < text.length(); i += TOKEN_CHARS) {
            out.add(text.substring(i, Math.min(i + TOKEN_CHARS, text.length())));
        }
        return out;
    }
}

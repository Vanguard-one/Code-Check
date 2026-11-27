package com.psycare.ai.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.psycare.ai.config.AiAssistantProperties;
import com.psycare.ai.model.ConsultSession;
import com.psycare.ai.support.SseWriter;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * SSE 协议编排器 —— 把 {@link LlmAdapter.Reply} 剧本按《SSE事件协议.md》的顺序发成事件流。
 *
 * <p>顺序约束（改这里之前先读协议第二节）：
 * <pre>
 *   meta → (citations)? → (crisis INPUT)? → (error)? → token* → (crisis OUTPUT)?
 *        → (override)? → usage → (recommend)? → done → (followups)?
 * </pre>
 *
 * <p>几条不能破的规矩：
 * <ul>
 *   <li>{@code meta} 最先且一定存在（含危机短路路径）；</li>
 *   <li>没有资料时 {@code citations} <b>整个不发</b>，而不是发空数组；</li>
 *   <li>{@code crisis(INPUT)} 在产生它的 token 之前，{@code crisis(OUTPUT)} 在若干 token 之后；</li>
 *   <li>{@code override} 整体覆盖（用户读到的与落库的必须是同一段文字）；</li>
 *   <li>{@code recommend} 在全部 token 之后、done 之前；</li>
 *   <li>{@code done} 只表示正文结束，<b>后面还可能再发一帧 followups</b>，绝不能提前关流；</li>
 *   <li>降级 / 空回复 / 输出护栏 / 危机 / 转介五种收尾都不带 followups，前端有静态兜底。</li>
 * </ul>
 */
@Service
public class ReplyEngine {

    private final ConsultSessionService sessionService;
    private final LlmAdapter adapter;
    private final AiAssistantProperties properties;
    private final RepoAssistantPrompt prompt;
    private final ObjectMapper mapper;

    public ReplyEngine(ConsultSessionService sessionService,
                       LlmAdapter adapter,
                       AiAssistantProperties properties,
                       RepoAssistantPrompt prompt,
                       ObjectMapper mapper) {
        this.sessionService = sessionService;
        this.adapter = adapter;
        this.properties = properties;
        this.prompt = prompt;
        this.mapper = mapper;
    }

    public void stream(ConsultSession session, String content,
                       HttpServletResponse response) throws IOException {
        int userTurns = sessionService.residentTurns(session) + 1;
        boolean changedTopic = ConsultSessionService.topicChanged(content);

        // 阶段在请求开始前推进：meta 第一帧就带正确阶段，前端指示条不会闪
        sessionService.advanceStage(session, userTurns, changedTopic);

        LlmAdapter.Request request = new LlmAdapter.Request(
                session.getId(), content, userTurns, session.getStage(),
                sessionService.lastAiContent(session), sessionService.historySize(session),
                prompt.text());
        LlmAdapter.Reply reply = adapter.plan(request);

        // 危机短路 INPUT 时居民消息也要打 crisis_flag=1：
        // 前端恢复会话时靠「居民侧标记」区分 INPUT（可承诺转接）与 OUTPUT（不可承诺）
        long residentMessageId = sessionService.addMessage(session, "RESIDENT", content,
                "INPUT".equals(reply.crisisReason()) ? 1 : 0, null);

        SseWriter writer = new SseWriter(response);
        StringBuilder streamed = new StringBuilder();
        boolean persisted = false;

        try {
            writer.event("meta", json(meta(session, residentMessageId)));

            // 首帧延迟：让前端的等待态 / 慢提示有机会出现（真实系统里由「思考量」决定）
            sleep(properties.getFirstTokenDelayMs());

            if ("INPUT".equals(reply.crisisReason())) {
                writer.event("crisis", json(Map.of("reason", "INPUT")));
            }

            // citations 排在第一个 token 之前：用户开始读正文时就该看到「这条回复的依据」
            if (reply.citations() != null && !reply.citations().isEmpty()) {
                writer.event("citations", json(Map.of("items", reply.citations())));
            }

            // error 只放归类后的文案，用户能读的那段话由后续 token 下发
            if (reply.error() != null) {
                writer.event("error", json(reply.error()));
            }

            for (String token : reply.tokens()) {
                writer.event("token", token);
                streamed.append(token);
                sleep(properties.getTokenDelayMs());
            }

            if ("OUTPUT".equals(reply.crisisReason())) {
                writer.event("crisis", json(Map.of("reason", "OUTPUT")));
            }

            // override 整体覆盖气泡；落库也用这一版，避免审计读到用户从未看过的对话
            if (reply.overrideText() != null) {
                writer.event("override", reply.overrideText());
                streamed.setLength(0);
                streamed.append(reply.overrideText());
            }

            writer.event("usage", json(usage()));

            if (reply.recommend()) {
                writer.event("recommend", json(Map.of("sessionId", session.getId())));
            }

            // ⚠️ done 不是流结束：它之后最多还有一帧 followups
            writer.event("done", "[DONE]");

            String finalText = reply.finalText() != null ? reply.finalText() : streamed.toString();
            sessionService.addMessage(session, "AI", finalText,
                    reply.crisisReason() == null ? 0 : 1, reply.finishReason());
            persisted = true;

            if (reply.followups() != null && !reply.followups().isEmpty()) {
                // 建议要额外生成一次，必然晚于 done；这段空白是有内容的等待，不是卡死
                sleep(properties.getFollowupDelayMs());
                writer.event("followups", json(Map.of("items", reply.followups())));
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            // 客户端中途断开：已生成部分仍落库并标 INTERRUPTED。
            // 不补发 done —— 前端 finally 的兜底解锁就是为「done 不会来」准备的。
            if (!persisted) {
                sessionService.addMessage(session, "AI", streamed.toString(),
                        reply.crisisReason() == null ? 0 : 1, "INTERRUPTED");
            }
        }
    }

    private Map<String, Object> meta(ConsultSession session, long userMessageId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionId", session.getId());
        m.put("userMessageId", userMessageId);
        m.put("traceId", "mock-" + UUID.randomUUID().toString().substring(0, 8));
        m.put("model", adapter.modelName());
        // 哪一版提示词产出的这条回复：改提示词后从日志能直接对回去，不用靠时间猜
        m.put("promptVersion", prompt.version());
        m.put("stage", session.getStage());
        m.put("stageLabel", ConsultSessionService.stageLabel(session.getStageStep()));
        m.put("stageStep", session.getStageStep());
        m.put("stageTotal", ConsultSessionService.STAGE_TOTAL);
        m.put("stageGoal", ConsultSessionService.stageGoal(session.getStageStep()));
        return m;
    }

    private static Map<String, Object> usage() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("promptTokens", 128);
        m.put("completionTokens", 96);
        m.put("cachedTokens", 0);
        m.put("reasoningTokens", 12);
        m.put("totalTokens", 236);
        return m;
    }

    private String json(Object value) throws JsonProcessingException {
        return mapper.writeValueAsString(value);
    }

    private static void sleep(int ms) throws InterruptedException {
        if (ms > 0) {
            Thread.sleep(ms);
        }
    }
}

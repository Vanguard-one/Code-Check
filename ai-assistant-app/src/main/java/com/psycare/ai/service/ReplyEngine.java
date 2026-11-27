package com.psycare.ai.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.psycare.ai.check.Finding;
import com.psycare.ai.check.ReportStore;
import com.psycare.ai.check.ScanReport;
import com.psycare.ai.check.ScoreBreakdown;
import com.psycare.ai.config.AiAssistantProperties;
import com.psycare.ai.model.ConsultSession;
import com.psycare.ai.support.SseWriter;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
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

    /** 摘要里最多列多少条问题：按严重度排序后的头部就是「先改哪几条」的全部答案。 */
    private static final int MAX_FINDINGS = 8;

    /** 单条说明 / 建议的截断长度，防止某条 finding 的说明写成一整段。 */
    private static final int MAX_TEXT = 60;

    /** 「解读检测结果」在阶段序列里的序号（1-based）——有报告时至少从这一阶段起。 */
    private static final int EVIDENCE_STEP = 2;

    private static final Logger log = LoggerFactory.getLogger(ReplyEngine.class);

    private final ConsultSessionService sessionService;
    private final LlmAdapter adapter;
    private final AiAssistantProperties properties;
    private final RepoAssistantPrompt prompt;
    private final ReportStore reportStore;
    private final ObjectMapper mapper;

    public ReplyEngine(ConsultSessionService sessionService,
                       LlmAdapter adapter,
                       AiAssistantProperties properties,
                       RepoAssistantPrompt prompt,
                       ReportStore reportStore,
                       ObjectMapper mapper) {
        this.sessionService = sessionService;
        this.adapter = adapter;
        this.properties = properties;
        this.prompt = prompt;
        this.reportStore = reportStore;
        this.mapper = mapper;
    }

    public void stream(ConsultSession session, String content, String reportId,
                       HttpServletResponse response) throws IOException {
        int userTurns = sessionService.residentTurns(session) + 1;
        boolean changedTopic = ConsultSessionService.topicChanged(content);

        // 阶段在请求开始前推进：meta 第一帧就带正确阶段，前端指示条不会闪
        sessionService.advanceStage(session, userTurns, changedTopic);

        String reportContext = digestQuietly(session, reportId);
        // 手上有报告，说明用户已经完成检测了，阶段不该还停在「确认要测什么」。
        // 这只影响顶部的阶段指示条，但不说清楚会很怪：回答已经在给建议，标题却写着「确认要测什么」。
        if (!reportContext.isBlank() && session.getStageStep() < EVIDENCE_STEP) {
            session.setStage(ConsultSessionService.STAGE_NAMES[EVIDENCE_STEP - 1]);
            session.setStageStep(EVIDENCE_STEP);
        }

        LlmAdapter.Request request = new LlmAdapter.Request(
                session.getId(), content, userTurns, session.getStage(),
                sessionService.lastAiContent(session), sessionService.historySize(session),
                prompt.text(), reportContext);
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

    /**
     * 摘要生成失败不能拖垮整轮对话：拿不到报告就当没有报告，助手会自动退回「我手上没有报告」的口径。
     * 一份结构异常的旧报告（缺字段、手动改坏）不该让聊天直接 500。
     */
    private String digestQuietly(ConsultSession session, String reportId) {
        try {
            return digest(session, reportId);
        } catch (RuntimeException e) {
            log.warn("报告摘要生成失败，本轮按无上下文处理: reportId={}", reportId, e);
            return "";
        }
    }

    /**
     * 把落库的报告压成一段「只含事实」的摘要，作为本轮对话的上下文。
     *
     * <p>为什么由服务端拼、而不是前端把整份报告 POST 上来：
     * <ul>
     *   <li>整份报告可能几十 KB（光 findings 就上百条），前端传、模型读都是浪费；</li>
     *   <li>前端传什么就信什么，等于让提示词注入从浏览器发起；服务端按 id 取，
     *       归属校验（{@code reportStore.get(owner, id)}）顺带就做了。</li>
     * </ul>
     *
     * <p>只取前 {@value #MAX_FINDINGS} 条：按严重度排序后的头部就是「先改哪几条」的全部答案，
     * 再多的条目对回答质量没有增益，只会把上下文撑长、把响应拖慢。
     *
     * @return 无关联报告 / 报告不存在 / 那次检测失败时返回空串（不是 null）
     */
    private String digest(ConsultSession session, String reportId) {
        if (reportId == null || reportId.isBlank()) {
            return "";
        }
        ScanReport r = reportStore.get(session.getOwner(), reportId);
        if (r == null || "FAILED".equals(r.getStatus())) {
            return "";
        }

        StringBuilder sb = new StringBuilder(1024);
        sb.append("仓库：").append(repoName(r.getRepoUrl()))
                .append("（commit ").append(r.getCommitSha() == null ? "unknown" : shortSha(r.getCommitSha()))
                .append("，扫描于 ").append(r.getScannedAt() == null ? "未知" : r.getScannedAt())
                .append("）\n");
        sb.append("总分：").append(r.getScore()).append(" / ")
                .append(r.getGrade() == null ? "-" : r.getGrade());
        // grade 理论上不会为空（ScoreCalculator 一定写），但这里是兜底路径：
        // gradeLabel 的 switch 遇到 null 会 NPE，而 NPE 会直接把整轮对话变成报错
        if (r.getGrade() != null) {
            sb.append("（").append(ScanReport.gradeLabel(r.getGrade())).append("）");
        }
        sb.append('\n');

        ScoreBreakdown b = r.getBreakdown();
        if (b != null) {
            sb.append("四维：文档 ").append(b.getDocScore()).append("/25、依赖 ")
                    .append(b.getDepScore()).append("/25、可移植 ")
                    .append(b.getPortabilityScore()).append("/25、安全 ")
                    .append(b.getSecurityScore()).append("/25\n");
        }

        List<Finding> findings = r.getFindings();
        int high = 0;
        int medium = 0;
        int low = 0;
        for (Finding f : findings) {
            switch (f.getSeverity()) {
                case HIGH -> high++;
                case MEDIUM -> medium++;
                default -> low++;
            }
        }
        sb.append("问题：共 ").append(findings.size()).append(" 条（高危 ").append(high)
                .append("、中危 ").append(medium).append("、低危 ").append(low).append("）\n");

        int shown = Math.min(MAX_FINDINGS, findings.size());
        if (shown > 0) {
            sb.append("按严重度排序的前 ").append(shown).append(" 条：\n");
            for (int i = 0; i < shown; i++) {
                Finding f = findings.get(i);
                sb.append("- ").append(f.getId()).append(" [").append(f.getSeverity()).append("] ")
                        .append(f.getFile() == null ? "/" : f.getFile());
                if (f.getLine() != null) {
                    sb.append(':').append(f.getLine());
                }
                sb.append(' ').append(oneLine(f.getMessage(), MAX_TEXT));
                if (f.getSuggestion() != null && !f.getSuggestion().isBlank()) {
                    sb.append("｜建议：").append(oneLine(f.getSuggestion(), MAX_TEXT));
                }
                sb.append('\n');
            }
            if (findings.size() > shown) {
                sb.append("- 另有 ").append(findings.size() - shown).append(" 条未列出\n");
            }
        }

        // 生成检测报告时已有的那条结论也带上：让对话和报告卡片口径一致，不各说各的
        String summary = r.getAiReview() == null ? null : r.getAiReview().getSummary();
        if (summary != null && !summary.isBlank()) {
            sb.append("报告卡片上已给出的结论：").append(oneLine(summary, MAX_TEXT * 2)).append('\n');
        }
        return sb.toString();
    }

    /** 摘要里的自由文本压成单行并截断：换行会把「- 条目」的列表结构撑散。 */
    private static String oneLine(String s, int max) {
        if (s == null) {
            return "";
        }
        String flat = s.replaceAll("\\s+", " ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max) + "…";
    }

    private static String repoName(String repoUrl) {
        if (repoUrl == null) {
            return "未知仓库";
        }
        return repoUrl.replaceFirst("^https?://(www\\.)?github\\.com/", "").replaceAll("/+$", "");
    }

    private static String shortSha(String sha) {
        return sha.length() > 7 ? sha.substring(0, 7) : sha;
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

    /**
     * usage 帧目前是<b>协议占位</b>，不是真实计量。
     *
     * <p>真实 token 数在模型响应的 {@code usage} 字段里，但 {@link LlmClient#complete}
     * 只返回正文、这个值没有往上抛；要接真实计量得让 {@link LlmAdapter.Reply}
     * 带上 usage 一路传到 Engine。前端目前只把这段存进消息对象、并不渲染，
     * 所以先保持占位而不是伪造成「看起来像真的」的数字。
     */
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

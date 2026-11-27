package com.psycare.ai.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.psycare.ai.check.ReportStore;
import com.psycare.ai.model.AiConsultVo;
import com.psycare.ai.model.ChatRequest;
import com.psycare.ai.model.ConsultSession;
import com.psycare.ai.model.OpenRequest;
import com.psycare.ai.model.Result;
import com.psycare.ai.service.ConsultSessionService;
import com.psycare.ai.service.ReplyEngine;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * AI 问诊接口，路径与 psycare-server 的 {@code AiConsultController} 完全一致。
 *
 * <p>前端 {@code api/consult.ts} 调的 6 个接口一个不少：
 * <pre>
 *   GET  /                                       前端页面（本工程同源托管）
 *   POST /ai-consult/open                        幂等开启会话
 *   POST /ai-consult/{id}/close                  结束会话
 *   POST /ai-consult/{id}/clear-messages         清空消息（保留摘要）
 *   GET  /ai-consult/sessions                    会话列表
 *   GET  /ai-consult/sessions/{id}/messages      会话明细
 *   POST /ai-consult/chat                        SSE 流式对话
 * </pre>
 *
 * <p>归属标识：从 {@code Authorization: Bearer <token>} 取，没有 token 时统一为
 * {@code anonymous}。独立版没有登录态，但「会话只属于自己」这条校验保留着 ——
 * 以后接 JWT / Spring Security 时只需替换 {@link #owner(HttpServletRequest)}。
 */
@RestController
public class AiConsultController {

    private final ConsultSessionService sessionService;
    private final ReplyEngine replyEngine;
    private final ObjectMapper mapper;

    public AiConsultController(ConsultSessionService sessionService,
                               ReplyEngine replyEngine,
                               ObjectMapper mapper) {
        this.sessionService = sessionService;
        this.replyEngine = replyEngine;
        this.mapper = mapper;
    }

    /** 首页：显式映射兜底（Spring Boot 的 welcome page 也会命中 static/index.html） */
    @GetMapping("/")
    public ResponseEntity<Resource> index() {
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_HTML)
                .body(new ClassPathResource("static/index.html"));
    }

    @PostMapping("/ai-consult/open")
    public Result<Map<String, Object>> open(
            @RequestBody(required = false) OpenRequest request,
            HttpServletRequest http) {
        Long assessmentId = request == null ? null : request.getAssessmentId();
        Long alertId = request == null ? null : request.getAlertId();
        ConsultSession session = sessionService.open(owner(http), assessmentId, alertId);
        return Result.ok(Map.of("sessionId", session.getId()));
    }

    @PostMapping("/ai-consult/{sessionId}/close")
    public Result<Void> close(@PathVariable long sessionId, HttpServletRequest http) {
        sessionService.close(owner(http), sessionId);
        return Result.ok(null);
    }

    @PostMapping("/ai-consult/{sessionId}/clear-messages")
    public Result<Map<String, Object>> clearMessages(
            @PathVariable long sessionId, HttpServletRequest http) {
        int deleted = sessionService.clearMessages(owner(http), sessionId);
        return Result.ok(Map.of("deleted", deleted));
    }

    @GetMapping("/ai-consult/sessions")
    public Result<List<AiConsultVo.SessionItem>> sessions(HttpServletRequest http) {
        return Result.ok(sessionService.listSessions(owner(http)));
    }

    @GetMapping("/ai-consult/sessions/{sessionId}/messages")
    public Result<AiConsultVo.SessionDetail> messages(
            @PathVariable long sessionId, HttpServletRequest http) {
        ConsultSession session = sessionService.get(sessionId);
        if (session == null) {
            return Result.fail(404, "会话不存在");
        }
        if (!session.getOwner().equals(owner(http))) {
            return Result.fail(403, "无权访问该会话");
        }
        return Result.ok(sessionService.detail(session));
    }

    /**
     * 流式对话。
     *
     * <p>⚠️ 业务失败必须返回 <b>HTTP 200 + JSON(body.code)</b>，
     * 且 Content-Type 不能是 text/event-stream：前端 chatStream() 先看 Content-Type，
     * 不是事件流就按 Result 解出 msg 抛出去。若这里误返回事件流，
     * 用户会看到「消息发出去了但没有任何回复」，比直接报错更难排查。
     */
    @PostMapping("/ai-consult/chat")
    public void chat(@RequestBody(required = false) ChatRequest request,
                     HttpServletRequest http,
                     HttpServletResponse response) throws IOException {
        if (request == null || request.getSessionId() == null
                || request.getContent() == null || request.getContent().isBlank()) {
            writeJson(response, Result.fail(400, "请求参数不完整"));
            return;
        }
        ConsultSession session = sessionService.get(request.getSessionId());
        if (session == null) {
            writeJson(response, Result.fail(404, "会话不存在"));
            return;
        }
        if (!session.getOwner().equals(owner(http))) {
            writeJson(response, Result.fail(403, "无权访问该会话"));
            return;
        }
        if (!"OPEN".equals(session.getStatus())) {
            writeJson(response, Result.fail(400, "会话已结束"));
            return;
        }
        replyEngine.stream(session, request.getContent(), request.getReportId(), response);
    }

    private void writeJson(HttpServletResponse response, Result<?> body) throws IOException {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(mapper.writeValueAsString(body));
        response.getWriter().flush();
    }

    /**
     * 会话归属。
     *
     * <p><b>优先用 {@code X-Owner-Id}</b>，没有才退回 {@code Authorization} 里的值。
     * 顺序不能反：检测和报告都按 {@code X-Owner-Id} 归属，如果对话走 Bearer 分支，
     * 同一个浏览器在两边就是两个不同的 owner —— 助手按会话 owner 去取报告必然取不到，
     * 而且不报错，只是回答变回泛泛而谈，排查起来极费劲。
     *
     * <p>接真实鉴权时改这里：从 JWT / SecurityContext 取用户 id，并删掉匿名兜底。
     */
    private String owner(HttpServletRequest http) {
        String anon = http.getHeader("X-Owner-Id");
        if (anon != null && !anon.isBlank()) {
            return ReportStore.normalizeOwner(anon);
        }
        String header = http.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ") && header.length() > 7) {
            return header.substring(7).trim();
        }
        return "anonymous";
    }
}

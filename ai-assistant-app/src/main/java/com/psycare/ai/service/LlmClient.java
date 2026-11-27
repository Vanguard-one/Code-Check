package com.psycare.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.psycare.ai.config.AiProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容协议的极简客户端（一次补全，非流式）。
 *
 * <p>为什么不引 SDK：一个 HTTP POST 就能解决的事，引入 SDK 意味着多一套版本升级、
 * 多一份传递依赖、多一种「供应商换了还要换库」的耦合。这里只用 JDK 自带的
 * {@link HttpClient}，零依赖、零额外攻击面。
 *
 * <p><b>为什么不做流式</b>：调用方只有两个 —— 检测报告生成建议、助手对话。
 * 前者本来就是「等结果」，后者由 {@code ReplyEngine} 按帧推送、把整段文本切成 token
 * 下发就够了。上真流式要把 {@code LlmAdapter.plan()} 改成回调式，
 * 牵动 Engine、SSE 协议和前端三处，收益只是「首字快 1 秒」，不值。
 *
 * <p>失败一律抛 {@link LlmException}，由调用方决定降级 —— 这个类不吞异常，
 * 也不自己决定「失败了该说什么」。
 */
@Component
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);

    private final AiProperties props;
    private final ObjectMapper mapper;
    private final HttpClient http;

    public LlmClient(AiProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                // 部分供应商会 301 到实际域名；不跟随的话表现为「401/404 看不懂」
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    /** 没配 key 时调用方应直接走降级，不要调用 {@link #complete}。 */
    public boolean available() {
        return props.isConfigured();
    }

    /** 写进报告 / 页面上的模型名，降级时用于区分产出源。 */
    public String modelName() {
        return props.getModel();
    }

    /**
     * 一次补全，返回助手正文。
     *
     * @param system 系统提示词（人设与输出格式约束）
     * @param user   本轮输入
     * @param maxTokens 覆盖配置里的上限；传 0 用配置值
     * @throws LlmException 网络失败、非 2xx、响应结构不符
     */
    public String complete(String system, String user, int maxTokens) {
        return complete(system, user, maxTokens, props.getTimeoutSeconds());
    }

    /**
     * 同上，但可指定超时。
     *
     * <p>对话链路要单独收紧超时：检测报告可以等 20 秒（用户在看进度条），
     * 但聊天里让人干等 20 秒才蹦出一句「连不上」是无法接受的，
     * 所以对话用更短的超时，到点立刻降级到本地话术。
     */
    public String complete(String system, String user, int maxTokens, int timeoutSeconds) {
        if (!props.isConfigured()) {
            throw new LlmException("AI_NOT_CONFIGURED", "未配置模型密钥");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", props.getModel());
        body.put("messages", List.of(
                Map.of("role", "system", "content", system),
                Map.of("role", "user", "content", user)
        ));
        body.put("temperature", props.getTemperature());
        body.put("max_tokens", maxTokens > 0 ? maxTokens : props.getMaxTokens());
        // 显式关流式：默认值各家不同，写死才不会「以为拿的是整段、其实拿到半截 JSON」
        body.put("stream", false);

        String endpoint = trimTrailingSlash(props.getBaseUrl()) + "/chat/completions";
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + props.getApiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(
                            mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
        } catch (Exception e) {
            throw new LlmException("AI_BAD_REQUEST", "构造模型请求失败：" + e.getMessage());
        }

        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.http.HttpTimeoutException e) {
            throw new LlmException("AI_TIMEOUT", "模型响应超时（" + timeoutSeconds + "s）");
        } catch (Exception e) {
            // 断开 / DNS / TLS：只留归类信息，不把底层异常栈抛给上层当文案
            throw new LlmException("AI_UNAVAILABLE", "无法连接模型服务：" + e.getClass().getSimpleName());
        }

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            // 只记状态码与前 160 字，避免把 provider 返回的整段内容（可能含请求回显）写进日志
            String brief = abbreviate(response.body(), 160);
            log.warn("模型返回非 2xx: status={} body={}", response.statusCode(), brief);
            throw new LlmException("AI_HTTP_" + response.statusCode(),
                    "模型服务返回 " + response.statusCode());
        }

        try {
            JsonNode root = mapper.readTree(response.body());
            JsonNode content = root.path("choices").path(0).path("message").path("content");
            if (content.isMissingNode() || content.asText().isBlank()) {
                throw new LlmException("AI_EMPTY", "模型返回了空内容");
            }
            return content.asText();
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmException("AI_BAD_RESPONSE", "模型响应不是合法 JSON");
        }
    }

    private static String trimTrailingSlash(String s) {
        if (s == null) {
            return "";
        }
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 上游异常。{@code code} 用于日志与降级原因，不需要暴露给最终用户。 */
    public static class LlmException extends RuntimeException {
        private final String code;

        public LlmException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String getCode() {
            return code;
        }
    }
}

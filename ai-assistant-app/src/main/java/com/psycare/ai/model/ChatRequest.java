package com.psycare.ai.model;

/**
 * {@code POST /ai-consult/chat} 请求体。
 *
 * <p>{@code reportId} 是「当前正在聊的那份检测报告」，由前端在检测完成后带上。
 * 后端据此把报告摘要拼进提示词，助手才能针对具体条目回答 ——
 * 否则它只会泛泛地说「先改密钥」，说不清是哪一行。
 *
 * <p>允许为空：用户可能只是问「这工具怎么用」，那种情况下没有报告是正常的。
 */
public class ChatRequest {

    private Long sessionId;
    private String content;
    /** 当前报告 id；null / 空表示这轮没有关联报告。 */
    private String reportId;

    public Long getSessionId() {
        return sessionId;
    }

    public void setSessionId(Long sessionId) {
        this.sessionId = sessionId;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public String getReportId() {
        return reportId;
    }

    public void setReportId(String reportId) {
        this.reportId = reportId;
    }
}

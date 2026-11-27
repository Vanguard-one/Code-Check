package com.psycare.ai.model;

/** {@code POST /ai-consult/chat} 请求体：前端 chatStream() 只传这两个字段。 */
public class ChatRequest {

    private Long sessionId;
    private String content;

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
}

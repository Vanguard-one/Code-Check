package com.psycare.ai.model;

import java.util.List;

/**
 * 两个非 SSE 读取接口的返回视图（见《SSE事件协议.md》第七节）。
 *
 * <p>用 Java 17 record 定义，Jackson 直接按组件名序列化成 JSON，
 * 字段名与前端 {@code AiSessionItem} / {@code AiMessageItem} / {@code AiSessionDetail} 对齐。
 */
public final class AiConsultVo {

    private AiConsultVo() {
    }

    /** GET /ai-consult/sessions 的列表项 */
    public record SessionItem(
            long sessionId,
            String status,
            Long assessmentId,
            int messageCount,
            String lastMessage,
            String lastAt,
            String createdAt) {
    }

    /** GET /ai-consult/sessions/{id}/messages 里的消息项 */
    public record MessageItem(
            long id,
            String sender,
            String content,
            int crisisFlag,
            String finishReason,
            String createdAt) {
    }

    /** GET /ai-consult/sessions/{id}/messages 的明细 */
    public record SessionDetail(
            long sessionId,
            String status,
            String stage,
            String stageLabel,
            int stageStep,
            String summary,
            List<MessageItem> messages) {
    }
}

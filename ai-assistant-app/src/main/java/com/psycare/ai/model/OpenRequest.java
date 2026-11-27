package com.psycare.ai.model;

/**
 * {@code POST /ai-consult/open} 请求体。
 *
 * <p>assessmentId / alertId 在独立版里只做「记录与回显」，不触发测评业务；
 * 保留字段是为了让前端 openSession() 的调用形状与原系统完全一致。
 */
public class OpenRequest {

    private Long assessmentId;
    private Long alertId;

    public Long getAssessmentId() {
        return assessmentId;
    }

    public void setAssessmentId(Long assessmentId) {
        this.assessmentId = assessmentId;
    }

    public Long getAlertId() {
        return alertId;
    }

    public void setAlertId(Long alertId) {
        this.alertId = alertId;
    }
}

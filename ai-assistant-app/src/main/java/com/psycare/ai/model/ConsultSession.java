package com.psycare.ai.model;

import java.util.ArrayList;
import java.util.List;

/**
 * 内存态会话（对应原库表 {@code consult_session}）。
 *
 * <p>阶段状态在这里直接存字段，替代原系统的 Redis {@code ai:stage:{sessionId}}：
 * 独立版没有 Redis，但「阶段由服务端推进、前端只展示」这条契约不变。
 *
 * <p>{@code clearMessages()} 只清 {@code messages}，<b>保留</b> {@code summary} 与
 * {@code stage} —— 屏幕清空了，上下文摘要与引导阶段还在。
 *
 * <p>⚠️ 所有读写都通过 {@code ConsultSessionService} 并在该会话对象上同步；
 * 生产环境请换成数据库 + 分布式缓存，不要用进程内 Map。
 */
public class ConsultSession {

    private long id;
    /** 归属标识：来自 Authorization: Bearer &lt;token&gt;，无 token 时为 anonymous */
    private String owner;
    /** OPEN / CLOSED */
    private String status = "OPEN";
    private Long assessmentId;
    private Long alertId;
    /** 阶段机内部名：OPENING / CHIEF_COMPLAINT / SUMMARY_REFERRAL */
    private String stage = "OPENING";
    /** 1 ~ 3 */
    private int stageStep = 1;
    /** 早远对话摘要，会话太短时为 null */
    private String summary;
    /** yyyy-MM-dd HH:mm:ss */
    private String createdAt;
    private final List<ConsultMessage> messages = new ArrayList<>();

    public long getId() {
        return id;
    }

    public void setId(long id) {
        this.id = id;
    }

    public String getOwner() {
        return owner;
    }

    public void setOwner(String owner) {
        this.owner = owner;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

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

    public String getStage() {
        return stage;
    }

    public void setStage(String stage) {
        this.stage = stage;
    }

    public int getStageStep() {
        return stageStep;
    }

    public void setStageStep(int stageStep) {
        this.stageStep = stageStep;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }

    public List<ConsultMessage> getMessages() {
        return messages;
    }
}

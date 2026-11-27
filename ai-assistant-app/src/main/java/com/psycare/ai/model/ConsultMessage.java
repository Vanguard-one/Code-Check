package com.psycare.ai.model;

/**
 * 内存态消息（对应原库表 {@code consult_message}）。
 *
 * <p>字段与 {@code AiConsultVo.MessageItem} 一一对应，前端恢复会话时按
 * {@code sender === 'AI'} 判断角色、按 {@code crisisFlag === 1} 判断危机态，
 * 所以字段名不能改。
 */
public class ConsultMessage {

    private long id;
    /** RESIDENT / AI */
    private String sender;
    private String content;
    /** 0 / 1 */
    private int crisisFlag;
    /** DONE / INTERRUPTED / CRISIS / ERROR */
    private String finishReason;
    /** yyyy-MM-dd HH:mm:ss，前端 parseTime() 会把空格换成 T 再解析 */
    private String createdAt;

    public ConsultMessage() {
    }

    public ConsultMessage(long id, String sender, String content, int crisisFlag,
                          String finishReason, String createdAt) {
        this.id = id;
        this.sender = sender;
        this.content = content;
        this.crisisFlag = crisisFlag;
        this.finishReason = finishReason;
        this.createdAt = createdAt;
    }

    public long getId() {
        return id;
    }

    public void setId(long id) {
        this.id = id;
    }

    public String getSender() {
        return sender;
    }

    public void setSender(String sender) {
        this.sender = sender;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public int getCrisisFlag() {
        return crisisFlag;
    }

    public void setCrisisFlag(int crisisFlag) {
        this.crisisFlag = crisisFlag;
    }

    public String getFinishReason() {
        return finishReason;
    }

    public void setFinishReason(String finishReason) {
        this.finishReason = finishReason;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }
}

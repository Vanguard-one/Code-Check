package com.psycare.ai.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Mock 引擎可调参数。
 *
 * <p>默认值写在 Java 字段里而不是 {@code application.yml}：
 * 想覆盖时在项目配置里加 {@code ai-assistant.mock.*} 即可，
 * yml 里没有同名默认值，就不会出现「配置写了却被默认值盖掉」的问题。
 */
@ConfigurationProperties(prefix = "ai-assistant.mock")
public class AiAssistantProperties {

    /** 相邻两个 token 帧之间的间隔（毫秒），模拟真实 LLM 逐字输出 */
    private int tokenDelayMs = 26;

    /** {@code done} 之后到 {@code followups} 的间隔（毫秒）：建议要额外生成一次，必然晚于正文 */
    private int followupDelayMs = 900;

    /** meta 之后到第一个正文帧的间隔（毫秒）：让前端的等待态 / 慢提示有机会出现 */
    private int firstTokenDelayMs = 1200;

    /** 写进 meta.model 的模型名 */
    private String model = "repo-check-mock";

    public int getTokenDelayMs() {
        return tokenDelayMs;
    }

    public void setTokenDelayMs(int tokenDelayMs) {
        this.tokenDelayMs = tokenDelayMs;
    }

    public int getFollowupDelayMs() {
        return followupDelayMs;
    }

    public void setFollowupDelayMs(int followupDelayMs) {
        this.followupDelayMs = followupDelayMs;
    }

    public int getFirstTokenDelayMs() {
        return firstTokenDelayMs;
    }

    public void setFirstTokenDelayMs(int firstTokenDelayMs) {
        this.firstTokenDelayMs = firstTokenDelayMs;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }
}

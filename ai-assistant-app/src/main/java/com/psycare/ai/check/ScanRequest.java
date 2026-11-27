package com.psycare.ai.check;

/** 检测请求体。{@code source} 只用于报告溯源，不影响检测逻辑。 */
public class ScanRequest {

    private String repoUrl;

    /** assistant = 从 AI 小助手发起，detect = 从地址检测发起。可为空。 */
    private String source;

    public String getRepoUrl() {
        return repoUrl;
    }

    public void setRepoUrl(String repoUrl) {
        this.repoUrl = repoUrl;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }
}

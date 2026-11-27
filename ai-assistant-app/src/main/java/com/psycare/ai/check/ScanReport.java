package com.psycare.ai.check;

import java.util.ArrayList;
import java.util.List;

/**
 * 检测报告。两个入口（AI 小助手 / 地址检测）产出的都是这个结构，字段完全一致。
 *
 * <p>{@code commitSha} 是报告的「锚点」：更新跟踪时靠它判断报告是否过期，
 * 所以任何情况下都不能为空（拿不到就写 {@code unknown}，不能留 null，
 * 否则前端展示和后续 diff 都会静默出错）。
 */
public class ScanReport {

    private String id;
    private String repoUrl;
    private String owner;
    private String commitSha;
    private String branch;
    private String scannedAt;
    private int score;
    private String grade;
    private ScoreBreakdown breakdown;
    private List<Finding> findings = new ArrayList<>();
    /**
     * 一句话结论（{@link AiReview#getSummary()} 的副本）。
     *
     * <p>冗余存一份是为了让「历史报告列表」不用反序列化整个 aiReview 就能显示摘要 ——
     * 列表页一次要渲染十几条，省下的解析量比多存一个字段更划算。
     */
    private String aiSummary;
    /** 接入建议全文。{@code null} 表示这份报告生成时 AI 环节被跳过（旧报告）。 */
    private AiReview aiReview;
    private String status;
    private String errorMsg;
    private Stats stats;

    public ScanReport() {
    }

    /** 便捷方法：某人少一条风险就归到某档。分档阈值集中在这里，前端只读 grade。 */
    public static String gradeOf(int score) {
        if (score >= 85) {
            return "A";
        }
        if (score >= 70) {
            return "B";
        }
        if (score >= 50) {
            return "C";
        }
        return "D";
    }

    public static String gradeLabel(String grade) {
        return switch (grade) {
            case "A" -> "可直接接入";
            case "B" -> "小修即可";
            case "C" -> "需要改造";
            default -> "不建议直接接入";
        };
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getRepoUrl() {
        return repoUrl;
    }

    public void setRepoUrl(String repoUrl) {
        this.repoUrl = repoUrl;
    }

    public String getOwner() {
        return owner;
    }

    public void setOwner(String owner) {
        this.owner = owner;
    }

    public String getCommitSha() {
        return commitSha;
    }

    public void setCommitSha(String commitSha) {
        this.commitSha = commitSha;
    }

    public String getBranch() {
        return branch;
    }

    public void setBranch(String branch) {
        this.branch = branch;
    }

    public String getScannedAt() {
        return scannedAt;
    }

    public void setScannedAt(String scannedAt) {
        this.scannedAt = scannedAt;
    }

    public int getScore() {
        return score;
    }

    public void setScore(int score) {
        this.score = score;
    }

    public String getGrade() {
        return grade;
    }

    public void setGrade(String grade) {
        this.grade = grade;
    }

    public ScoreBreakdown getBreakdown() {
        return breakdown;
    }

    public void setBreakdown(ScoreBreakdown breakdown) {
        this.breakdown = breakdown;
    }

    public List<Finding> getFindings() {
        return findings;
    }

    public void setFindings(List<Finding> findings) {
        this.findings = findings;
    }

    public String getAiSummary() {
        return aiSummary;
    }

    public void setAiSummary(String aiSummary) {
        this.aiSummary = aiSummary;
    }

    public AiReview getAiReview() {
        return aiReview;
    }

    public void setAiReview(AiReview aiReview) {
        this.aiReview = aiReview;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getErrorMsg() {
        return errorMsg;
    }

    public void setErrorMsg(String errorMsg) {
        this.errorMsg = errorMsg;
    }

    public Stats getStats() {
        return stats;
    }

    public void setStats(Stats stats) {
        this.stats = stats;
    }

    /** 扫描规模统计，用于前端在报告头部显示「扫了多少文件花了多久」。 */
    public static class Stats {

        private int fileCount;
        private long bytes;
        private long durationMs;
        private int skippedFiles;

        public int getFileCount() {
            return fileCount;
        }

        public void setFileCount(int fileCount) {
            this.fileCount = fileCount;
        }

        public long getBytes() {
            return bytes;
        }

        public void setBytes(long bytes) {
            this.bytes = bytes;
        }

        public long getDurationMs() {
            return durationMs;
        }

        public void setDurationMs(long durationMs) {
            this.durationMs = durationMs;
        }

        public int getSkippedFiles() {
            return skippedFiles;
        }

        public void setSkippedFiles(int skippedFiles) {
            this.skippedFiles = skippedFiles;
        }
    }
}

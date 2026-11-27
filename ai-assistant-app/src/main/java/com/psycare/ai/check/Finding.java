package com.psycare.ai.check;

/**
 * 单条发现项。四个 Checker 唯一的输出结构，前端列表、评分、报告都吃它。
 *
 * <p>{@code snippet} 必须是截断后的片段（不超过 {@link #SNIPPET_LIMIT} 字符），
 * 且**绝不包含完整的密钥**：命中密钥时只保留前缀，避免报告本身变成二次泄露源。
 */
public class Finding {

    public static final int SNIPPET_LIMIT = 120;

    private String id;
    private CheckCategory category;
    private Severity severity;
    private String file;
    private Integer line;
    private String snippet;
    private String message;
    private String suggestion;

    public Finding() {
    }

    public Finding(String id, CheckCategory category, Severity severity,
                   String file, Integer line, String snippet, String message, String suggestion) {
        this.id = id;
        this.category = category;
        this.severity = severity;
        this.file = file;
        this.line = line;
        this.snippet = truncate(snippet);
        this.message = message;
        this.suggestion = suggestion;
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        String oneLine = s.replace("\r", "").replace("\n", " ").trim();
        return oneLine.length() <= SNIPPET_LIMIT ? oneLine : oneLine.substring(0, SNIPPET_LIMIT) + "…";
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public CheckCategory getCategory() {
        return category;
    }

    public void setCategory(CheckCategory category) {
        this.category = category;
    }

    public Severity getSeverity() {
        return severity;
    }

    public void setSeverity(Severity severity) {
        this.severity = severity;
    }

    public String getFile() {
        return file;
    }

    public void setFile(String file) {
        this.file = file;
    }

    public Integer getLine() {
        return line;
    }

    public void setLine(Integer line) {
        this.line = line;
    }

    public String getSnippet() {
        return snippet;
    }

    public void setSnippet(String snippet) {
        this.snippet = snippet;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public String getSuggestion() {
        return suggestion;
    }

    public void setSuggestion(String suggestion) {
        this.suggestion = suggestion;
    }
}

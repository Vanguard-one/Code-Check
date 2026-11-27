package com.psycare.ai.check;

/** 检测维度。前端类别分布图、评分扣分依据都按这个分组。 */
public enum CheckCategory {

    DOC("文档完整度"),
    DEPS("依赖与构建"),
    WINDOWS("Windows 专用脚本"),
    PATH("硬编码路径"),
    SECRET("密钥与敏感信息");

    private final String label;

    CheckCategory(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }
}

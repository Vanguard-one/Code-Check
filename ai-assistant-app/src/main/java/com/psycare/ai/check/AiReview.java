package com.psycare.ai.check;

import java.util.ArrayList;
import java.util.List;

/**
 * AI 对一份报告的接入建议。
 *
 * <p><b>它不是评分。</b>分数只来自 {@link ScoreCalculator} 的确定性规则，因为同一份代码
 * 必须每次都得同一个分；AI 只负责把「分数和风险清单」翻译成接入方看得懂的话。
 * 两者一旦混在一起（比如让模型直接给分），报告就失去了可复现性 ——
 * 而「可复现」是这类工具唯一的价值基础。
 *
 * <p>{@code mode} 必须如实标注产出源：{@code AI} 是真模型，{@code RULE} 是规则模板降级。
 * 没配 key 的环境和配了 key 的环境，报告会长得一样但内容质量不同，不标注就成了误导。
 */
public class AiReview {

    /** 四个结论档，与 {@link #verdictLabelOf(String)} 一一对应。 */
    public static final String ADOPT = "ADOPT";
    public static final String MINOR = "MINOR";
    public static final String REFACTOR = "REFACTOR";
    public static final String REJECT = "REJECT";

    /** {@code AI} | {@code RULE} */
    private String mode = "RULE";

    /** 真实模型名；{@code RULE} 时为 null。 */
    private String model;

    /** {@link #ADOPT} / {@link #MINOR} / {@link #REFACTOR} / {@link #REJECT} */
    private String verdict = REFACTOR;

    /** 结论的中文短标签，前端直接显示，不用自己维护一份映射。 */
    private String verdictLabel = "需要改造";

    /** 两三句话说清主要卡在哪。 */
    private String summary = "";

    /** 3-5 条动作建议，按优先级排序。 */
    private List<String> hints = new ArrayList<>();

    /** 生成耗时（毫秒）。AI 超时降级时，这个数字能解释「为什么是规则版」。 */
    private long elapsedMs;

    /** 降级原因（未配置密钥 / 超时 / 上游报错）。正常路径为 null。 */
    private String fallbackReason;

    public static String verdictLabelOf(String verdict) {
        if (verdict == null) {
            return "需要改造";
        }
        return switch (verdict) {
            case ADOPT -> "可以直接接入";
            case MINOR -> "小修即可接入";
            case REFACTOR -> "需要改造后再接入";
            case REJECT -> "不建议直接接入";
            default -> "需要改造";
        };
    }

    /** 按分数档推算结论。命中致命项时一律 {@link #REJECT}，与评分器的一票否决保持一致。 */
    public static String verdictOf(int score, boolean fatal) {
        if (fatal) {
            return REJECT;
        }
        if (score >= 85) {
            return ADOPT;
        }
        if (score >= 70) {
            return MINOR;
        }
        if (score >= 50) {
            return REFACTOR;
        }
        return REJECT;
    }

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getVerdict() {
        return verdict;
    }

    public void setVerdict(String verdict) {
        this.verdict = verdict;
        this.verdictLabel = verdictLabelOf(verdict);
    }

    public String getVerdictLabel() {
        return verdictLabel;
    }

    public void setVerdictLabel(String verdictLabel) {
        this.verdictLabel = verdictLabel;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public List<String> getHints() {
        return hints;
    }

    public void setHints(List<String> hints) {
        this.hints = hints == null ? new ArrayList<>() : hints;
    }

    public long getElapsedMs() {
        return elapsedMs;
    }

    public void setElapsedMs(long elapsedMs) {
        this.elapsedMs = elapsedMs;
    }

    public String getFallbackReason() {
        return fallbackReason;
    }

    public void setFallbackReason(String fallbackReason) {
        this.fallbackReason = fallbackReason;
    }
}

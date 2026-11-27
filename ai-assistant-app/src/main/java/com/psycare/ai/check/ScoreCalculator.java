package com.psycare.ai.check;

import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 把 findings 换算成可解释的分数。
 *
 * <p>扣分表按 <b>finding id 前缀</b>精确映射，而不是按 severity 泛算。
 * 泛算看起来省事，但会让「README 过薄」和「缺少依赖清单」扣一样的分，
 * 报告上解释不通 —— 接入方会问「凭什么它扣 8 分」，必须答得出。
 *
 * <p>三个硬规则：
 * <ol>
 *   <li>真密钥（{@code SEC-KEY-*}）一票否决，总分直接 0；</li>
 *   <li>每维分数下限 0，不出现负分；</li>
 *   <li>{@code *-99} 是「另有 N 条未列出」的汇总项，不参与扣分，否则同一批问题被罚两次。</li>
 * </ol>
 */
@Component
public class ScoreCalculator {

    /** Windows 脚本扣分上限，占可移植性维度的大半。 */
    private static final int WINDOWS_CAP = 15;
    /** 硬编码路径扣分上限。 */
    private static final int PATH_CAP = 10;

    public ScoreResult calculate(List<Finding> findings) {
        ScoreBreakdown b = new ScoreBreakdown();
        int doc = ScoreBreakdown.DIMENSION_MAX;
        int deps = ScoreBreakdown.DIMENSION_MAX;
        int windowsDeducted = 0;
        int pathDeducted = 0;
        int security = ScoreBreakdown.DIMENSION_MAX;
        boolean fatal = false;

        for (Finding f : findings) {
            String id = f.getId() == null ? "" : f.getId();

            // 汇总项不扣分
            if (id.endsWith("-99")) {
                continue;
            }

            if (id.startsWith("DOC-01") || id.startsWith("DOC-02")) {
                doc -= 15;
                b.deduct("DOC", 15, f.getMessage());
            } else if (id.startsWith("DOC-03")) {
                doc -= 8;
                b.deduct("DOC", 8, f.getMessage());
            } else if (id.startsWith("DOC-04")) {
                doc -= 5;
                b.deduct("DOC", 5, f.getMessage());
            } else if (id.startsWith("DEP-01")) {
                deps -= 15;
                b.deduct("DEPS", 15, f.getMessage());
            } else if (id.startsWith("DEP-02")) {
                deps -= 3;
                b.deduct("DEPS", 3, f.getMessage());
            } else if (id.startsWith("DEP-03")) {
                deps -= 5;
                b.deduct("DEPS", 5, f.getMessage());
            } else if (id.startsWith("WIN-")) {
                int points = switch (f.getSeverity()) {
                    case HIGH -> 3;
                    case MEDIUM -> 2;
                    default -> 1;
                };
                if (windowsDeducted < WINDOWS_CAP) {
                    int actual = Math.min(points, WINDOWS_CAP - windowsDeducted);
                    windowsDeducted += actual;
                    b.deduct("PORTABILITY", actual, "Windows 专用脚本：" + f.getFile());
                }
            } else if (id.startsWith("PATH-")) {
                int points = f.getSeverity() == Severity.HIGH ? 2 : 1;
                if (pathDeducted < PATH_CAP) {
                    int actual = Math.min(points, PATH_CAP - pathDeducted);
                    pathDeducted += actual;
                    b.deduct("PORTABILITY", actual, "硬编码路径：" + f.getFile());
                }
            } else if (id.startsWith("SEC-KEY")) {
                fatal = true;
                security -= 25;
                b.deduct("SECURITY", 25, "发现真实密钥，风险不可接受");
            } else if (id.startsWith("SEC-ENV")) {
                security -= 15;
                b.deduct("SECURITY", 15, ".env 已提交进仓库");
            } else if (id.startsWith("SEC-TOK")) {
                security -= 10;
                b.deduct("SECURITY", 10, "硬编码 Bearer 令牌");
            } else if (id.startsWith("SEC-PWD")) {
                security -= 5;
                b.deduct("SECURITY", 5, "硬编码口令或密钥字段");
            }
        }

        doc = clampDim(doc);
        deps = clampDim(deps);
        security = clampDim(security);
        int portability = clampDim(ScoreBreakdown.DIMENSION_MAX - windowsDeducted - pathDeducted);

        b.setDocScore(doc);
        b.setDepScore(deps);
        b.setPortabilityScore(portability);
        b.setSecurityScore(security);

        int total = fatal ? 0 : doc + deps + portability + security;
        total = clampTotal(total);
        return new ScoreResult(total, ScanReport.gradeOf(total), b, fatal);
    }

    /** 单维下限 0、上限 25。 */
    private static int clampDim(int v) {
        return Math.max(0, Math.min(v, ScoreBreakdown.DIMENSION_MAX));
    }

    /** 总分下限 0、上限 100（四维之和，不能用单维上限截断）。 */
    private static int clampTotal(int v) {
        return Math.max(0, Math.min(v, ScoreBreakdown.DIMENSION_MAX * 4));
    }

    /** 评分结果。{@code fatal} 表示命中了「一票否决」的密钥风险。 */
    public record ScoreResult(int total, String grade, ScoreBreakdown breakdown, boolean fatal) {
    }
}

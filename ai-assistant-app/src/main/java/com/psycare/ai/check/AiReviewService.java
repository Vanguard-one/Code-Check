package com.psycare.ai.check;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.psycare.ai.service.LlmClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把一份检测报告翻译成「接入建议」。
 *
 * <h3>为什么 AI 不给分</h3>
 * 分数必须可复现：同一份代码今天测 67、明天测 74，这个工具就没有任何说服力。
 * 所以分只由 {@link ScoreCalculator} 的确定性规则产出，AI 只在**规则结论之上**做两件事：
 * 把「哪几项最要命」讲成人话，以及排出改造顺序。
 *
 * <h3>为什么失败要能降级</h3>
 * 评审机上不会有人去申请 key。{@link LlmClient#available()} 为 false、调用超时、
 * 上游 5xx、模型返回的 JSON 不合法 —— 四种情况都必须产出一份**可用**的建议，
 * 而不是让整个检测报错。降级产物标注 {@code mode=RULE}，前端会显示「规则生成」，
 * 不冒充 AI 结论。
 *
 * <h3>为什么不把源码交给模型</h3>
 * 一是成本：2K token 的摘要足够判断优先级，全量源码要几十万 token；
 * 二是合规：被检测的仓库是别人的代码，把它整包发给第三方模型，
 * 本身就是这个工具要帮人避免的那类风险。
 */
@Service
public class AiReviewService {

    private static final Logger log = LoggerFactory.getLogger(AiReviewService.class);

    /** 送进模型的 finding 条数上限。报告里可能有几十条，前 8 条已按严重度排好序。 */
    private static final int MAX_TOP_FINDINGS = 8;
    private static final int MAX_HINTS = 5;
    private static final int MAX_SUMMARY_CHARS = 220;
    private static final int MAX_HINT_CHARS = 60;

    /** 模型输出的合法结论档。多一个词就说明它在自由发挥，此时以分数档为准。 */
    private static final Set<String> ALLOWED_VERDICTS = Set.of(
            AiReview.ADOPT, AiReview.MINOR, AiReview.REFACTOR, AiReview.REJECT);

    private static final String SYSTEM_PROMPT = """
            你是代码接入评审员。用户要把一个开源仓库接进自己的项目，你根据体检结果给出判断。

            只输出一个 JSON 对象，不要解释、不要 Markdown 代码块，格式：
            {"verdict":"ADOPT|MINOR|REFACTOR|REJECT","summary":"...","hints":["...","..."]}

            硬约束：
            1. verdict 由给定的 score 决定：>=85 用 ADOPT，70-84 用 MINOR，50-69 用 REFACTOR，
               <50 用 REJECT；fatal 为 true 时一律用 REJECT。
            2. summary 不超过 120 字，说清「主要卡在哪一项」，不要复述分数。
            3. hints 给 3-5 条，每条不超过 40 字，动词开头，按「先做什么」排序。
            4. 只能引用给到你的 id、文件名和数量，不要编造文件、行号或依赖。
            5. 不要建议「联系作者」「阅读文档」这类无法执行的动作。
            """;

    private final LlmClient llm;
    private final ObjectMapper mapper;

    public AiReviewService(LlmClient llm, ObjectMapper mapper) {
        this.llm = llm;
        this.mapper = mapper;
    }

    /**
     * 生成建议。永不抛异常 —— 调用方（SSE 编排）在检测已经成功的路径上，
     * 不该因为一段建议而把整次检测判成失败。
     */
    public AiReview review(ScanReport report) {
        long startedAt = System.currentTimeMillis();

        if (!llm.available()) {
            return byRule(report, "未配置模型密钥", System.currentTimeMillis() - startedAt);
        }
        try {
            AiReview review = askModel(report);
            review.setElapsedMs(System.currentTimeMillis() - startedAt);
            return review;
        } catch (Exception e) {
            log.warn("AI 建议生成失败，降级为规则版: {}", e.getMessage());
            return byRule(report, e.getMessage(), System.currentTimeMillis() - startedAt);
        }
    }

    // ------------------------------------------------------------------ 真实模型

    private AiReview askModel(ScanReport report) throws Exception {
        String raw = llm.complete(SYSTEM_PROMPT, buildPayload(report), 0);
        JsonNode node = extractJson(raw);

        AiReview review = new AiReview();
        review.setMode("AI");
        review.setModel(llm.modelName());

        /*
         * 结论档以分数为准，不以模型为准。
         *
         * 这不是不信任模型，而是防止一种危险输出：分数 62（有高危密钥），模型却说
         * 「可以直接接入」。verdict 是给人看的一句话结论，它必须和分数自洽，
         * 否则报告内部就自相矛盾，接入方会挑对自己有利的那半边信。
         */
        String expected = AiReview.verdictOf(report.getScore(), isFatal(report));
        String given = node.path("verdict").asText("").trim().toUpperCase();
        if (!expected.equals(given)) {
            log.info("模型结论 {} 与分数档 {} 不一致，按分数档为准", given, expected);
        }
        review.setVerdict(expected);

        String summary = node.path("summary").asText("").trim();
        if (summary.isEmpty()) {
            throw new IllegalStateException("模型没有给出 summary");
        }
        review.setSummary(truncate(summary, MAX_SUMMARY_CHARS));

        List<String> hints = new ArrayList<>();
        for (JsonNode h : node.path("hints")) {
            String text = h.asText("").trim();
            if (!text.isEmpty()) {
                hints.add(truncate(text, MAX_HINT_CHARS));
            }
            if (hints.size() >= MAX_HINTS) {
                break;
            }
        }
        if (hints.isEmpty()) {
            throw new IllegalStateException("模型没有给出任何 hints");
        }
        review.setHints(hints);
        return review;
    }

    /** 只送摘要：地址、分数、四维、严重度计数、前 8 条 finding。 */
    private String buildPayload(ScanReport report) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("repo", report.getRepoUrl());
        payload.put("commit", shortSha(report.getCommitSha()));
        payload.put("score", report.getScore());
        payload.put("grade", report.getGrade());
        payload.put("fatal", isFatal(report));

        ScoreBreakdown b = report.getBreakdown();
        if (b != null) {
            payload.put("dimensions", Map.of(
                    "doc", b.getDocScore(),
                    "deps", b.getDepScore(),
                    "portability", b.getPortabilityScore(),
                    "security", b.getSecurityScore()));
        }

        List<Finding> findings = report.getFindings() == null ? List.of() : report.getFindings();
        payload.put("counts", countBySeverity(findings));

        List<Map<String, Object>> top = new ArrayList<>();
        for (Finding f : findings) {
            if (top.size() >= MAX_TOP_FINDINGS) {
                break;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", f.getId());
            item.put("sev", String.valueOf(f.getSeverity()));
            item.put("file", f.getFile());
            if (f.getLine() != null) {
                item.put("line", f.getLine());
            }
            item.put("msg", f.getMessage());
            top.add(item);
        }
        payload.put("topFindings", top);
        return mapper.writeValueAsString(payload);
    }

    /** 模型偶尔会用 ```json 包裹，或前后带一句「好的，以下是分析」。取最外层花括号。 */
    private JsonNode extractJson(String raw) throws Exception {
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalStateException("模型输出里没有 JSON 对象");
        }
        return mapper.readTree(raw.substring(start, end + 1));
    }

    // ------------------------------------------------------------------ 规则降级

    /**
     * 无 key / 上游失败时的兜底建议。
     *
     * <p>不写成「AI 暂时不可用」这种废话：降级之后它仍然是用户唯一能看到的建议，
     * 所以按 finding 类别给出具体动作，质量要做到「即使知道是规则生成的也不觉得敷衍」。
     */
    private AiReview byRule(ScanReport report, String reason, long elapsedMs) {
        AiReview review = new AiReview();
        review.setMode("RULE");
        review.setFallbackReason(reason);
        review.setElapsedMs(elapsedMs);
        review.setVerdict(AiReview.verdictOf(report.getScore(), isFatal(report)));

        List<Finding> findings = report.getFindings() == null ? List.of() : report.getFindings();
        Set<String> hints = new LinkedHashSet<>();
        for (Finding f : findings) {
            String hint = hintOf(f);
            if (hint != null) {
                hints.add(hint);
            }
            if (hints.size() >= MAX_HINTS) {
                break;
            }
        }

        if (findings.isEmpty()) {
            review.setSummary("四类检查都没有命中问题：文档、依赖、跨平台可移植性与敏感信息全部通过。"
                    + "可以直接按 README 的方式拉起来联调。");
            hints.add("按 README 的启动方式跑一遍，确认端口与依赖版本符合预期");
            hints.add("补充一份对接方需要的最小配置说明（端口、外部依赖、数据目录）");
            hints.add("在 CI 里接一次同样的体检，防止后续提交把分数拉回去");
        } else {
            review.setSummary(summarize(report, findings, hints.size()));
        }

        review.setHints(new ArrayList<>(hints));
        return review;
    }

    /**
     * finding → 一句可执行的动作。
     *
     * <p>按 id 前缀映射而不是按 message 匹配：message 是给人读的，措辞随时会改；
     * id 是契约（{@code ScoreCalculator} 也靠它扣分），稳定。
     */
    private static String hintOf(Finding f) {
        String id = f.getId() == null ? "" : f.getId();
        if (id.startsWith("SEC-KEY")) {
            return "立即轮换已泄露的凭据，并用 git filter-repo 清理提交历史";
        }
        if (id.startsWith("SEC-ENV")) {
            return "把 .env 移出版本控制，仓库只保留 .env.example";
        }
        if (id.startsWith("SEC-PWD") || id.startsWith("SEC-TOK")) {
            return "把硬编码口令/令牌改为环境变量注入";
        }
        if (id.startsWith("DEP-01")) {
            return "补一份依赖清单（pom.xml / package.json / requirements.txt）";
        }
        if (id.startsWith("DEP-03")) {
            return "补启动入口：Dockerfile、compose 或 Makefile 任选其一";
        }
        if (id.startsWith("DEP-02")) {
            return "提交锁定文件，保证依赖版本可复现";
        }
        if (id.startsWith("DOC-01") || id.startsWith("DOC-02")) {
            return "补 README：用途、环境要求、启动命令、验证方式";
        }
        if (id.startsWith("DOC-03") || id.startsWith("DOC-04")) {
            return "在 README 补一节「快速开始」，给出可直接复制的命令";
        }
        if (id.startsWith("WIN-")) {
            return "把 .bat/.ps1 启动方式换成跨平台脚本，并写明 Linux 下的等价命令";
        }
        if (id.startsWith("PATH-")) {
            return "把写死的绝对路径改成配置项，给出默认值与环境变量覆盖";
        }
        return null;
    }

    /** 一句话结论：先点最重的维度，再给数量。 */
    private static String summarize(ScanReport report, List<Finding> findings, int hintCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("总分 ").append(report.getScore())
                .append("（").append(ScanReport.gradeLabel(report.getGrade())).append("），")
                .append("共 ").append(findings.size()).append(" 项问题");
        if (isFatal(report)) {
            sb.append("，其中包含必须立即处理的高危泄露。");
        } else {
            sb.append("。");
        }

        ScoreBreakdown b = report.getBreakdown();
        if (b != null) {
            int min = Math.min(Math.min(b.getDocScore(), b.getDepScore()),
                    Math.min(b.getPortabilityScore(), b.getSecurityScore()));
            if (min < ScoreBreakdown.DIMENSION_MAX) {
                sb.append("最弱的是「").append(dimensionName(b, min))
                        .append("」，只有 ").append(min).append("/25。");
            }
        }
        if (hintCount == 0) {
            sb.append("报告里没有可归纳的具体动作，建议人工过一遍完整清单。");
        }
        return sb.toString();
    }

    private static String dimensionName(ScoreBreakdown b, int min) {
        if (b.getSecurityScore() == min) {
            return "安全合规";
        }
        if (b.getDepScore() == min) {
            return "依赖与构建";
        }
        if (b.getPortabilityScore() == min) {
            return "跨平台可移植";
        }
        return "文档完整度";
    }

    // ------------------------------------------------------------------ 工具

    /** 只要出现一条 {@code SEC-KEY-*}，就是致命 —— 与评分器的一票否决保持同一判据。 */
    private static boolean isFatal(ScanReport report) {
        if (report.getFindings() == null) {
            return false;
        }
        for (Finding f : report.getFindings()) {
            if (f.getId() != null && f.getId().startsWith("SEC-KEY")) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Integer> countBySeverity(List<Finding> findings) {
        int high = 0;
        int medium = 0;
        int low = 0;
        for (Finding f : findings) {
            if (f.getSeverity() == Severity.HIGH) {
                high++;
            } else if (f.getSeverity() == Severity.MEDIUM) {
                medium++;
            } else {
                low++;
            }
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("HIGH", high);
        counts.put("MEDIUM", medium);
        counts.put("LOW", low);
        return counts;
    }

    private static String shortSha(String sha) {
        if (sha == null || sha.length() < 7) {
            return sha;
        }
        return sha.substring(0, 7);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}

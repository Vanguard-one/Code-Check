package com.psycare.ai.check;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.psycare.ai.check.checker.DocChecker;
import com.psycare.ai.check.checker.HardcodedPathChecker;
import com.psycare.ai.check.checker.SecretChecker;
import com.psycare.ai.check.checker.WindowsScriptChecker;
import com.psycare.ai.support.SseWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 检测编排器。两个入口（AI 小助手 / 地址检测）调的都是这里，没有第二套流程。
 *
 * <p>阶段顺序是硬约定，前端进度条按同样顺序渲染：
 * {@code FETCH → STRUCTURE → DOC → WINDOWS → PATH → SECRET → SCORE → AI}。
 * 改动顺序必须同步改前端 {@code SCAN_STAGES} 常量，否则进度条会错位。
 *
 * <p>异常处理原则：<b>任何失败都必须变成一帧 error，而不是让连接静默断开。</b>
 * 浏览器侧只看到"转圈然后没了"，用户完全无法判断是网络问题还是代码问题。
 */
@Service
public class ScanOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(ScanOrchestrator.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 阶段总数，与前端进度条一致。 */
    private static final int TOTAL_STAGES = 8;

    /** 逐条推给前端的发现项上限，剩下的只在最终报告里出现。 */
    private static final int LIVE_FINDING_LIMIT = 10;

    private final RepoFetchService fetchService;
    private final DocChecker docChecker;
    private final WindowsScriptChecker windowsChecker;
    private final HardcodedPathChecker pathChecker;
    private final SecretChecker secretChecker;
    private final ScoreCalculator scoreCalculator;
    private final ReportStore reportStore;
    private final AiReviewService aiReviewService;
    private final ObjectMapper mapper;

    public ScanOrchestrator(RepoFetchService fetchService,
                            DocChecker docChecker,
                            WindowsScriptChecker windowsChecker,
                            HardcodedPathChecker pathChecker,
                            SecretChecker secretChecker,
                            ScoreCalculator scoreCalculator,
                            ReportStore reportStore,
                            AiReviewService aiReviewService,
                            ObjectMapper mapper) {
        this.fetchService = fetchService;
        this.docChecker = docChecker;
        this.windowsChecker = windowsChecker;
        this.pathChecker = pathChecker;
        this.secretChecker = secretChecker;
        this.scoreCalculator = scoreCalculator;
        this.reportStore = reportStore;
        this.aiReviewService = aiReviewService;
        this.mapper = mapper;
    }

    /**
     * 执行一次完整检测，全程通过 SSE 推送进度。
     *
     * @param rawUrl 用户输入的原始地址
     * @param owner  归属标识（匿名单 UUID）
     */
    public void scan(String rawUrl, String owner, SseWriter sse) {
        long startedAt = System.currentTimeMillis();
        ScanReport report = new ScanReport();
        report.setId("rc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        report.setOwner(ReportStore.normalizeOwner(owner));
        RepoFetchService.FetchedRepo repo = null;

        try {
            RepoUrl url = RepoUrl.parse(rawUrl);
            report.setRepoUrl(url.canonical());

            send(sse, "meta", Map.of(
                    "scanId", report.getId(),
                    "repo", url.canonical(),
                    "repoName", url.getOwner() + "/" + url.getRepo()
            ));

            // ---- 1. 拉取 ----
            stage(sse, "FETCH", 1, "正在克隆仓库");
            repo = fetchService.fetch(url, msg -> stage(sse, "FETCH", 1, msg));
            report.setCommitSha(repo.commitSha());
            report.setBranch(repo.branch());

            send(sse, "meta", Map.of(
                    "scanId", report.getId(),
                    "repo", url.canonical(),
                    "repoName", url.getOwner() + "/" + url.getRepo(),
                    "commit", repo.commitSha(),
                    "branch", repo.branch()
            ));

            // ---- 2. 建立文件清单 ----
            stage(sse, "STRUCTURE", 2, "正在整理待分析文件");
            ScanContext ctx = ScanContext.load(repo.dir());
            stage(sse, "STRUCTURE", 2,
                    "共 " + ctx.files().size() + " 个文件待分析"
                            + (ctx.skippedFiles() > 0 ? "（" + ctx.skippedFiles() + " 个超出上限已跳过）" : ""));

            List<Finding> findings = new ArrayList<>();

            // ---- 3. 文档与依赖 ----
            stage(sse, "DOC", 3, "正在检查 README、依赖清单与启动脚本");
            docChecker.check(ctx, findings);

            // ---- 4. Windows 脚本 ----
            stage(sse, "WINDOWS", 4, "正在扫描 Windows 专用脚本");
            windowsChecker.check(ctx, findings);

            // ---- 5. 硬编码路径 ----
            stage(sse, "PATH", 5, "正在检测硬编码绝对路径");
            pathChecker.check(ctx, findings);

            // ---- 6. 敏感信息 ----
            stage(sse, "SECRET", 6, "正在扫描密钥与敏感信息");
            secretChecker.check(ctx, findings);

            // ---- 7. 评分 ----
            stage(sse, "SCORE", 7, "正在计算接入就绪度");
            ScoreCalculator.ScoreResult score = scoreCalculator.calculate(findings);

            // 高危优先、再按 id，前端列表直接按这个顺序渲染
            findings.sort((a, b) -> {
                int cmp = Integer.compare(severityWeight(b.getSeverity()), severityWeight(a.getSeverity()));
                return cmp != 0 ? cmp : a.getId().compareTo(b.getId());
            });

            report.setFindings(findings);
            report.setScore(score.total());
            report.setGrade(score.grade());
            report.setBreakdown(score.breakdown());
            report.setScannedAt(LocalDateTime.now().format(TS));
            report.setStatus("SUCCESS");

            ScanReport.Stats stats = new ScanReport.Stats();
            stats.setFileCount(ctx.files().size());
            stats.setBytes(ctx.totalBytes());
            stats.setSkippedFiles(ctx.skippedFiles());
            stats.setDurationMs(System.currentTimeMillis() - startedAt);
            report.setStats(stats);

            // 逐条推送，让用户在等待期间就看到结果在长出来
            int live = 0;
            for (Finding f : findings) {
                if (live >= LIVE_FINDING_LIMIT) {
                    break;
                }
                send(sse, "finding", f);
                live++;
            }

            stage(sse, "SCORE", 7, "完成，共发现 " + findings.size() + " 项");
            reportStore.save(report);

            send(sse, "done", Map.of(
                    "reportId", report.getId(),
                    "repo", report.getRepoUrl(),
                    "commit", report.getCommitSha(),
                    "branch", report.getBranch(),
                    "score", report.getScore(),
                    "grade", report.getGrade(),
                    "gradeLabel", ScanReport.gradeLabel(report.getGrade()),
                    "findingCount", findings.size(),
                    "counts", counts(findings),
                    "durationMs", stats.getDurationMs()
            ));

            /*
             * ---- 8. 接入建议 ----
             *
             * 刻意排在 done 之后：分数和风险清单此时已经推给前端、也已经落盘，
             * 用户能立刻看到结果。建议是「附加信息」，晚几秒到达不影响判断，
             * 而把它放在 done 之前会让整屏卡在「检测中」，体验差得多。
             *
             * AiReviewService 保证不抛异常（内部已降级），所以这里不需要 try ——
             * 一旦它真的漏了异常，让它冒到外层 catch 反而会掩盖「检测已成功」这个事实。
             */
            stage(sse, "AI", 8, "正在生成接入建议");
            AiReview aiReview = aiReviewService.review(report);
            report.setAiReview(aiReview);
            report.setAiSummary(aiReview.getSummary());
            reportStore.save(report);
            stage(sse, "AI", 8, "AI".equals(aiReview.getMode())
                    ? "建议已生成（" + aiReview.getModel() + "）"
                    : "建议已生成（规则版，未接入模型）");
            send(sse, "ai", aiReview);

        } catch (StreamClosedException e) {
            // 浏览器已经断开（关页面 / 刷新），此时再写任何帧都会继续抛，直接收工
            log.debug("客户端已断开，提前结束检测推送: {}", report.getId());
        } catch (IllegalArgumentException e) {
            // 用户输入问题：直接给可读提示，不算系统错误
            fail(sse, report, "INVALID_URL", e.getMessage());
        } catch (RepoFetchService.FetchException e) {
            fail(sse, report, "FETCH_FAILED", e.getMessage());
        } catch (Exception e) {
            log.error("检测执行失败: {}", rawUrl, e);
            fail(sse, report, "INTERNAL", "检测过程出错：" + e.getMessage());
        } finally {
            fetchService.release(repo);
        }
    }

    private void fail(SseWriter sse, ScanReport report, String code, String message) {
        String text = message == null ? "未知错误" : message;
        try {
            send(sse, "error", Map.of("code", code, "message", text));
        } catch (RuntimeException ignored) {
            // 流已断开，错误帧发不出去；失败记录仍然要落库，下面继续
        }
        /*
         * 已经成功落盘的报告不能被「后置步骤失败」改写成 FAILED。
         *
         * 分数、清单、done 帧在 AI 阶段之前就都发出去了，用户已经看到一份完整报告；
         * 此时若因为生成建议出错而把记录标成失败，历史里就会出现「明明看过 91 分，
         * 列表却显示检测失败」的矛盾。宁可保留原报告，把问题记在日志里。
         */
        if ("SUCCESS".equals(report.getStatus())) {
            log.warn("检测已成功，后续步骤失败但保留原报告: id={} code={} msg={}",
                    report.getId(), code, text);
            return;
        }
        try {
            report.setStatus("FAILED");
            report.setErrorMsg(text);
            report.setScannedAt(LocalDateTime.now().format(TS));
            if (report.getScore() == 0) {
                report.setGrade("D");
            }
            reportStore.save(report);
        } catch (Exception e) {
            log.warn("失败记录落库失败", e);
        }
    }

    private void stage(SseWriter sse, String stage, int index, String message) {
        send(sse, "stage", Map.of(
                "stage", stage,
                "index", index,
                "total", TOTAL_STAGES,
                "message", message == null ? "" : message
        ));
    }

    private void send(SseWriter sse, String event, Object payload) {
        try {
            sse.event(event, mapper.writeValueAsString(payload));
        } catch (IOException e) {
            // 客户端断开时写流会抛异常，此时中止后续推送即可，不需要中断整个检测
            throw new StreamClosedException(e);
        }
    }

    private static Map<String, Integer> counts(List<Finding> findings) {
        int high = 0;
        int medium = 0;
        int low = 0;
        for (Finding f : findings) {
            switch (f.getSeverity()) {
                case HIGH -> high++;
                case MEDIUM -> medium++;
                default -> low++;
            }
        }
        return Map.of("HIGH", high, "MEDIUM", medium, "LOW", low);
    }

    private static int severityWeight(Severity s) {
        return switch (s) {
            case HIGH -> 3;
            case MEDIUM -> 2;
            default -> 1;
        };
    }

    /** 客户端断开：SSE 写不进去了，直接终止本次推送。 */
    static class StreamClosedException extends RuntimeException {
        StreamClosedException(Throwable cause) {
            super(cause);
        }
    }
}

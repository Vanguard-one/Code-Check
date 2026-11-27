package com.psycare.ai.check;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.psycare.ai.model.Result;
import com.psycare.ai.support.SseWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;

/**
 * 接入体检接口。
 *
 * <p>四个端点，两个入口共用：
 * <ul>
 *   <li>{@code POST /scan} —— SSE 流式检测，AI 小助手和地址检测都打这一个；</li>
 *   <li>{@code GET /reports} —— 当前 owner 的历史报告摘要列表；</li>
 *   <li>{@code GET /reports/{id}} —— 单份报告详情；</li>
 *   <li>{@code DELETE /reports} —— 清空当前 owner 的全部历史报告（右栏「清空会话」）。</li>
 * </ul>
 *
 * <p>参数错误走 <b>HTTP 200 + body.code</b>（与项目既有约定一致），
 * 且<b>不能</b>返回 text/event-stream —— 前端先看 Content-Type，
 * 认成事件流就会把这段 JSON 当成进度事件吞掉，用户看到的是"点了没反应"。
 */
@RestController
public class ScanController {

    private final ScanOrchestrator orchestrator;
    private final ReportStore reportStore;
    private final ObjectMapper mapper;

    public ScanController(ScanOrchestrator orchestrator, ReportStore reportStore, ObjectMapper mapper) {
        this.orchestrator = orchestrator;
        this.reportStore = reportStore;
        this.mapper = mapper;
    }

    @PostMapping("/scan")
    public void scan(@RequestBody(required = false) ScanRequest request,
                     HttpServletRequest http,
                     HttpServletResponse response) throws IOException {
        if (request == null || request.getRepoUrl() == null || request.getRepoUrl().isBlank()) {
            writeJson(response, Result.fail(400, "请填写仓库地址"));
            return;
        }
        // 先校验地址，非法时直接回 JSON，不要开一个立刻报错的流
        try {
            RepoUrl.parse(request.getRepoUrl());
        } catch (IllegalArgumentException e) {
            writeJson(response, Result.fail(400, e.getMessage()));
            return;
        }

        SseWriter sse = new SseWriter(response);
        orchestrator.scan(request.getRepoUrl(), owner(http), sse);
    }

    @GetMapping("/reports")
    public Result<List<ReportStore.ReportSummary>> list(HttpServletRequest http) {
        return Result.ok(reportStore.list(owner(http)));
    }

    @GetMapping("/reports/{id}")
    public Result<ScanReport> detail(@PathVariable String id, HttpServletRequest http) {
        ScanReport report = reportStore.get(owner(http), id);
        if (report == null) {
            return Result.fail(404, "报告不存在或无权访问");
        }
        return Result.ok(report);
    }

    /**
     * 清空当前 owner 的全部历史报告。
     *
     * <p>只删自己名下的：owner 从请求头取，与列表、详情同一口径 ——
     * 否则「清空」会变成「把别人的记录也删了」的越权入口。
     *
     * <p>返回删除条数而不是布尔：前端要据此说「已删除 N 份报告」，
     * 布尔值只能给出「已清空」，用户分不清是删掉了 3 份还是本来就没有。
     */
    @DeleteMapping("/reports")
    public Result<Integer> clear(HttpServletRequest http) {
        return Result.ok(reportStore.clearOwner(owner(http)));
    }

    /** 匿名单：前端生成的 UUID。取不到就归入 anonymous，不做鉴权（见 README 的说明）。 */
    private String owner(HttpServletRequest http) {
        return ReportStore.normalizeOwner(http.getHeader("X-Owner-Id"));
    }

    private void writeJson(HttpServletResponse response, Result<?> body) throws IOException {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(mapper.writeValueAsString(body));
        response.getWriter().flush();
    }
}

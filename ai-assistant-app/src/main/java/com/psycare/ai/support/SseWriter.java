package com.psycare.ai.support;

import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;

/**
 * SSE 帧写入器。
 *
 * <p>刻意手写 {@code HttpServletResponse} 的输出，而不是用 {@code SseEmitter}：
 * 这样才能精确控制事件顺序（尤其 {@code done} 之后还要再发一帧 {@code followups}），
 * 并处理「正文自带换行」的分帧。前端 {@code chatStream()} 的 drain() 约定：
 * <ul>
 *   <li>一帧以 {@code \n\n} 结束；</li>
 *   <li>必须写 {@code event:} 字段，否则前端会把 error 的 JSON 当正文拼进气泡；</li>
 *   <li>一个事件里的多行 {@code data:} 会按 {@code \n} 重新拼接 —— 所以正文含换行时，
 *       这里必须拆成多行 {@code data:}，否则段落会连成一行。</li>
 * </ul>
 */
public class SseWriter {

    private final Writer out;

    public SseWriter(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_OK);
        // ⚠️ 必须带 text/event-stream：前端靠 Content-Type 区分「事件流」与
        //    「HTTP 200 + body.code 的业务失败 JSON」，认错就会静默无回复。
        response.setContentType("text/event-stream");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("Connection", "keep-alive");
        // 反向代理（nginx）常见缓冲，显式关掉才能逐帧到达浏览器
        response.setHeader("X-Accel-Buffering", "no");
        this.out = response.getWriter();
    }

    /** 生成一帧文本；独立成静态方法便于不开服务就能自检帧格式。 */
    public static String frame(String event, String data) {
        StringBuilder sb = new StringBuilder();
        if (event != null && !event.isEmpty()) {
            sb.append("event: ").append(event).append('\n');
        }
        String text = data == null ? "" : data;
        for (String line : text.split("\n", -1)) {
            sb.append("data: ").append(line).append('\n');
        }
        return sb.append('\n').toString();
    }

    /** 写一帧并立刻 flush —— 不 flush 就等于没有流式。 */
    public void event(String event, String data) throws IOException {
        out.write(frame(event, data));
        out.flush();
    }

    /** SSE 注释行（心跳）：前端 drain() 会跳过以 ':' 开头的行。 */
    public void comment(String text) throws IOException {
        out.write(": " + text + "\n\n");
        out.flush();
    }

    /**
     * 帧格式自检入口（不需要启动 Spring、不需要浏览器）：
     * <pre>
     *   java -cp target/classes com.psycare.ai.support.SseWriter
     * </pre>
     */
    public static void main(String[] args) {
        assertFrame("event: token\ndata: 第一行\ndata: 第二行\n\n",
                frame("token", "第一行\n第二行"), "多行 data（正文换行）");
        assertFrame("event: done\ndata: [DONE]\n\n",
                frame("done", "[DONE]"), "done 帧");
        assertFrame("event: meta\ndata: {\"stage\":\"OPENING\"}\n\n",
                frame("meta", "{\"stage\":\"OPENING\"}"), "meta 帧（JSON 不被转义成正文）");
        assertFrame("data: 旧后端裸数据\n\n",
                frame(null, "旧后端裸数据"), "无 event 字段的兼容帧");
        // 终端输出用 ASCII：Windows 中文终端默认 GBK，中文会显示成乱码
        System.out.println("SSE frame self-check PASSED: multiline-data / done / meta / no-event (4 cases)");
    }

    private static void assertFrame(String expected, String actual, String label) {
        if (!expected.equals(actual)) {
            throw new AssertionError(label + " 不匹配\n期望: " + expected.replace("\n", "\\n")
                    + "\n实际: " + actual.replace("\n", "\\n"));
        }
    }
}

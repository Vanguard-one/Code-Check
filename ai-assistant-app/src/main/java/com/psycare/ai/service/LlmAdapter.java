package com.psycare.ai.service;

import java.util.List;
import java.util.Map;

/**
 * 回复生成适配器 —— <b>后续接真实模型时唯一需要替换的地方</b>。
 *
 * <p>职责边界刻意划清楚：
 * <ul>
 *   <li>{@code LlmAdapter}（本接口的实现）：决定「这一轮说什么、走哪条路径」
 *       —— 正常回复、上游降级、输出护栏、追问建议，都是业务判定；</li>
 *   <li>{@code ReplyEngine}：只负责「按 SSE 协议把剧本发成事件」+ 落库，
 *       不掺任何业务判断。事件顺序改协议时只动 Engine；</li>
 *   <li>{@link RepoAssistantPrompt}：人设与约束的唯一来源，由 Engine 注入到 Request。</li>
 * </ul>
 *
 * <p>接真实模型时：新写一个 {@code @Component} 实现本接口（内部用 WebClient /
 * OpenAI 兼容客户端流式读取，把 {@code request.systemPrompt()} 作为 messages[0]），
 * Mock 实现加 {@code @ConditionalOnProperty} 或删掉即可。
 * 控制器、状态机、前端一行都不用改。
 */
public interface LlmAdapter {

    /** 本轮上下文（只读快照，避免适配器直接摸会话存储） */
    record Request(
            long sessionId,
            String content,
            /** 用户第几轮发言，1-based */
            int turn,
            String stage,
            /** 上一轮 AI 回复原文：服务端判定「是否已给过建议」的唯一依据 */
            String lastAiContent,
            int historySize,
            /**
             * 系统提示词全文（来自 {@link RepoAssistantPrompt}）。
             *
             * <p>由 {@link ReplyEngine} 统一注入，适配器直接把它作为 messages[0] 发出去，
             * <b>不要</b>在适配器里另写一份人设 —— 换模型时人格漂移就是这么来的。
             */
            String systemPrompt,
            /**
             * 当前检测报告的事实摘要（分数、四维、按严重度排序的问题条目）。
             *
             * <p>没有关联报告时是空串，不是 null —— 适配器拼提示词时少一处判空。
             * 内容全部来自规则引擎的落库结果，适配器只能转述，不能增补。
             */
            String reportContext) {
    }

    /** error 事件的内容：只放归类后的文案与错误码，不放上游响应体 */
    record ErrorInfo(String code, String msg, boolean retryable) {
    }

    /**
     * 本轮回复剧本。
     *
     * <p>{@code null} / 空集合都表示「这个事件整个不发」，而不是发空数据 ——
     * 协议明确：没有资料时 {@code citations} 不出现；危机 / 降级 / 转介轮次
     * {@code followups} 不出现。
     */
    record Reply(
            /** 正文分片，按序推送到 token 事件 */
            List<String> tokens,
            /** 最终落库正文（有 override 时等于 overrideText） */
            String finalText,
            /** null / INPUT / OUTPUT —— 由服务端显式下发，前端禁止自己认关键词 */
            String crisisReason,
            /** null = 正常路径 */
            ErrorInfo error,
            /** null / 空 = 不发 citations 事件 */
            List<Map<String, Object>> citations,
            /** 非 null 时发 override 事件，前端整体覆盖气泡 */
            String overrideText,
            /** 是否发 recommend 事件（判定必须发生在服务端） */
            boolean recommend,
            /** null / 空 = 不发 followups 事件 */
            List<String> followups,
            /** DONE / ERROR / CRISIS —— 写进消息的 finish_reason */
            String finishReason) {

        /** 正常路径：meta → (citations) → token* → usage → (recommend) → done → (followups) */
        public static Reply normal(List<String> tokens, String finalText,
                                   List<Map<String, Object>> citations, boolean recommend,
                                   List<String> followups) {
            return new Reply(tokens, finalText, null, null, citations, null,
                    recommend, followups, "DONE");
        }

        /** 上游降级：error → token(降级话术) → usage → done；不发 followups */
        public static Reply failed(ErrorInfo error, String degradeText, List<String> tokens) {
            return new Reply(tokens, degradeText, null, error, null, null,
                    false, null, "ERROR");
        }

        /**
         * 输出护栏路径（协议保留，当前 Mock 不触发）。
         * <ul>
         *   <li>{@code reason=OUTPUT}：模型输出被护栏拦下 → 先流出若干 token，再 crisis + override。
         *       接真实模型后用于「回复里带了不该说的东西」的兜底；</li>
         *   <li>{@code reason=INPUT}：输入侧直接短路，不调模型。本轮业务（仓库体检）
         *       没有「危机拦截」这种场景，保留它是为了不改 SSE 协议契约。</li>
         * </ul>
         * 两条路径都不生成 followups（不诱导用户继续追问被拦内容）。
         */
        public static Reply crisis(String reason, String rawText, List<String> tokens,
                                   String overrideText) {
            return new Reply(tokens, overrideText != null ? overrideText : rawText,
                    reason, null, null, overrideText, false, null, "CRISIS");
        }
    }

    /** 生成整轮剧本（Mock 实现是同步的；真实实现可在这里做一次上游调用） */
    Reply plan(Request request);

    /** 写进 meta.model */
    String modelName();
}

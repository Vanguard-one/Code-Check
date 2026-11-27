package com.psycare.ai.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 真实模型的接入参数。
 *
 * <p>这里只放「怎么连」，不放「怎么问」—— 提问模板属于业务，在
 * {@code AiReviewService} 里；人设属于产品，在 {@code prompts/} 里。
 * 三者混在一起，换供应商时会连人设一起改。
 *
 * <p><b>不配 key 就是可用状态。</b>{@link #isConfigured()} 为 false 时所有调用方
 * 自动走规则降级，不抛异常、不阻塞检测 —— 评审机上没人会去申请一个 key，
 * 零配置必须能完整跑通。
 */
@ConfigurationProperties(prefix = "ai")
public class AiProperties {

    /** 总开关。关掉后即使配了 key 也走规则降级，便于对比两种产出。 */
    private boolean enabled = true;

    /**
     * OpenAI 兼容端点，<b>要写到版本号为止</b>，代码再拼 {@code /chat/completions}。
     *
     * <p>各家常见的取值：
     * <ul>
     *   <li>DeepSeek：{@code https://api.deepseek.com/v1}</li>
     *   <li>通义（兼容模式）：{@code https://dashscope.aliyuncs.com/compatible-mode/v1}</li>
     *   <li>智谱：{@code https://open.bigmodel.cn/api/paas/v4}</li>
     *   <li>OpenAI：{@code https://api.openai.com/v1}</li>
     * </ul>
     * 不在这里「智能补全 /v1」：判错的代价是请求打到 404，而报错信息看不出是拼错还是 key 错。
     */
    private String baseUrl = "https://api.deepseek.com/v1";

    /** 模型名。默认取 DeepSeek 的对话模型，换供应商时一并改。 */
    private String model = "deepseek-chat";

    /**
     * 访问密钥。默认从环境变量 {@code REPO_CHECK_AI_KEY} 读，<b>不要写进 yml</b> ——
     * 这个仓库本身就是「检查别人有没有把密钥提交上去」的工具，自己带一个明文 key 提交
     * 会非常尴尬（而且它会被自己的 SEC-KEY 规则命中）。
     */
    private String apiKey = "";

    /** 单次调用超时。检测等不起太久，到点就降级。 */
    private int timeoutSeconds = 20;

    /** 温度。评审要稳定复现，取低值。 */
    private double temperature = 0.2;

    /** 输出上限。结构化 JSON（3-5 条建议）700 足够。 */
    private int maxTokens = 700;

    /** 有 key、且总开关打开，才算真的可用。 */
    public boolean isConfigured() {
        return enabled && !getApiKey().isBlank();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getApiKey() {
        if (apiKey != null && !apiKey.isBlank()) {
            return apiKey;
        }
        // 兜底：DeepSeek 官方 SDK 的通用变量名，本机 / CI 上通常已经配好了，
        // 没必要为了这个项目再复制一份。放在 Java 而不是 yml 的嵌套占位符里，
        // 是为了「读不到就是空」这件事一眼可见、可单测，不依赖占位符的解析细节。
        //
        // 只兜底 DEEPSEEK_API_KEY，不兜底 OPENAI_API_KEY：默认 base-url 指向 DeepSeek，
        // 拿 OpenAI 的 key 去请求 DeepSeek 只会换回一个 401，比「没配」更难排查。
        String fallback = System.getenv("DEEPSEEK_API_KEY");
        return fallback == null ? "" : fallback.trim();
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public double getTemperature() {
        return temperature;
    }

    public void setTemperature(double temperature) {
        this.temperature = temperature;
    }

    public int getMaxTokens() {
        return maxTokens;
    }

    public void setMaxTokens(int maxTokens) {
        this.maxTokens = maxTokens;
    }
}

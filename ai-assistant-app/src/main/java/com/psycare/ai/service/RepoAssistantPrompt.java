package com.psycare.ai.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * AI 小助手的**系统提示词**：从 {@code classpath:prompts/repo-assistant-system.md} 读取。
 *
 * <h3>为什么放在资源文件里，而不是 Java 常量</h3>
 * 提示词是这一版最需要反复改的东西（改语气、改优先级口径、加约束），
 * 而它天生是多行散文。写成 Java 字符串要拼 {@code +} 和 {@code \n}，
 * 改一句就得重新编译；放在 md 里可以直接读、可以直接给非开发看。
 *
 * <h3>为什么由框架注入，而不是让适配器自己拼</h3>
 * 提示词属于「产品设定」，不属于「模型接入」。若让每个 {@link LlmAdapter} 自己写，
 * 换一家模型（或加一个 fallback 模型）就会漂移出第二套人格 ——
 * 而漂移的表现是「同样的问题，换个模型口吻全变了」，不报错，只能用着用着才发现。
 * 现在 {@link ReplyEngine} 统一把 {@link #text()} 放进 {@link LlmAdapter.Request}，
 * 适配器只管把它当作 messages[0] 发出去。
 *
 * <h3>version 是内容哈希</h3>
 * 不手写 {@code v1/v2}：手写的版本号一定会忘记改。这里对正文取 SHA-256 前 8 位，
 * 它被写进每一帧 {@code meta} 事件，于是「这条回复是哪个版本的提示词产出的」
 * 可以从日志里直接对回去。
 */
@Component
public class RepoAssistantPrompt {

    private static final Logger log = LoggerFactory.getLogger(RepoAssistantPrompt.class);

    private static final String RESOURCE = "prompts/repo-assistant-system.md";

    /**
     * 读取失败时的兜底提示词。
     *
     * <p>为什么不是直接抛异常让应用起不来：提示词文件缺失属于打包失误，
     * 但它不该让整个检测工具打不开 —— 检测那半边完全不依赖 AI。
     * 用一段最小可用的设定顶着，日志里报 ERROR，行为退化成「一个只会说边界话术的助手」。
     */
    private static final String FALLBACK = """
            你是「仓库接入体检」工具的 AI 助手。你的职责是解读规则引擎给出的检测结果，
            帮助用户判断一个 Git 仓库能否接入，并说明接入前要先改什么。
            不得编造分数、问题条数或文件内容；不确定时说明报告里没有这项数据。
            只回答与仓库接入有关的话题。用纯文本回答，不要使用 Markdown 语法。
            """;

    private final String text;
    private final String version;

    public RepoAssistantPrompt() {
        String loaded = load();
        this.text = loaded;
        this.version = hash(loaded);
        log.info("AI 助手提示词已加载: {} 字, version={}", loaded.length(), version);
    }

    /** 完整系统提示词正文 */
    public String text() {
        return text;
    }

    /** 内容哈希前 8 位，写进 meta 事件用于追溯 */
    public String version() {
        return version;
    }

    private static String load() {
        ClassLoader cl = RepoAssistantPrompt.class.getClassLoader();
        try (InputStream in = cl.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                log.error("提示词文件不存在: {}，已退回内置兜底版本", RESOURCE);
                return FALLBACK;
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            log.error("提示词读取失败: {}，已退回内置兜底版本", RESOURCE, e);
            return FALLBACK;
        }
    }

    private static String hash(String content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 8);
        } catch (NoSuchAlgorithmException e) {
            // 每个 JVM 都必须实现 SHA-256，走到这里说明运行环境异常
            return "unknown";
        }
    }
}

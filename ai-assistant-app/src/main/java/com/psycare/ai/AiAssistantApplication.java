package com.psycare.ai;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Git 仓库接入体检 · 独立可运行工程入口。
 *
 * <p>拖进 IDEA 后直接运行本类（或 {@code mvn spring-boot:run}），
 * 浏览器打开 {@code http://localhost:18989/api/} 即完整页面。
 *
 * <p>工程内不含数据库、缓存、向量库：会话与消息存在 {@code ConsultSessionService}
 * 的内存 Map 里，报告落 {@code data/reports} 的 JSON 文件。
 *
 * <p>回复由 {@code ChatLlmAdapter} 调真实模型生成；没配 {@code REPO_CHECK_AI_KEY}
 * 时自动委托给 {@code MockLlmAdapter} 的本地话术，零配置也能跑通。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class AiAssistantApplication {

    public static void main(String[] args) {
        SpringApplication.run(AiAssistantApplication.class, args);
    }
}

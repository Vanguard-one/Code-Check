package com.psycare.ai;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * AI 问诊小助手 · 独立可运行工程入口。
 *
 * <p>拖进 IDEA 后直接运行本类（或 {@code mvn spring-boot:run}），
 * 浏览器打开 {@code http://localhost:18989/api/} 即是完整的 AI 问诊小助手。
 *
 * <p>工程内不含任何数据库、缓存、向量库或大模型密钥依赖：
 * 会话与消息存在 {@code ConsultSessionService} 的内存 Map 里，
 * 回复由 {@code MockLlmAdapter} 按原系统 SSE 契约生成。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class AiAssistantApplication {

    public static void main(String[] args) {
        SpringApplication.run(AiAssistantApplication.class, args);
    }
}

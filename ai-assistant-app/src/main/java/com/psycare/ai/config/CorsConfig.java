package com.psycare.ai.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 跨域配置。
 *
 * <p>本工程前后端同源（页面由 Spring Boot 自己托管），正常用不到 CORS。
 * 保留它是为了两种后续场景：
 * <ol>
 *   <li>把 {@code static/index.html} 单独用 {@code file://} 打开、指向本后端调试；</li>
 *   <li>以后把前端拆成独立的 Vite 工程（如原 psycare-web）。</li>
 * </ol>
 *
 * <p>POST + {@code Content-Type: application/json} + 可选的 Authorization 会触发
 * OPTIONS 预检，所以必须显式放行 OPTIONS 与全部请求头。
 * ⚠️ 生产环境请把 {@code allowedOriginPatterns} 收紧为具体域名。
 */
@Configuration
public class CorsConfig implements WebMvcConfigurer {

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOriginPatterns("*")
                .allowedMethods("GET", "POST", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .maxAge(3600);
    }
}

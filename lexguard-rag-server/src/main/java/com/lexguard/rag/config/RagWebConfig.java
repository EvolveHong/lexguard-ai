package com.lexguard.rag.config;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.Arrays;
import java.util.List;

/**
 * 法律 RAG 微服务 Web 层跨域（CORS）配置。
 * <p>由于前端 Vue 3 管理台（Tab 3 法律知识库）直连法律检索服务（{@code rag-server}）的 {@code /api/**} 接口，
 * 此处以最高优先级注册 {@link CorsFilter}，确保预检请求与异常响应均携带合法跨域头。
 */
@Configuration
public class RagWebConfig {

    /**
     * 注册仅针对 {@code /api/**} 对外接口生效的 CORS 过滤器（内部微服务接口 {@code /internal/**} 不开放跨域）。
     * 允许的来源通过配置项 {@code lexguard.cors.allowed-origins} 逗号分隔注入，默认放行本地 Vite 开发端口 5173。
     */
    @Bean
    public FilterRegistrationBean<CorsFilter> ragCorsFilter(Environment environment) {
        CorsConfigurationSource source = request -> {
            String uri = request.getRequestURI();
            // 仅对前端直连的 /api/** 开放跨域，内部 RPC 路径 /internal/** 不应用 CORS
            if (uri == null || !uri.startsWith("/api/")) {
                return null;
            }
            String origins = environment.getProperty(
                    "lexguard.cors.allowed-origins",
                    "http://127.0.0.1:5173,http://localhost:5173"
            );
            CorsConfiguration config = new CorsConfiguration();
            Arrays.stream(origins.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .forEach(config::addAllowedOrigin);
            config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
            config.addAllowedHeader("*");
            config.setAllowCredentials(true);
            config.setMaxAge(3600L);
            return config;
        };
        FilterRegistrationBean<CorsFilter> bean = new FilterRegistrationBean<>(new CorsFilter(source));
        // 置于过滤器链最前端，防止后续拦截器提前响应时缺失 Access-Control-Allow-Origin 头
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return bean;
    }
}

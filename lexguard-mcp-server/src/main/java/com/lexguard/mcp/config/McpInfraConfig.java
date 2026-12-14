package com.lexguard.mcp.config;

import com.lexguard.common.security.JwtTokenProvider;
import com.lexguard.mcp.tool.PoliceMcpTools;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;

@Configuration
public class McpInfraConfig {

    @Bean
    public JwtTokenProvider jwtTokenProvider(@Value("${lexguard.jwt.secret}") String secret) {
        return new JwtTokenProvider(secret, 86400L);
    }

    @Bean(name = "bizRestClient")
    public RestClient bizRestClient(@Value("${lexguard.downstream.biz-url:http://127.0.0.1:8083}") String bizUrl) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(12));
        return RestClient.builder().baseUrl(bizUrl).requestFactory(factory).build();
    }

    @Bean(name = "ragRestClient")
    public RestClient ragRestClient(@Value("${lexguard.downstream.rag-url:http://127.0.0.1:8084}") String ragUrl) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(20));
        return RestClient.builder().baseUrl(ragUrl).requestFactory(factory).build();
    }

    @Bean
    public ToolCallbackProvider policeToolCallbackProvider(PoliceMcpTools policeMcpTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(policeMcpTools)
                .build();
    }
}

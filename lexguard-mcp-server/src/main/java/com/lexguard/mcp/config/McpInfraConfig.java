package com.lexguard.mcp.config;

import com.lexguard.common.security.JwtTokenProvider;
import com.lexguard.mcp.tool.PoliceMcpTools;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class McpInfraConfig {

    @Bean
    public JwtTokenProvider jwtTokenProvider(
            @Value("${lexguard.jwt.secret}") String secret) {
        return new JwtTokenProvider(secret, 86400L);
    }

    @Bean(destroyMethod = "close")
    public Driver neo4jDriver(
            @Value("${lexguard.neo4j.uri:bolt://127.0.0.1:7687}") String uri,
            @Value("${lexguard.neo4j.username:neo4j}") String username,
            @Value("${lexguard.neo4j.password:lexguard1234}") String password) {
        return GraphDatabase.driver(uri, AuthTokens.basic(username, password));
    }

    @Bean
    public ToolCallbackProvider policeToolCallbackProvider(PoliceMcpTools policeMcpTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(policeMcpTools)
                .build();
    }
}

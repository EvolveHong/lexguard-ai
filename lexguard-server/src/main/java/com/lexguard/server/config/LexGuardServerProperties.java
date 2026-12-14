package com.lexguard.server.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Data
@Configuration
@ConfigurationProperties(prefix = "lexguard")
public class LexGuardServerProperties {

    private JwtProps jwt = new JwtProps();
    private Neo4jProps neo4j = new Neo4jProps();
    private QuotaProps quota = new QuotaProps();

    @Data
    public static class JwtProps {
        private String secret = "LexGuard-AI-2026-Dev-Jwt-Secret-Key-At-Least-32-Bytes!!";
    }

    @Data
    public static class Neo4jProps {
        private String uri = "bolt://127.0.0.1:7687";
        private String username = "neo4j";
        private String password = "lexguard1234";
    }

    @Data
    public static class QuotaProps {
        private int global = 15;
        private int manual = 5;
        private int qa = 5;
        private int leaseSeconds = 90;
        private int renewIntervalSeconds = 30;
        private int maxLeaseSeconds = 300;
    }
}

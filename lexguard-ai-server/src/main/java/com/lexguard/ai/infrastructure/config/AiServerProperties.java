package com.lexguard.ai.infrastructure.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Data
@Configuration
@ConfigurationProperties(prefix = "lexguard")
public class AiServerProperties {

    private JwtProps jwt = new JwtProps();
    private EsProps es = new EsProps();
    private LlmProps llm = new LlmProps();
    private QuotaProps quota = new QuotaProps();
    private DownstreamProps downstream = new DownstreamProps();
    private CorsProps cors = new CorsProps();

    @Data
    public static class JwtProps {
        private String secret = "LexGuard-AI-2026-Dev-Jwt-Secret-Key-At-Least-32-Bytes!!";
    }

    @Data
    public static class EsProps {
        private String uri = "http://127.0.0.1:9200";
        private boolean autoInit = true;
    }

    @Data
    public static class LlmProps {
        private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";
        private String apiKey;
        private String reasoningModel = "qwen4-35b-a3b";
        private String lightModel = "qwen-flash";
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

    @Data
    public static class DownstreamProps {
        private String bizUrl = "http://127.0.0.1:8083";
        private String ragUrl = "http://127.0.0.1:8084";
    }

    @Data
    public static class CorsProps {
        private String allowedOrigins = "http://127.0.0.1:5173,http://localhost:5173";
    }
}

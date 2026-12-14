package com.lexguard.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Data
@Configuration
@ConfigurationProperties(prefix = "lexguard.llm")
public class LexGuardLlmProperties {
    private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";
    private String apiBase = "https://dashscope.aliyuncs.com/api/v1";
    private String apiKey;
    private String reasoningModel = "qwen4-35b-a3b";
    private String lightModel = "qwen-flash";
    private String embeddingModel = "text-embedding-v4";
    private int embeddingDimensions = 1024;
    private String rerankModel = "qwen3-rerank";

    public String rerankEndpoint() {
        String base = apiBase != null && apiBase.endsWith("/")
                ? apiBase.substring(0, apiBase.length() - 1)
                : apiBase;
        return base + "/services/rerank/text-rerank/text-rerank";
    }
}

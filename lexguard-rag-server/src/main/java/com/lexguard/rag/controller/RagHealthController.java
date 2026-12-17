package com.lexguard.rag.controller;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.rag.config.LexGuardLlmProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 法律 RAG 微服务存活探针与核心模型配置回显接口。
 */
@RestController
@RequestMapping("/api/rag")
@RequiredArgsConstructor
public class RagHealthController {

    private final LexGuardLlmProperties llmProps;

    /**
     * 健康检查接口，返回服务运行状态及当前生效的 Embedding / Rerank / Rewrite 模型标识。
     */
    @GetMapping("/health")
    public ApiResponse<Map<String, Object>> health() {
        return ApiResponse.ok(Map.of(
                "service", "lexguard-rag-server",
                "status", "UP",
                "embeddingModel", llmProps.getEmbeddingModel(),
                "rerankModel", llmProps.getRerankModel(),
                "rewriteModel", llmProps.getLightModel()
        ));
    }
}

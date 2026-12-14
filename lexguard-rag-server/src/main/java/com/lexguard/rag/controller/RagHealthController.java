package com.lexguard.rag.controller;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.rag.config.LexGuardLlmProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/rag")
@RequiredArgsConstructor
public class RagHealthController {

    private final LexGuardLlmProperties llmProps;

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

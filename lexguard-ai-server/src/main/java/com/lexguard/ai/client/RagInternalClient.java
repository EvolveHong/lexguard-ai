package com.lexguard.ai.client;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.dto.RagContractDtos;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;

/**
 * 【平面一：微服务内部 RPC 客户端】供 {@code ai-server} Workflow 管线与离线评测模块确定性调用 {@code rag-server}：
 * <ul>
 *     <li>现行有效法条混合检索（BM25 + 向量 + Rerank）；</li>
 *     <li>法条引用真值反查与 {@code law_id} 绑定（零幻觉法条校验红线）；</li>
 *     <li>统一代理调用 {@code rag-server} 独占管理的 {@code text-embedding-v4} 1024 维文本向量化服务（供 ES 语义去重使用）。</li>
 * </ul>
 * 所有方法均内置网络/服务异常兜底降级，确保检索侧短暂不可用时不拖垮笔录分析主流程。
 */
@Slf4j
@Component
public class RagInternalClient {

    private final RestClient ragRestClient;

    public RagInternalClient(@Qualifier("ragRestClient") RestClient ragRestClient) {
        this.ragRestClient = ragRestClient;
    }

    /**
     * 调用 {@code rag-server} 执行现行法条混合检索。
     *
     * @param query         检索关键词或案情摘要
     * @param recentHistory 可选历史对话片段（配合 {@code enableRewrite=true} 做指代消解与查询改写）
     * @param topK          期望返回的最高相关法条条数
     * @param enableRewrite 是否启用 Query 改写增强
     * @return 包含改写链路与命中法条列表的检索追踪对象；下游异常时降级返回空结果集
     */
    public RagContractDtos.LawSearchTraceDto search(String query, List<String> recentHistory, int topK, boolean enableRewrite) {
        try {
            ApiResponse<RagContractDtos.LawSearchTraceDto> resp = ragRestClient.post()
                    .uri("/internal/rag/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(RagContractDtos.RagSearchRequest.builder()
                            .query(query)
                            .recentHistory(recentHistory == null ? List.of() : recentHistory)
                            .topK(topK)
                            .enableRewrite(enableRewrite)
                            .build())
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });
            if (resp != null && resp.data() != null) {
                return resp.data();
            }
        } catch (Exception e) {
            log.warn("RAG internal search failed: {}", e.getMessage());
        }
        return RagContractDtos.LawSearchTraceDto.builder()
                .rawQuery(query)
                .rewrittenQuery(query)
                .results(List.of())
                .build();
    }

    /**
     * 对大模型输出的法条出处执行权威反查校验，绑定现行法条库的真实 {@code law_id}、条号与官方原文。
     * <p>
     * 若下游不可用，保守降级返回 {@code verified=false, reason="RAG_UNAVAILABLE"}，绝不放行未经证实的法条引用。
     */
    public RagContractDtos.LawCitationVerifyDto verifyCitation(String legalSource, List<RagContractDtos.LawSearchHitDto> candidates) {
        try {
            ApiResponse<RagContractDtos.LawCitationVerifyDto> resp = ragRestClient.post()
                    .uri("/internal/rag/verify")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(RagContractDtos.RagVerifyRequest.builder()
                            .legalSource(legalSource)
                            .candidates(candidates)
                            .build())
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });
            if (resp != null && resp.data() != null) {
                return resp.data();
            }
        } catch (Exception e) {
            log.warn("RAG internal verify failed: {}", e.getMessage());
        }
        return RagContractDtos.LawCitationVerifyDto.builder().verified(false).reason("RAG_UNAVAILABLE").build();
    }

    /**
     * 单条文本向量化便捷封装（底层复用批量接口），空文本直接返回空向量。
     */
    public List<Float> embed(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<List<Float>> batch = embedBatch(List.of(text));
        return batch.isEmpty() ? List.of() : batch.getFirst();
    }

    /**
     * 批量请求 {@code rag-server} 获取 1024 维稠密向量（用于写入 ES {@code summary_vector} 支持语义相似度去重）。
     * <p>
     * 异常时静默返回空集合，由上层存储服务降级使用 MD5 精确指纹去重。
     */
    public List<List<Float>> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        try {
            ApiResponse<RagContractDtos.RagEmbedResponse> resp = ragRestClient.post()
                    .uri("/internal/rag/embed")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(RagContractDtos.RagEmbedRequest.builder().texts(texts).build())
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });
            if (resp != null && resp.data() != null && resp.data().getVectors() != null) {
                return resp.data().getVectors();
            }
        } catch (Exception e) {
            log.debug("RAG internal embed failed (caller may fallback to MD5): {}", e.getMessage());
        }
        return List.of();
    }
}

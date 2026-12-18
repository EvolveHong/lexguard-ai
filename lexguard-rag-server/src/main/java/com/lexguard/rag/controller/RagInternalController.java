package com.lexguard.rag.controller;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.dto.RagContractDtos;
import com.lexguard.rag.client.BailianEmbeddingClient;
import com.lexguard.rag.model.LawCitationVerifyResult;
import com.lexguard.rag.model.LawSearchHit;
import com.lexguard.rag.model.LawSearchTrace;
import com.lexguard.rag.service.LawCitationVerifier;
import com.lexguard.rag.service.LawHybridSearchService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 法规 RAG 内部微服务 RPC 接口：
 * - /search：供 {@code ai-server} Workflow (L1-W3 / L2-B) 与纯薄 MCP 网关（{@code mcp-server} {@code searchActiveLaws}）调用；
 * - /verify：供 AI 编排服务防幻觉反查校验 {@code law_id}；
 * - /embed：全平台唯一向量化入口，供 {@code ai-server} L2 矛盾语义去重与离线 Eval 语义打分调用。
 */
@RestController
@RequestMapping("/internal/rag")
@RequiredArgsConstructor
public class RagInternalController {

    private final LawHybridSearchService lawHybridSearchService;
    private final LawCitationVerifier lawCitationVerifier;
    private final BailianEmbeddingClient embeddingClient;

    /**
     * 内部法规混合检索接口：支持携带多轮对话历史与调用方直填的目标法名/条号，返回标准化跨服务检索 Trace DTO。
     */
    @PostMapping("/search")
    public ApiResponse<RagContractDtos.LawSearchTraceDto> search(@RequestBody RagContractDtos.RagSearchRequest req) {
        List<String> history = req.getRecentHistory() == null ? List.of() : req.getRecentHistory();
        int topK = req.getTopK() > 0 ? req.getTopK() : 5;
        LawSearchTrace trace = lawHybridSearchService.search(
                req.getQuery(), history, topK, req.isEnableRewrite(),
                req.getTargetLawName(), req.getTargetArticleNo()
        );
        return ApiResponse.ok(toTraceDto(trace));
    }

    /**
     * 内部法条引用防幻觉反查校验接口：在候选父条文集合中核验大模型输出的 {@code legalSource}，
     * 校验通过则回填真实 {@code parentId / version / fullText}。
     */
    @PostMapping("/verify")
    public ApiResponse<RagContractDtos.LawCitationVerifyDto> verify(@RequestBody RagContractDtos.RagVerifyRequest req) {
        List<LawSearchHit> hits = req.getCandidates() == null ? List.of()
                : req.getCandidates().stream().map(this::fromHitDto).toList();
        LawCitationVerifyResult res = lawCitationVerifier.verify(req.getLegalSource(), hits);
        return ApiResponse.ok(RagContractDtos.LawCitationVerifyDto.builder()
                .verified(res.isVerified())
                .parentId(res.getParentId())
                .lawName(res.getLawName())
                .version(res.getVersion())
                .articleNo(res.getArticleNo())
                .fullText(res.getFullText())
                .reason(res.getMatchLevel())
                .build());
    }

    /**
     * 内部统一批量向量化接口：对外收口百炼 10 条分批与 1024 维向量规格，供上游矛盾语义去重与离线评测复用。
     */
    @PostMapping("/embed")
    public ApiResponse<RagContractDtos.RagEmbedResponse> embed(@RequestBody RagContractDtos.RagEmbedRequest req) {
        List<List<Float>> vectors = embeddingClient.embedBatch(req.getTexts());
        return ApiResponse.ok(RagContractDtos.RagEmbedResponse.builder().vectors(vectors).build());
    }

    /**
     * 将本服务内部的 {@link LawSearchTrace} 领域模型转换为跨服务契约 {@link RagContractDtos.LawSearchTraceDto}。
     */
    private RagContractDtos.LawSearchTraceDto toTraceDto(LawSearchTrace t) {
        List<RagContractDtos.LawSearchHitDto> hits = t.getResults() == null ? List.of()
                : t.getResults().stream().map(h -> RagContractDtos.LawSearchHitDto.builder()
                .parentId(h.getParentId())
                .lawCode(h.getLawCode())
                .lawName(h.getLawName())
                .version(h.getVersion())
                .chapterTitle(h.getChapterTitle())
                .articleNo(h.getArticleNo())
                .effectiveDate(h.getEffectiveDate())
                .fullText(h.getFullText())
                .bm25Rank(h.getBm25Rank())
                .knnRank(h.getKnnRank())
                .rrfScore(h.getRrfScore())
                .rerankScore(h.getRerankScore())
                .build()).toList();
        return RagContractDtos.LawSearchTraceDto.builder()
                .rawQuery(t.getRawQuery())
                .queryType(t.getQueryType())
                .targetLawName(t.getTargetLawName())
                .targetArticleNo(t.getTargetArticleNo())
                .filterNote(t.getFilterNote())
                .rewrittenQuery(t.getRewrittenQuery())
                .keywords(t.getKeywords())
                .exactArticleHitCount(t.getExactArticleHitCount())
                .bm25HitCount(t.getBm25HitCount())
                .knnHitCount(t.getKnnHitCount())
                .rrfCandidateCount(t.getRrfCandidateCount())
                .rerankUsed(t.isRerankUsed())
                .costMs(t.getCostMs())
                .results(hits)
                .build();
    }

    /**
     * 将上游传入的契约命中 DTO 还原为内部 {@link LawSearchHit}，供引用校验器统一处理。
     */
    private LawSearchHit fromHitDto(RagContractDtos.LawSearchHitDto d) {
        return LawSearchHit.builder()
                .parentId(d.getParentId())
                .lawCode(d.getLawCode())
                .lawName(d.getLawName())
                .version(d.getVersion())
                .chapterTitle(d.getChapterTitle())
                .articleNo(d.getArticleNo())
                .effectiveDate(d.getEffectiveDate())
                .fullText(d.getFullText())
                .bm25Rank(d.getBm25Rank())
                .knnRank(d.getKnnRank())
                .rrfScore(d.getRrfScore())
                .rerankScore(d.getRerankScore())
                .build();
    }
}

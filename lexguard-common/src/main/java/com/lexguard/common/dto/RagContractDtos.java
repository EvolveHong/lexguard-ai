package com.lexguard.common.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * lexguard-rag-server (8084) 与上游服务（8081 Workflow / 8082 MCP）之间的纯跨服务契约 DTO。
 */
public final class RagContractDtos {

    private RagContractDtos() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LawSearchHitDto {
        private String parentId;
        private String lawCode;
        private String lawName;
        private String version;
        private String chapterTitle;
        private String articleNo;
        private String effectiveDate;
        private String fullText;
        private int bm25Rank;
        private int knnRank;
        private double rrfScore;
        private double rerankScore;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LawSearchTraceDto {
        private String rawQuery;
        private String queryType;
        private String targetLawName;
        private String targetArticleNo;
        private String filterNote;
        private String rewrittenQuery;
        private List<String> keywords;
        private int exactArticleHitCount;
        private int bm25HitCount;
        private int knnHitCount;
        private int rrfCandidateCount;
        private boolean rerankUsed;
        private long costMs;
        private List<LawSearchHitDto> results;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LawCitationVerifyDto {
        private boolean verified;
        private String parentId;
        private String lawName;
        private String version;
        private String articleNo;
        private String fullText;
        private String reason;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RagSearchRequest {
        private String query;
        private List<String> recentHistory;
        private int topK;
        private boolean enableRewrite;
        private String targetLawName;
        private String targetArticleNo;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RagVerifyRequest {
        private String legalSource;
        private List<LawSearchHitDto> candidates;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RagEmbedRequest {
        private List<String> texts;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RagEmbedResponse {
        private List<List<Float>> vectors;
    }
}

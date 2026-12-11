package com.lexguard.server.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

public final class AnalysisModels {

    private AnalysisModels() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AnalyzeTriggerRequest {
        private String inquestId;
        /** 1=自动保存(50字增量门控) 2=手动触发(全量) 3=审讯结束(全量+量裁+报告) */
        @Builder.Default
        private int triggerType = 2;
        private List<String> noteSegments;
        private String clientId;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class QcItem {
        private String resultId;
        private String qaId;
        /** 0=L0红线硬错字 1=L1语境错字 2=L1口语规范建议 3=L1法条引用纠正 */
        private int checkType;
        private String wrongText;
        private String suggestText;
        private String reason;
        private String quote;
        private int startOffset;
        private int endOffset;
        private int locateFlg;
        private String locateLevel;
        private String legalSource;
        private String verifiedLawId;
        private String verifiedLawName;
        private String verifiedArticleNo;
        /** 0=待处理 1=已采纳 2=已忽略 */
        private int status;
        private String fingerprint;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ElementCheckItem {
        private String elementCode;
        private String parentCode;
        private String parentName;
        private String elementName;
        private int isRequired;
        /** 0=未覆盖 1=部分覆盖 2=完整覆盖 */
        private int coverStatus;
        private String qaId;
        private String quote;
        private int startOffset;
        private int endOffset;
        private int locateFlg;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FactEntry {
        private String dim;
        private String value;
        private String qaId;
        private String quote;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExtractedEntity {
        private String name;
        private String type;
        private String role;
        private String idNo;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExtractedRelation {
        private String from;
        private String to;
        private String relType;
        private double confidence;
        private String qaId;
        private String quote;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FactCard {
        private String documentId;
        private String caseId;
        private String personId;
        private String personName;
        private String personIdNo;
        private String personRole;
        private String orgId;
        private String orgPath;
        private List<String> handlerIds;
        private List<FactEntry> facts;
        private List<ExtractedEntity> entities;
        private List<ExtractedRelation> relations;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ConflictItem {
        private String resultId;
        private String subType;
        private int riskLevel;
        private String summary;
        private String qaIdA;
        private String quoteA;
        private int startOffsetA;
        private int endOffsetA;
        private int locateFlgA;
        private String docIdB;
        private String qaIdB;
        private String quoteB;
        private int status;
        private String fingerprint;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SentencingResult {
        private boolean skipped;
        private String skipReason;
        private String caseSummary;
        private String completeness;
        private String suggestion;
        private String legalSource;
        private String verifiedLawId;
        private String verifiedLawName;
        private String verifiedArticleNo;
        private String verifiedFullText;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SuggestionItem {
        private String targetType;
        private String question;
        private String reason;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AnalysisReportResult {
        private boolean skipped;
        private String chapter3Timeline;
        private String chapter7NextSteps;
        private Map<String, Object> fullEightChapters;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LlmCallMetrics {
        private String stage;
        private String model;
        private boolean thinkingEnabled;
        private int promptTokens;
        private int cachedTokens;
        private int completionTokens;
        private int reasoningTokens;
        private long costMs;
        private String reasoningPreview;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DisposeRequest {
        private String documentId;
        private String resultId;
        private String fingerprint;
        /** 1=已采纳 2=已忽略 */
        private int status;
        private boolean feedbackToEval;
        private String sampleTitle;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PrintCheckRequest {
        private String inquestId;
        private List<String> noteSegments;
        private boolean forcePrint;
        private String forceRemark;
    }
}

package com.lexguard.common.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * {@code lexguard-rag-server}（法律检索服务）与上游服务（AI 编排服务 / MCP 网关）之间的纯跨服务 HTTP 契约 DTO 集合。
 * <p>
 * 覆盖三大法条知识库能力：现行有效法律法规混合检索（精确条号直查 + BM25 + KNN + RRF + Rerank）、
 * 大模型引用法条的真实性防幻觉核验，以及批量文本稠密向量化（Embedding）。
 */
public final class RagContractDtos {

    private RagContractDtos() {
    }

    /**
     * 单条命中的权威现行有效法律法规条文 DTO。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LawSearchHitDto {
        /** ES 父文档唯一 ID（对应 lg_law_parent 中的完整法条文档，如 LAW_ART82） */
        private String parentId;
        /** 法律法规统一编码 */
        private String lawCode;
        /** 法律法规规范全称（如：中华人民共和国治安管理处罚法） */
        private String lawName;
        /** 法规修订版本标识（如 2026_v1，用于区分现行与历史废止版本） */
        private String version;
        /** 所属编/章/节标题 */
        private String chapterTitle;
        /** 规范中文条文序号（如：第八十二条、第一百三十三条之一） */
        private String articleNo;
        /** 法规生效/施行日期（ISO 格式如 2026-01-01，用于三重过期过滤验证） */
        private String effectiveDate;
        /** 权威完整法条原文（由父文档索引回捞，保证无截断呈现） */
        private String fullText;
        /** BM25 关键词稀疏召回通道排名（调试观测字段，MCP 面向 LLM 返回时会被裁剪以省 Token） */
        private int bm25Rank;
        /** KNN 向量稠密召回通道排名（调试观测字段，MCP 面向 LLM 返回时会被裁剪） */
        private int knnRank;
        /** 多路召回 RRF（Reciprocal Rank Fusion）融合得分（调试观测字段，MCP 返回时会被裁剪） */
        private double rrfScore;
        /** Cross-Encoder 精排语义相关性得分（决定最终 Top-K 排序，保留返回供上游参考） */
        private double rerankScore;
    }

    /**
     * 法条检索全链路追踪与结果载荷 DTO（记录从意图路由、改写到各路召回、精排的完整诊断信息）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LawSearchTraceDto {
        /** 上游传入的原始查询语句 */
        private String rawQuery;
        /** 查询路由类型（如 ARTICLE_LOOKUP 精确条号直查、SEMANTIC 案情语义检索、BYPASSED 跳过改写） */
        private String queryType;
        /** Self-Query 识别或上游显式指定的规范法典名（不含书名号） */
        private String targetLawName;
        /** Self-Query 识别或上游显式指定的规范中文条号 */
        private String targetArticleNo;
        /** 法典范围过滤或缺失提示（如“知识库暂未收录某法典”，用于阻止大模型编造法条） */
        private String filterNote;
        /** 经 LLM 改写后的检索问句（未启用改写时与 rawQuery 保持一致） */
        private String rewrittenQuery;
        /** 从问句提取出的核心法律检索词列表 */
        private List<String> keywords;
        /** 精确条号直查通道命中的条文数 */
        private int exactArticleHitCount;
        /** BM25 稀疏检索通道命中的候选数 */
        private int bm25HitCount;
        /** KNN 向量检索通道命中的候选数 */
        private int knnHitCount;
        /** RRF 融合去重后进入精排阶段的候选条数 */
        private int rrfCandidateCount;
        /** 本次查询是否实际调用了精排模型（精排服务降级时为 false） */
        private boolean rerankUsed;
        /** rag-server 检索全流程耗时（毫秒） */
        private long costMs;
        /** 最终按相关性降序排列的权威法条命中列表 */
        private List<LawSearchHitDto> results;
    }

    /**
     * 法条引用真实性核验结果 DTO（供 AI 编排服务对大模型产出的法律依据做防幻觉后置校验）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LawCitationVerifyDto {
        /** 核验是否通过（true=权威现行法库存在且匹配；false=条文不存在、已废止或引用失真） */
        private boolean verified;
        /** 核验命中的权威法条父文档 ID（未通过时为 null） */
        private String parentId;
        /** 权威库中对应的标准法规名称 */
        private String lawName;
        /** 权威库中对应的现行版本号 */
        private String version;
        /** 权威库中对应的规范条号 */
        private String articleNo;
        /** 权威库中对应的完整法条原文（供上游回填矫正或前端浮窗展示） */
        private String fullText;
        /** 核验通过或驳回的具体原因说明 */
        private String reason;
    }

    /**
     * 调用法律检索服务 {@code /internal/rag/search} 发起现行有效法条检索的请求体。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RagSearchRequest {
        /** 法律问题、案情摘要或具体法条查询词 */
        private String query;
        /** 最近几轮对话历史（用于多轮指代消解与改写；无上下文的单次检索传空列表） */
        private List<String> recentHistory;
        /** 期望返回的 Top-K 条文数量上限（如 5） */
        private int topK;
        /** 是否开启 LLM Query 改写（对话链路通常为 true；MCP 工具直查传 false 以控制延迟） */
        private boolean enableRewrite;
        /** 可选：显式限定的目标规范法名（不含书名号，如“刑事诉讼法”），触发 Self-Query 法典过滤 */
        private String targetLawName;
        /** 可选：显式限定的目标规范中文条号（如“第二百九十二条”），触发精确条号直查 */
        private String targetArticleNo;
    }

    /**
     * 调用法律检索服务核验大模型引用法条真实性的请求体。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RagVerifyRequest {
        /** 待核验的法条出处表述（如“《治安管理处罚法》第八十二条”） */
        private String legalSource;
        /** 上游本次已召回的候选法条列表（rag-server 优先在候选集中匹配以减少额外检索开销） */
        private List<LawSearchHitDto> candidates;
    }

    /**
     * 调用法律检索服务批量计算文本稠密向量的请求体。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RagEmbedRequest {
        /** 待向量化的原始文本列表（输出向量与该列表顺序严格一一对应） */
        private List<String> texts;
    }

    /**
     * 法律检索服务批量文本向量化响应体。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RagEmbedResponse {
        /** 与请求 texts 顺序一一对应的浮点稠密向量列表 */
        private List<List<Float>> vectors;
    }
}

package com.lexguard.rag.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 法律混合检索单条命中结果模型（以完整父条文为返回粒度）。
 * <p>除携带法规身份与完整条文正文外，还保留各检索阶段（BM25 秩次、kNN 秩次、RRF 融合分、Rerank 精排分）的可观测指标，
 * 便于前端检索引擎调试台可视化分析召回与排序贡献。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LawSearchHit {
    /** 父条文唯一 ID */
    private String parentId;
    /** 法规编码 */
    private String lawCode;
    /** 法规正式名称 */
    private String lawName;
    /** 法规版本号 */
    private String version;
    /** 所属章/节标题 */
    private String chapterTitle;
    /** 条号或逻辑段标签 */
    private String articleNo;
    /** 生效日期（{@code yyyy-MM-dd}） */
    private String effectiveDate;
    /** 完整未截断的父条文原文 */
    private String fullText;
    /** BM25 词法路按 parentId 去重后的命中秩次（1 起步，0 表示该路未命中） */
    private int bm25Rank;
    /** kNN 向量路按 parentId 去重后的命中秩次（1 起步，0 表示该路未命中） */
    private int knnRank;
    /** 应用层加权 RRF 融合得分（含精确条号直查路加权 Boost） */
    private double rrfScore;
    /** qwen3-rerank 精排相关性得分（未触发或降级时为 0.0） */
    private double rerankScore;
}

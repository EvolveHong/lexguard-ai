package com.lexguard.rag.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 法律混合检索全链路可观测追踪响应（Retrieval Trace）。
 * <p>完整记录一次查询从意图分流改写、Self-Query 法典范围路由、多路召回计数、RRF 融合候选数、
 * Rerank 精排启用状态到最终耗时与 Top-K 结果的全过程，用于在线排障、离线评测与知识库检索演练台展示。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LawSearchTrace {
    /** 原始检索问句（调用方仅传目标法名/条号时由两者拼接兜底） */
    private String rawQuery;
    /**
     * 意图分流类型：
     * {@code ARTICLE_LOOKUP}（定向查法条）、
     * {@code FACT_SEARCH}（案情事实检索）、
     * {@code FALLBACK}（改写超时/异常降级）、
     * {@code BYPASSED}（调用方显式关闭改写）。
     */
    private String queryType;
    /** 抽取或调用方指定的目标法规名称（仅 {@code ARTICLE_LOOKUP} 生效） */
    private String targetLawName;
    /** 抽取或调用方指定的目标中文条号（仅 {@code ARTICLE_LOOKUP} 生效，如“第二百九十二条”） */
    private String targetArticleNo;
    /** Self-Query 确定性法典过滤说明（如命中的 law_code 列表，或“知识库暂未收录《XXX》”短路提示） */
    private String filterNote;
    /** 改写后的法言法语查询文本（用于向量检索与 BM25 扩展） */
    private String rewrittenQuery;
    /** 抽取的法律核心检索关键词（在 BM25 中以 2.0x boost 增强词法召回） */
    private List<String> keywords;
    /** Self-Query 并行精确条号直查路（{@code lg_law_parent.article_no}）命中的父条文数 */
    private int exactArticleHitCount;
    /** BM25 词法路按父条文去重后的命中数 */
    private int bm25HitCount;
    /** kNN 语义向量路按父条文去重后的命中数 */
    private int knnHitCount;
    /** RRF 融合后回表取到的有效去重父条文候选总数（上限 20） */
    private int rrfCandidateCount;
    /** 本次是否成功使用 qwen3-rerank 精排（{@code false} 表示超时/异常降级回 RRF 排序） */
    private boolean rerankUsed;
    /** 整次检索端到端总耗时（毫秒） */
    private long costMs;
    /** 最终输出的 Top-K 权威父条文命中列表 */
    private List<LawSearchHit> results;
}

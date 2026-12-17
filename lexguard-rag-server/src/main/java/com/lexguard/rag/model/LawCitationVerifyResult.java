package com.lexguard.rag.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 服务端法条引用防幻觉反查校验结果模型。
 * <p>由 {@link com.lexguard.rag.service.LawCitationVerifier} 在本次 RAG 召回的权威父块集合中反查模型引用的法条片段后返回：
 * 校验通过时回填真实 {@code parentId / version / fullText} 供业务侧落库与前端溯源高亮；未通过则剥离虚假依据。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LawCitationVerifyResult {
    /** 是否校验通过（{@code true} 表示在权威召回池中反查到真实法条依据） */
    private boolean verified;
    /** 命中权威父条文 ID（未通过时为 {@code null}） */
    private String parentId;
    /** 命中法规编码 */
    private String lawCode;
    /** 命中法规正式名称 */
    private String lawName;
    /** 命中法规版本号 */
    private String version;
    /** 命中条号 */
    private String articleNo;
    /** 权威完整父条文原文 */
    private String fullText;
    /**
     * 匹配级别：
     * {@code EXACT_SUBSTRING}（归一化子串精确命中）、
     * {@code FUZZY_ANCHOR}（条号锚定 + 滑窗编辑距离相似度 ≥ 0.72 命中）、
     * {@code NONE}（未命中，判定为疑似幻觉引用）。
     */
    private String matchLevel;
}

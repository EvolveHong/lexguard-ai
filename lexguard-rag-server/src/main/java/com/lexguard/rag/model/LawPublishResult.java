package com.lexguard.rag.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 法规版本零空窗发布执行结果摘要。
 * <p>直观反馈本次增量发布中通过 {@code articleHash} 复用旧向量的条文数、重新向量化的新增/变更条文数以及被软废止的旧版本文档数。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LawPublishResult {
    /** 本次发布的法规文档主键 ID */
    private Long docId;
    /** 法规编码 */
    private String lawCode;
    /** 发布上线的新版本号 */
    private String version;
    /** 通过 {@code articleHash} 增量比对直接复用旧版向量的条文数（0 次 Embedding API 调用） */
    private int reusedArticleCount;
    /** 新增或内容修订、重新拆分子块并调用 Embedding 接口向量化的条文数 */
    private int embeddedArticleCount;
    /** ES 中由旧版本批量软标记为 {@code DEPRECATED} 的父子文档总数 */
    private int deprecatedArticleCount;
    /** 发布完成后的最终版本状态（通常为 {@code ACTIVE}） */
    private String status;
}

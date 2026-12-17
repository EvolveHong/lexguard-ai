package com.lexguard.rag.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 法律文档上传受理与父子切片质量审计报告模型。
 * <p>在两个场景复用：
 * <ul>
 *   <li>异步上传受理返回：携带新生成的 {@code docId} 与 {@code status=PARSING}，供前端立即轮询进度；</li>
 *   <li>切片器 {@link com.lexguard.rag.service.LawParentChildSplitter} 执行输出：携带全部父子块、漏条审计列表与字符损耗率。</li>
 * </ul>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LawSplitReport {
    /** 文档版本记录主键 ID */
    private Long docId;
    /** 法规编码 */
    private String lawCode;
    /** 法规名称 */
    private String lawName;
    /** 法规版本号 */
    private String version;
    /** 最终生效的文档切片类型（{@code STATUTE} / {@code INTERPRETATION} / {@code GUIDELINE} / {@code CASE}；受理态可为 {@code AUTO}） */
    private String docType;
    /** 当前文档状态（如 {@code PARSING} / {@code DRAFT}） */
    private String status;
    /** 文档类型路由来源（{@code MANUAL} 手工指定 / {@code AI_AUTO} 模型自动分类 / {@code RULE_FALLBACK} 结构指纹降级） */
    private String classificationSource;
    /** 文档类型判定理由（用于审计与前端展示） */
    private String classificationReason;
    /** 切分产出的父条文（父逻辑块）数量 */
    private int articleCount;
    /** 切分产出的检索子块总数量 */
    private int childCount;
    /** 成文法/条文型司法解释连续序号审计检测出的疑似漏条清单（如“第5条”） */
    private List<String> missingArticleNos;
    /** 切片字符损耗率百分比（{@code (清洗原文有效字数 - 父块汇总有效字数) / 清洗原文有效字数 * 100}） */
    private double charLossRate;
    /** 切分产出的父块集合 */
    private List<LawParentChunk> parents;
    /** 切分产出的子块集合 */
    private List<LawChildChunk> children;
}

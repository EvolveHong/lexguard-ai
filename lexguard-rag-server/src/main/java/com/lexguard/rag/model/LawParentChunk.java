package com.lexguard.rag.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 法律条文父块模型（对应 Elasticsearch {@code lg_law_parent} 索引文档结构，同时作为切片器的父块输出载体）。
 * <p>保存未经截断的整条法条或完整逻辑段落原文，确保大模型与审查员看到的法律依据上下款完整、语境不割裂。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LawParentChunk {
    /** 父块唯一 ID（格式 {@code {lawCode}_{version}_ART{seq}}，同时作为 ES 文档 _id） */
    @JsonProperty("parent_id")
    private String parentId;
    /** 所属法规编码 */
    @JsonProperty("law_code")
    private String lawCode;
    /** 所属法规名称 */
    @JsonProperty("law_name")
    private String lawName;
    /** 所属法规版本号 */
    @JsonProperty("version")
    private String version;
    /** 所属编标题（如“第一编 总则”） */
    @JsonProperty("part_title")
    private String partTitle;
    /** 所属章/节或公文层级标题（如“第三章 强制措施”） */
    @JsonProperty("chapter_title")
    private String chapterTitle;
    /** 条号或逻辑段标签（如“第八十二条”、“第1段”；用于 Self-Query 精确条号直查 term 过滤） */
    @JsonProperty("article_no")
    private String articleNo;
    /** 数值化排序与漏条检测序号（主条号为整数，“之X”条以小数偏移存储） */
    @JsonProperty("article_seq")
    private double articleSeq;
    /** 条文正文 MD5 指纹，用于增量发布时判断条文是否发生实质修订 */
    @JsonProperty("article_hash")
    private String articleHash;
    /** 文档生效状态（{@code DRAFT} / {@code ACTIVE} / {@code DEPRECATED}） */
    @JsonProperty("status")
    private String status;
    /** 生效日期（{@code yyyy-MM-dd}） */
    @JsonProperty("effective_date")
    private String effectiveDate;
    /** 失效日期（{@code yyyy-MM-dd}） */
    @JsonProperty("expire_date")
    private String expireDate;
    /** 完整父条文原文（含完整款项及展平后的表格/图表语义文本） */
    @JsonProperty("full_text")
    private String fullText;
}

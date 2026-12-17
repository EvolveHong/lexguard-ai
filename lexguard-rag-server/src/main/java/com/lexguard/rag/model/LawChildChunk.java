package com.lexguard.rag.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 法律条文子检索块模型（对应 Elasticsearch {@code lg_law_child} 索引文档结构）。
 * <p>采用“父子索引（Small-to-Big）”策略：长法条拆分为多个细粒度子块并注入法名、章节与冒号引导句上下文，
 * 同时承载 BM25 词法匹配与 1024 维 kNN 向量召回；命中后通过 {@link #parentId} 回表获取完整父条文。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LawChildChunk {
    /** 子块唯一 ID（格式 {@code {parentId}_C{序号}}，同时作为 ES 文档 _id） */
    @JsonProperty("child_id")
    private String childId;
    /** 关联父条文 ID（召回后按此 ID 折叠去重并 mget 回表 {@code lg_law_parent}） */
    @JsonProperty("parent_id")
    private String parentId;
    /** 所属法规编码（用于 Self-Query 法典范围 terms 过滤与版本批处理） */
    @JsonProperty("law_code")
    private String lawCode;
    /** 所属法规名称 */
    @JsonProperty("law_name")
    private String lawName;
    /** 所属法规版本号 */
    @JsonProperty("version")
    private String version;
    /** 所属条号标签（如“第一百一十五条”） */
    @JsonProperty("article_no")
    private String articleNo;
    /** 索引状态（{@code DRAFT} / {@code ACTIVE} / {@code DEPRECATED}，检索时强制过滤 {@code ACTIVE}） */
    @JsonProperty("status")
    private String status;
    /** 生效日期字符串（{@code yyyy-MM-dd}，检索三重过滤条件之一） */
    @JsonProperty("effective_date")
    private String effectiveDate;
    /** 失效日期字符串（{@code yyyy-MM-dd}，检索三重过滤条件之一） */
    @JsonProperty("expire_date")
    private String expireDate;
    /** 注入法名/章节/引导句前缀后的检索子块文本（既作 IK BM25 分词源，也作 Embedding 输入源） */
    @JsonProperty("text")
    private String text;
    /** 1024 维稠密语义向量（由 text-embedding-v4 生成，支持 ES cosine kNN 召回） */
    @JsonProperty("embedding")
    private List<Float> embedding;
}

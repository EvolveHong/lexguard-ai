package com.lexguard.rag.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LawParentChunk {
    @JsonProperty("parent_id")
    private String parentId;
    @JsonProperty("law_code")
    private String lawCode;
    @JsonProperty("law_name")
    private String lawName;
    @JsonProperty("version")
    private String version;
    @JsonProperty("part_title")
    private String partTitle;
    @JsonProperty("chapter_title")
    private String chapterTitle;
    @JsonProperty("article_no")
    private String articleNo;
    @JsonProperty("article_seq")
    private double articleSeq;
    @JsonProperty("article_hash")
    private String articleHash;
    @JsonProperty("status")
    private String status;
    @JsonProperty("effective_date")
    private String effectiveDate;
    @JsonProperty("expire_date")
    private String expireDate;
    @JsonProperty("full_text")
    private String fullText;
}

package com.lexguard.rag.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LawChildChunk {
    @JsonProperty("child_id")
    private String childId;
    @JsonProperty("parent_id")
    private String parentId;
    @JsonProperty("law_code")
    private String lawCode;
    @JsonProperty("law_name")
    private String lawName;
    @JsonProperty("version")
    private String version;
    @JsonProperty("article_no")
    private String articleNo;
    @JsonProperty("status")
    private String status;
    @JsonProperty("effective_date")
    private String effectiveDate;
    @JsonProperty("expire_date")
    private String expireDate;
    @JsonProperty("text")
    private String text;
    @JsonProperty("embedding")
    private List<Float> embedding;
}

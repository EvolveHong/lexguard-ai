package com.lexguard.rag.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LawPublishResult {
    private Long docId;
    private String lawCode;
    private String version;
    private int reusedArticleCount;
    private int embeddedArticleCount;
    private int deprecatedArticleCount;
    private String status;
}

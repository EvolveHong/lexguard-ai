package com.lexguard.rag.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LawSplitReport {
    private Long docId;
    private String lawCode;
    private String lawName;
    private String version;
    private String docType;
    private String status;
    private String classificationSource;
    private String classificationReason;
    private int articleCount;
    private int childCount;
    private List<String> missingArticleNos;
    private double charLossRate;
    private List<LawParentChunk> parents;
    private List<LawChildChunk> children;
}

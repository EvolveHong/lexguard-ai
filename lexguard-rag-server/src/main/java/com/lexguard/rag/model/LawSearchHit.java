package com.lexguard.rag.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LawSearchHit {
    private String parentId;
    private String lawCode;
    private String lawName;
    private String version;
    private String chapterTitle;
    private String articleNo;
    private String effectiveDate;
    private String fullText;
    private int bm25Rank;
    private int knnRank;
    private double rrfScore;
    private double rerankScore;
}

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
public class LawSearchTrace {
    private String rawQuery;
    private String queryType;
    private String targetLawName;
    private String targetArticleNo;
    private String filterNote;
    private String rewrittenQuery;
    private List<String> keywords;
    private int exactArticleHitCount;
    private int bm25HitCount;
    private int knnHitCount;
    private int rrfCandidateCount;
    private boolean rerankUsed;
    private long costMs;
    private List<LawSearchHit> results;
}

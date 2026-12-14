package com.lexguard.rag.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LawCitationVerifyResult {
    private boolean verified;
    private String parentId;
    private String lawCode;
    private String lawName;
    private String version;
    private String articleNo;
    private String fullText;
    private String matchLevel;
}

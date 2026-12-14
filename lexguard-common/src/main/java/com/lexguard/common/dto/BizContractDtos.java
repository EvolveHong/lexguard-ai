package com.lexguard.common.dto;

import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.NoteQaVo;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * lexguard-biz-server (8083) 与上游服务（8081 Workflow / 8082 MCP）之间的纯跨服务契约 DTO。
 */
public final class BizContractDtos {

    private BizContractDtos() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ElementDictDto {
        private String elementCode;
        private String parentCode;
        private String parentName;
        private String elementName;
        private String recordType;
        private String caseReason;
        private Integer isRequired;
        private Integer sortNo;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TypoDictDto {
        private Long id;
        private String triggerWord;
        private String suggestWord;
        private String matchMode;
        private String conditionExpr;
        private String ruleDesc;
        private Integer enabledFlg;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class InquestContextResponse {
        private InquestContext context;
        private List<String> rawHtmlSegments;
        private List<ElementDictDto> applicableElements;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class NoteProjectRequest {
        private InquestContext context;
        private List<NoteQaVo> lines;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class NoteProjectResponse {
        private int totalChars;
        private int deltaChars;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GraphEntityDto {
        private String name;
        private String type;
        private String role;
        private String idNo;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GraphRelationDto {
        private String from;
        private String to;
        private String relType;
        private double confidence;
        private String qaId;
        private String quote;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GraphFactCardDto {
        private String documentId;
        private String caseId;
        private String personId;
        private String personName;
        private String personIdNo;
        private String personRole;
        private List<GraphEntityDto> entities;
        private List<GraphRelationDto> relations;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GraphRebuildRequest {
        private InquestContext context;
        private List<GraphFactCardDto> factCards;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PrintAuditRequest {
        private String documentId;
        private String caseId;
        private String operatorId;
        private String blockReason;
        private int forceFlag;
        private String forceRemark;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class NoteSearchRequest {
        private String keyword;
        private String caseId;
    }
}

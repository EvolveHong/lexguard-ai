package com.lexguard.common.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 服务端根据 inquestId 回填的权威审讯上下文（禁止由前端直接传入防篡改）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class InquestContext {
    private String inquestId;
    private String documentId;
    private String caseId;
    private String caseNo;
    private String caseName;
    private String caseType;
    private String caseReason;
    private String recordType;
    private String personId;
    private String personName;
    private String personIdNo;
    private String personRole;
    private int inquestNum;
    private String orgId;
    private String orgName;
    private String orgPath;
    private List<String> handlerIds;
    private boolean minor;
}

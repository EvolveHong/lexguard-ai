package com.lexguard.biz.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("lg_case_info")
public class CaseInfoEntity {
    @TableId
    private String caseId;
    private String caseNo;
    private String caseName;
    private String caseType;
    private String caseReason;
    private String orgId;
    private String orgName;
    private String orgPath;
    private String handlerIds;
    private Integer isMinor;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}

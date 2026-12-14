package com.lexguard.biz.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("lg_print_audit")
public class PrintAuditEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String documentId;
    private String caseId;
    private String operatorId;
    private String blockReason;
    private Integer forceFlag;
    private String forceRemark;
    private LocalDateTime createTime;
}

package com.lexguard.biz.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("lg_inquest_info")
public class InquestInfoEntity {
    @TableId
    private String inquestId;
    private String documentId;
    private String caseId;
    private String personId;
    private String recordType;
    private Integer inquestNum;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
    private String rawHtmlJson;
    private LocalDateTime updateTime;
}

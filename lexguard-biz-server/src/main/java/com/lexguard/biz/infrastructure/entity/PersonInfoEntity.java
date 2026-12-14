package com.lexguard.biz.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("lg_person_info")
public class PersonInfoEntity {
    @TableId
    private String personId;
    private String caseId;
    private String personName;
    private String idNo;
    private String personRole;
    private Integer inZoneStatus;
    private LocalDateTime entryTime;
    private LocalDateTime exitTime;
    private LocalDateTime createTime;
}

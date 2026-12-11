package com.lexguard.common.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@TableName("lg_law_doc")
public class LawDocEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String lawCode;
    private String lawName;
    private String version;
    private String docType;
    private String status;
    private LocalDate effectiveDate;
    private LocalDate expireDate;
    private Integer articleCount;
    private String auditMissingNos;
    private BigDecimal charLossRate;
    private LocalDateTime createTime;
    private LocalDateTime publishTime;
}

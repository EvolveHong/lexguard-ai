package com.lexguard.common.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@TableName("lg_law_parent")
public class LawParentEntity {
    @TableId
    private String parentId;
    private String lawCode;
    private String lawName;
    private String version;
    private String partTitle;
    private String chapterTitle;
    private String articleNo;
    private Double articleSeq;
    private String articleHash;
    private String status;
    private LocalDate effectiveDate;
    private LocalDate expireDate;
    private String fullText;
    private LocalDateTime createTime;
}

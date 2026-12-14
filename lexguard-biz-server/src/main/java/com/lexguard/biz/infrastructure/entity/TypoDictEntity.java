package com.lexguard.biz.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("lg_typo_dict")
public class TypoDictEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String triggerWord;
    private String suggestWord;
    private String matchMode;
    private String conditionExpr;
    private String ruleDesc;
    private Integer enabledFlg;
    private LocalDateTime updateTime;
}

package com.lexguard.biz.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("lg_element_dict")
public class ElementDictEntity {
    @TableId
    private String elementCode;
    private String parentCode;
    private String parentName;
    private String elementName;
    private String recordType;
    private String caseReason;
    private Integer isRequired;
    private Integer sortNo;
}

package com.lexguard.biz.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 审讯笔录六要素规范字典实体，对应业务中台独占的 MySQL 表 {@code lg_element_dict}。
 *
 * <p>核心职责：定义不同笔录类型与案由下需要核查的“时间、地点、人物、起因、经过、结果”等明细要素及必备级别，
 * 由 {@code InquestBizService} 按笔录元数据动态过滤后下发给 8081 Workflow 引擎进行要素完备性审查。
 */
@Data
@TableName("lg_element_dict")
public class ElementDictEntity {
    /** 要素明细编码（主键，如 {@code ELEM_TIME_START}） */
    @TableId
    private String elementCode;
    /** 所属一级大类编码（如 {@code TIME}、{@code PLACE} 等六要素大类代码） */
    private String parentCode;
    /** 所属一级大类中文名称（如“时间要素”“地点要素”） */
    private String parentName;
    /** 要素明细名称（如“案发具体时间”“赌资数额及去向”） */
    private String elementName;
    /** 适用的笔录类型（如“讯问笔录”“询问笔录”）；为 {@code null} 或空串时表示全笔录类型通用 */
    private String recordType;
    /** 适用的案由（如“赌博”“盗窃”）；为 {@code null} 或空串时表示全案由通用 */
    private String caseReason;
    /** 是否必备要素：{@code 1}=必备（缺失将影响质检/打印拦截判定），{@code 0}=次要/参考要素 */
    private Integer isRequired;
    /** 展示与审查排序号（升序排列） */
    private Integer sortNo;
}

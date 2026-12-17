package com.lexguard.biz.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 涉案人员及办案区出入状态实体，对应业务中台独占的 MySQL 表 {@code lg_person_info}。
 *
 * <p>核心职责：记录案件下嫌疑人、证人、被害人等实名身份信息及办案区在区状态，
 * 供办案区合规核查（ABAC 校验 + 证件脱敏）和 Neo4j L1 实名实体对齐使用。
 *
 * <p>安全不变式：{@code idNo} 为数据库存储的明文身份证号，所有面向外部接口、前端、MCP 或图谱属性的返回与写入
 * 均须经 {@code PiiMaskUtil.maskIdNo} 脱敏或 {@code PiiMaskUtil.md5Hex} 哈希处理，严禁明文外泄。
 */
@Data
@TableName("lg_person_info")
public class PersonInfoEntity {
    /** 涉案人员主键 ID（如 {@code PER_001}） */
    @TableId
    private String personId;
    /** 所属案件 ID，关联 {@code lg_case_info.case_id} */
    private String caseId;
    /** 涉案人员实名姓名 */
    private String personName;
    /** 身份证号（库内明文，供 L1 跨案实名哈希对齐；对外返回必须脱敏） */
    private String idNo;
    /** 涉案角色（如“嫌疑人”“证人”“被害人”） */
    private String personRole;
    /** 办案区在区状态：{@code 0}=未入区（存在未入区审讯风险告警），{@code 1}=在办案区，{@code 2}=已出区 */
    private Integer inZoneStatus;
    /** 进入办案区登记时间（未入区时为空） */
    private LocalDateTime entryTime;
    /** 离开办案区登记时间（未出区时为空） */
    private LocalDateTime exitTime;
    /** 人员记录创建时间 */
    private LocalDateTime createTime;
}

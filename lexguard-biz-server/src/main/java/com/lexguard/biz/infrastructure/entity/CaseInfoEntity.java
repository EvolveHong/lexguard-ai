package com.lexguard.biz.infrastructure.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 案件基础信息实体，对应业务中台独占的 MySQL 表 {@code lg_case_info}。
 *
 * <p>核心职责：作为案件主数据及 ABAC 数据权限的权威数据源（Source of Truth），
 * 供 {@code InquestBizService}、{@code NoteEsService} 与 {@code CaseGraphService}
 * 在组装权威上下文、执行实时权限校验及向 ES/Neo4j 投影权限标签时读取。
 */
@Data
@TableName("lg_case_info")
public class CaseInfoEntity {
    /** 案件业务主键（如 {@code C001}） */
    @TableId
    private String caseId;
    /** 公安业务系统正式受立案编号（如 {@code A330102202607150001}） */
    private String caseNo;
    /** 案件名称（如“张某城东棋牌室组织赌博案”） */
    private String caseName;
    /** 案件性质/类型（如“刑事案件”“行政案件”） */
    private String caseType;
    /** 案由/涉嫌罪名或违法行为（如“赌博”“盗窃”），用于匹配对应六要素字典 */
    private String caseReason;
    /** 主办办案单位编码（如 {@code ORG_CHENGDONG}），基层民警 ABAC 校验的核心比对字段 */
    private String orgId;
    /** 主办办案单位名称（如“城东派出所”） */
    private String orgName;
    /** 行政层级组织路径前缀（如 {@code 3301/330102}），供市局法制审核员按前缀（如 {@code 3301/}）跨所审查 */
    private String orgPath;
    /** 主办/协办民警警号列表的 JSON 数组字符串（如 {@code ["P10086","P10087"]}），用于校验办案人归属 */
    private String handlerIds;
    /** 是否涉及未成年人标识：{@code 1}=是（触发未成年人特殊合规校验），{@code 0}=否 */
    private Integer isMinor;
    /** 案件记录创建时间 */
    private LocalDateTime createTime;
    /** 案件记录最后更新时间 */
    private LocalDateTime updateTime;
}

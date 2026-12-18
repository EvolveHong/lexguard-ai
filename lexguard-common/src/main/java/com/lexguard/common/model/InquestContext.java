package com.lexguard.common.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 服务端根据 {@code inquestId} 从权威业务库（{@code lexguard-biz-server} 业务中台）回填的审讯上下文。
 * <p>
 * 安全与架构不变式：
 * <ul>
 *   <li>禁止由前端直接透传案件、人员或办案单位字段，所有关键属性必须由服务端按 {@code inquestId} 回填以防篡改越权；</li>
 *   <li>作为 {@code ai-server} 审讯质检工作流、{@code biz-server} 笔录 ES 投影与 Neo4j 图谱重建的统一上下文载体。</li>
 * </ul>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class InquestContext {
    /** 审讯活动主键 ID（业务回填唯一入口键） */
    private String inquestId;
    /** 当前审讯对应的笔录文书 ID */
    private String documentId;
    /** 所属案件主键 ID（如 C001） */
    private String caseId;
    /** 执法办案系统正式案件编号 */
    private String caseNo;
    /** 案件名称 */
    private String caseName;
    /** 案件性质/类型（如刑事案件、行政案件） */
    private String caseType;
    /** 案由（如赌博、盗窃等，与 recordType 共同决定适用的审讯要素字典） */
    private String caseReason;
    /** 笔录类型（如讯问笔录、询问笔录，决定审讯规范与要素匹配规则） */
    private String recordType;
    /** 被讯问/询问人主键 ID */
    private String personId;
    /** 被讯问/询问人姓名 */
    private String personName;
    /** 被讯问/询问人身份证号（落日志或写入图谱前必须经 PiiMaskUtil 脱敏/摘要化） */
    private String personIdNo;
    /** 涉案人员角色（如犯罪嫌疑人、违法行为人、证人、被害人） */
    private String personRole;
    /** 针对该涉案人的审讯次序（如 1 表示第一次讯问，用于串联历次供述比对） */
    private int inquestNum;
    /** 办案单位 ID（用于基层民警 ABAC 同单位校验） */
    private String orgId;
    /** 办案单位名称（如城东派出所） */
    private String orgName;
    /** 办案单位层级路径（如 3301/330102，用于市局法制审核员按前缀匹配管辖案件） */
    private String orgPath;
    /** 主办/协办民警警号列表（用于基层办案民警 ABAC 案件归属校验） */
    private List<String> handlerIds;
    /** 被讯问/询问人是否未成年人（为 true 时触发法定代理人到场等未成年人保护质检规则） */
    private boolean minor;
}

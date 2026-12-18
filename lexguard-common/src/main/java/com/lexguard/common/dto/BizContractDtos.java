package com.lexguard.common.dto;

import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.NoteQaVo;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * {@code lexguard-biz-server}（业务中台）与上游服务（AI 编排服务 / MCP 网关）之间的纯跨服务 HTTP 契约 DTO 集合。
 * <p>
 * 设计不变式：本类所有内部 DTO 均为纯传输对象，不绑定任何数据库/ES/Neo4j 存储注解，
 * 以隔离业务数据中台的持久化模型与跨服务调用协议。
 */
public final class BizContractDtos {

    private BizContractDtos() {
    }

    /**
     * 审讯要素字典条目（按笔录类型与案由匹配，定义本次审讯必须/建议查清的法定事实要素）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ElementDictDto {
        /** 审讯要素唯一编码（叶子节点编码） */
        private String elementCode;
        /** 所属一级分类编码（用于要素树分组展示） */
        private String parentCode;
        /** 所属一级分类名称（如：基本案情、涉案财物、法定程序） */
        private String parentName;
        /** 具体审讯要素名称（展示与大模型要素完整性核查的核心条目） */
        private String elementName;
        /** 适用笔录类型（如：讯问笔录、询问笔录；通配值可覆盖全部类型） */
        private String recordType;
        /** 适用案由（如：赌博、盗窃；用于限定该案由专属要素） */
        private String caseReason;
        /** 是否必查要素标志（1=必查，缺失触发质检告警；0=选查） */
        private Integer isRequired;
        /** 同组内排序号（升序展示与核查） */
        private Integer sortNo;
    }

    /**
     * 错别字与执法规范用语规则字典条目（供 {@code ai-server} 规则引擎高速扫描笔录文本）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TypoDictDto {
        /** 字典规则主键 ID */
        private Long id;
        /** 待检测的错误词或不规范用语（如“赌咨”） */
        private String triggerWord;
        /** 建议修正后的标准法律/汉字用语（如“赌资”） */
        private String suggestWord;
        /** 匹配模式（如精确子串匹配、正则匹配或条件触发模式） */
        private String matchMode;
        /** 附加生效条件表达式（可选，用于限定特定语境下触发以降低误报） */
        private String conditionExpr;
        /** 规则说明（向民警解释该规范纠错的执法依据或原因） */
        private String ruleDesc;
        /** 规则启用标志（1=启用生效；0=停用忽略） */
        private Integer enabledFlg;
    }

    /**
     * 业务中台按 {@code inquestId} 权威回填返回的审讯全量上下文响应。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class InquestContextResponse {
        /** 权威审讯上下文（案件、涉案人、办案单位及办案民警清单） */
        private InquestContext context;
        /** 笔录原始富文本 HTML 段落列表（由 NoteHtmlParser 统一归一化为 NoteQaVo） */
        private List<String> rawHtmlSegments;
        /** 按当前案由与笔录类型匹配出的适用审讯要素字典列表 */
        private List<ElementDictDto> applicableElements;
    }

    /**
     * 前端向业务中台权威保存审讯笔录的请求体（归属基础业务写操作，带 ABAC 权限校验）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class InquestSaveRequest {
        /** 笔录原始富文本 HTML 段落列表（全量覆盖持久化至 MySQL lg_inquest_info.raw_html_json） */
        private List<String> noteSegments;
        /** 保存触发意图：0=静默落盘（仅写MySQL+ES，不触发AI重算，如采纳错字替换），1=自动保存（增量门控分析），2=手动保存全量分析，3=结束审讯并保存（置 end_time 并触发量裁/报告） */
        @Builder.Default
        private int triggerType = 1;
        /** 可选显式 SSE 订阅会话 ID（为空时 ai-server 自动推送至常驻笔录频道） */
        private String clientId;
    }

    /**
     * 业务中台保存审讯笔录落库（MySQL + 本地 ES 投影 + 投递异步分析事件）后的回执响应。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class InquestSaveResponse {
        /** 审讯场次主键 ID */
        private String inquestId;
        /** 笔录文书唯一编号 */
        private String documentId;
        /** 所属案件 ID */
        private String caseId;
        /** MySQL 权威持久化是否成功 */
        private boolean saved;
        /** 异步分析领域事件是否成功投递至事件流（即使为 false 也不影响笔录已安全落库） */
        private boolean eventPublished;
        /** 本次投递的领域事件编号 */
        private String eventId;
        /** 本次保存清洗后的笔录总字符数 */
        private int totalChars;
        /** 相比上次投影的字符净变化量 */
        private int deltaChars;
        /** 服务端最新落盘时间（ISO 字符串） */
        private String updateTime;
        /** 后端权威清洗后的问答行列表（供前端立即刷新高亮原文视图） */
        private List<NoteQaVo> parsedLines;
    }

    /**
     * 笔录问答行投影入 ES 后的字数统计响应（供 biz-server 本地保存时计算字数增量）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class NoteProjectResponse {
        /** 本次投影后该笔录的累计纯文本总字符数 */
        private int totalChars;
        /** 相比上次投影的净增/变化字符数 */
        private int deltaChars;
    }

    /**
     * 案件知识图谱实体节点 DTO（由笔录抽取，送业务中台落库 Neo4j）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GraphEntityDto {
        /** 实体名称（人名、地点名、涉案物品或资金账号等） */
        private String name;
        /** 实体类型标识（如 PERSON、LOCATION、ITEM、ACCOUNT 等） */
        private String type;
        /** 实体在案情中的角色属性（如犯罪嫌疑人、同伙、证人、作案地点） */
        private String role;
        /** 人员证件号或唯一标识（入图谱与对外展示前须由 biz-server 脱敏处理） */
        private String idNo;
    }

    /**
     * 案件知识图谱关系边 DTO（附带置信度与笔录原话出处，支持证据链溯源）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GraphRelationDto {
        /** 关系起点实体名称 */
        private String from;
        /** 关系终点实体名称 */
        private String to;
        /** 关系类型标签（如：同伙、组织、转账、提供场所） */
        private String relType;
        /** 模型抽取的关系置信度（0.0 ~ 1.0） */
        private double confidence;
        /** 证据出处所在的笔录段落 ID（对应 NoteQaVo.qaId） */
        private String qaId;
        /** 支撑该关系认定的笔录原话摘录 */
        private String quote;
    }

    /**
     * 单份笔录抽取出的结构化事实卡 DTO（聚合被讯问人信息、涉案实体与关系边）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GraphFactCardDto {
        /** 来源笔录文书 ID */
        private String documentId;
        /** 所属案件 ID */
        private String caseId;
        /** 被讯问/询问人 ID */
        private String personId;
        /** 被讯问/询问人姓名 */
        private String personName;
        /** 被讯问/询问人身份证号（落库/展示前需脱敏） */
        private String personIdNo;
        /** 被讯问/询问人涉案角色 */
        private String personRole;
        /** 该笔录抽取出的涉案实体列表 */
        private List<GraphEntityDto> entities;
        /** 该笔录抽取出的实体关系列表 */
        private List<GraphRelationDto> relations;
    }

    /**
     * {@code ai-server} 触发 {@code biz-server} 按案件粒度重建 Neo4j 关系图谱的请求体。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GraphRebuildRequest {
        /** 权威审讯上下文（提供 caseId 及单位/办案人 ABAC 元数据） */
        private InquestContext context;
        /** 待合并重建的案件事实卡集合（biz-server 在分布式锁内做幂等图谱刷新） */
        private List<GraphFactCardDto> factCards;
    }

    /**
     * 笔录打印前质检阻断与民警强制放行审计留痕请求（写入业务中台执法监督审计表）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PrintAuditRequest {
        /** 拟打印的笔录文书 ID */
        private String documentId;
        /** 所属案件 ID */
        private String caseId;
        /** 操作民警警号 */
        private String operatorId;
        /** 系统触发打印阻断的质检告警摘要原因 */
        private String blockReason;
        /** 强制放行标识（1=民警确认强制打印放行；0=仅记录阻断未打印） */
        private int forceFlag;
        /** 民警选择强制放行打印时填写的书面备注说明 */
        private String forceRemark;
    }

    /**
     * 跨服务笔录全文检索请求体（由 MCP 网关或 AI 编排服务发起，业务中台统一执行 ABAC 过滤）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class NoteSearchRequest {
        /** 检索关键词（人名、地点、金额或案情表述；配合 caseId 留空时可拉取该案全部笔录） */
        private String keyword;
        /** 可选案件 ID（传入时 biz-server 校验当前民警对该案件的 ABAC 权限并限定范围） */
        private String caseId;
    }
}

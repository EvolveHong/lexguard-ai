package com.lexguard.ai.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * 平面一（笔录四层智能质检与深度研判管线）领域模型与接口 DTO 聚合定义。
 * <p>
 * 涵盖请求入参、L1/L2 基础质检与要件核查、L3 事实卡与矛盾冲突、L4 量刑建议与综合报告、
 * 大模型调用可观测指标以及告警处置与打印前门禁校验等全部数据结构。
 */
public final class AnalysisModels {

    private AnalysisModels() {
    }

    /**
     * 笔录四层分析异步触发请求（{@code POST /api/analyze/trigger}）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AnalyzeTriggerRequest {
        /** 审讯场次唯一 ID（用于向 {@code biz-server} 拉取权威案件与历史笔录上下文） */
        private String inquestId;
        /**
         * 触发类型枚举：
         * {@code 1} = 编辑器自动保存（低优通道，受防抖与增量字数阈值约束）；
         * {@code 2} = 民警手动点击立即质检（默认，走高优手动配额）；
         * {@code 3} = 审讯结束终审（触发 L4 量刑建议与完整八章节分析报告）。
         */
        @Builder.Default
        private int triggerType = 2;
        /** 当前编辑器中的笔录文本分段列表 */
        private List<String> noteSegments;
        /** 前端 SSE 订阅客户端标识，用于将各层实时产出回推至对应工作台窗口 */
        private String clientId;
    }

    /**
     * L1/L2 基础质检告警项（覆盖规则初筛与轻量模型识别出的错别字、口语及法条引用纠偏）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class QcItem {
        /** 告警结果唯一 ID */
        private String resultId;
        /** 关联的笔录问答行 ID（如 {@code QA_02}） */
        private String qaId;
        /**
         * 质检问题类型枚举：
         * {@code 1} = 错别字；
         * {@code 2} = 口语化/非规范执法表述；
         * {@code 3} = 法条引用错误或过时纠偏。
         */
        private int checkType;
        /** 笔录原文中的疑似问题词句 */
        private String wrongText;
        /** 推荐替换的规范表述 */
        private String suggestText;
        /** 判定理由或法条修订说明 */
        private String reason;
        /** 原文上下文摘录（用于证据定位与卡片展示） */
        private String quote;
        /** 问题片段在目标问答行 {@code plainText} 中的起始字符偏移（含） */
        private int startOffset;
        /** 问题片段在目标问答行 {@code plainText} 中的结束字符偏移（不含） */
        private int endOffset;
        /** 证据精准定位标志：{@code 1} = 定位成功（前端可点击跳转高亮），{@code 0} = 未定位（仅卡片列表展示） */
        private int locateFlg;
        /** 证据定位命中层级：{@code L1_EXACT}（精确子串）/ {@code L1_5_NORMALIZED}（归一化去空白）/ {@code L2_SLIDING_EDIT}（滑窗编辑距离）/ 未定位 */
        private String locateLevel;
        /** 大模型原始给出的法条出处文本（主要针对 {@code checkType=3}） */
        private String legalSource;
        /** 经 {@code rag-server} 反查核验通过的现行法条唯一 ID（未通过核验时为空） */
        private String verifiedLawId;
        /** 经核验的标准法律名称 */
        private String verifiedLawName;
        /** 经核验的标准条号 */
        private String verifiedArticleNo;
        /** 民警处置状态枚举：{@code 0} = 待处理，{@code 1} = 已采纳，{@code 2} = 已忽略 */
        private int status;
        /** 稳定业务去重指纹（用于跨分析轮次继承民警已采纳/已忽略状态，避免重复弹窗） */
        private String fingerprint;
    }

    /**
     * L2 案由法定要件覆盖度核查项（对照 {@code biz-server} 要件字典逐项核验审讯是否查清关键事实）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ElementCheckItem {
        /** 要件子项编码 */
        private String elementCode;
        /** 父级要件分组编码 */
        private String parentCode;
        /** 父级要件分组名称（如「违法事实」「涉案资金」） */
        private String parentName;
        /** 当前要件名称 */
        private String elementName;
        /** 是否为法定必填要件：{@code 1} = 必填（缺失将在打印前门禁拦截提示），{@code 0} = 选填 */
        private int isRequired;
        /**
         * 笔录覆盖状态枚举：
         * {@code 0} = 未覆盖（完全未问及）；
         * {@code 1} = 部分覆盖（仅有模糊线索需补问）；
         * {@code 2} = 完整覆盖（关键要素已查清）。
         */
        private int coverStatus;
        /** 支撑该要件覆盖判定的笔录问答行 ID */
        private String qaId;
        /** 支撑该要件覆盖判定的笔录原话摘录 */
        private String quote;
        /** 支撑原话在目标行中的起始字符偏移（含） */
        private int startOffset;
        /** 支撑原话在目标行中的结束字符偏移（不含） */
        private int endOffset;
        /** 证据定位标志：{@code 1} = 已精准落位可高亮，{@code 0} = 未定位 */
        private int locateFlg;
    }

    /**
     * L3 事实卡中的单条结构化事实要素（供跨笔录比对与案情时间线汇总）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FactEntry {
        /** 事实维度（如时间、地点、涉案金额、人员分工、联络工具等） */
        private String dim;
        /** 提炼后的事实取值 */
        private String value;
        /** 对应笔录问答行 ID */
        private String qaId;
        /** 对应笔录原话依据 */
        private String quote;
    }

    /**
     * L3 事实卡中抽取的涉案实体节点（同步回流 {@code biz-server} 构建 Neo4j 关系图谱）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExtractedEntity {
        /** 实体名称（人名、地点名、账户名等） */
        private String name;
        /** 实体类别（如 {@code PERSON}、{@code LOCATION}、{@code ACCOUNT}） */
        private String type;
        /** 实体在案中的角色（如嫌疑人、同案人、证人、组织者） */
        private String role;
        /** 证件号码或唯一标识（笔录未提及时可为空） */
        private String idNo;
    }

    /**
     * L3 事实卡中抽取的实体间关系边（用于 Neo4j 涉案图谱重建）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExtractedRelation {
        /** 关系起点实体名称 */
        private String from;
        /** 关系终点实体名称 */
        private String to;
        /** 关系类型（如团伙分工、资金往来、组织纠集、亲属等） */
        private String relType;
        /** 抽取置信度（{@code 0.0 ~ 1.0}） */
        private double confidence;
        /** 支撑该关系的笔录问答行 ID */
        private String qaId;
        /** 支撑该关系的笔录原话摘录 */
        private String quote;
    }

    /**
     * 单份笔录沉淀的结构化事实卡（持久化至 ES {@code lg_fact_card} 索引）。
     * 作为同案多次讯问、多名同案人供述横向交叉比对的统一结构化底座。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FactCard {
        /** 当前笔录文书 ID */
        private String documentId;
        /** 所属案件 ID */
        private String caseId;
        /** 被讯问/询问人员 ID */
        private String personId;
        /** 被讯问/询问人员姓名 */
        private String personName;
        /** 被讯问/询问人员身份证号 */
        private String personIdNo;
        /** 涉案角色（如嫌疑人、证人、受害人） */
        private String personRole;
        /** 办案单位 ID（用于 ABAC 数据权限隔离） */
        private String orgId;
        /** 办案单位层级路径（如 {@code 3301/330102}，用于上级督察跨级可见） */
        private String orgPath;
        /** 主办/协办民警警号列表 */
        private List<String> handlerIds;
        /** 抽取出的结构化事实条目列表 */
        private List<FactEntry> facts;
        /** 抽取出的涉案实体列表 */
        private List<ExtractedEntity> entities;
        /** 抽取出的实体关系列表 */
        private List<ExtractedRelation> relations;
    }

    /**
     * L3 深度推理检出的供述矛盾或跨笔录事实冲突项。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ConflictItem {
        /** 冲突结果唯一 ID */
        private String resultId;
        /** 冲突子类型（如 {@code SELF_CONTRADICTION} 前后自相矛盾、{@code CROSS_PERSON_CONFLICT} 跨人供述冲突等） */
        private String subType;
        /** 风险等级（数值越高越严重，如 {@code 1}=提示、{@code 2}=中风险、{@code 3}=高风险打印阻断级） */
        private int riskLevel;
        /** 冲突核心摘要说明 */
        private String summary;
        /** 当前笔录（A 侧）冲突行 ID */
        private String qaIdA;
        /** 当前笔录（A 侧）冲突原话 */
        private String quoteA;
        /** A 侧原话在目标行中的起始字符偏移（含） */
        private int startOffsetA;
        /** A 侧原话在目标行中的结束字符偏移（不含） */
        private int endOffsetA;
        /** A 侧证据定位标志：{@code 1} = 定位成功，{@code 0} = 未定位 */
        private int locateFlgA;
        /** 参照比对笔录（B 侧）文书 ID（可能是本笔录或同案他人/历史笔录） */
        private String docIdB;
        /** 参照比对笔录（B 侧）问答行 ID */
        private String qaIdB;
        /** 参照比对笔录（B 侧）原话摘录 */
        private String quoteB;
        /** 民警处置状态枚举：{@code 0} = 待处理，{@code 1} = 已采纳，{@code 2} = 已忽略 */
        private int status;
        /** 冲突稳定业务指纹（跨轮次继承处置态及精确去重键） */
        private String fingerprint;
    }

    /**
     * L4 案件定性与量刑/治安处罚参考结果（结合 {@code rag-server} 现行权威法条核验）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SentencingResult {
        /** 是否跳过了本次量刑分析（如未到审讯结束或笔录字数不足） */
        private boolean skipped;
        /** 跳过原因说明 */
        private String skipReason;
        /** 案情与涉案事实定性摘要 */
        private String caseSummary;
        /** 现有证据链完备度评估 */
        private String completeness;
        /** 量刑或行政处罚幅度参考建议 */
        private String suggestion;
        /** 大模型原始引用的法律条款出处 */
        private String legalSource;
        /** 经 {@code rag-server} 核验绑定的现行有效法条 ID */
        private String verifiedLawId;
        /** 经核验的法律标准名称 */
        private String verifiedLawName;
        /** 经核验的法条标准条号 */
        private String verifiedArticleNo;
        /** 经核验的现行有效法条官方全文 */
        private String verifiedFullText;
    }

    /**
     * L3/L4 结合缺失要件与供述矛盾生成的下一轮审讯追问建议。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SuggestionItem {
        /** 追问目标类型（如补齐缺失要件、戳穿供述矛盾、深挖同案人员） */
        private String targetType;
        /** 推荐民警直接发问的规范审讯问题 */
        private String question;
        /** 提出该追问的研判理由与指向证据 */
        private String reason;
    }

    /**
     * L4 审讯综合分析报告产出（面向审讯结束复盘与汇报）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AnalysisReportResult {
        /** 是否跳过本次报告生成 */
        private boolean skipped;
        /** 第三章「案发与供述时间线」提炼内容 */
        private String chapter3Timeline;
        /** 第七章「下一步侦查与补证建议」提炼内容 */
        private String chapter7NextSteps;
        /** 完整八章节结构化报告键值对（供前端渲染与导出） */
        private Map<String, Object> fullEightChapters;
    }

    /**
     * 单次大模型调用的可观测性指标（用于评估成本、延迟与 Prefix Caching 收益）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LlmCallMetrics {
        /** 所属分析阶段标识（如 {@code L2_QC}、{@code L3_CONFLICT}、{@code L4_SENTENCING}） */
        private String stage;
        /** 实际调用的模型名 */
        private String model;
        /** 是否开启了 {@code enable_thinking} 深度思考模式 */
        private boolean thinkingEnabled;
        /** 输入提示词总 Token 数 */
        private int promptTokens;
        /** 命中 Prefix Caching 的输入缓存 Token 数 */
        private int cachedTokens;
        /** 模型生成总 Token 数 */
        private int completionTokens;
        /** 思考模式下思维链消耗的推理 Token 数 */
        private int reasoningTokens;
        /** 本次 LLM 调用端到端耗时（毫秒） */
        private long costMs;
        /** 思考模式下的思维链内容截断预览（最多 280 字，便于调优与审计） */
        private String reasoningPreview;
    }

    /**
     * 质检/冲突告警处置请求（{@code POST /api/analyze/dispose}）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DisposeRequest {
        /** 所属笔录文书 ID */
        private String documentId;
        /** 待处置的告警结果 ID */
        private String resultId;
        /** 待处置告警的业务指纹（同指纹结果将在后续轮次继承本次处置态） */
        private String fingerprint;
        /** 目标处置状态枚举：{@code 0} = 待处理，{@code 1} = 采纳，{@code 2} = 忽略 */
        private int status;
        /** 是否同时将该条误报回流至离线评测库 {@code lg_eval_sample} */
        private boolean feedbackToEval;
        /** 回流评测样本时可选自定义的样本标题 */
        private String sampleTitle;
    }

    /**
     * 笔录打印前合规门禁校验请求（{@code POST /api/analyze/print-check}）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PrintCheckRequest {
        /** 待打印笔录对应的审讯场次 ID */
        private String inquestId;
        /** 即将打印的笔录终稿分段内容 */
        private List<String> noteSegments;
        /** 存在未处置阻断项时是否由民警确认强行打印（{@code true} 时写入强制打印审计记录） */
        private boolean forcePrint;
        /** 强行打印时填写的审批或情况说明备注 */
        private String forceRemark;
    }
}

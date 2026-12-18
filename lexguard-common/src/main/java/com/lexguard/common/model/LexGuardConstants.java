package com.lexguard.common.model;

/**
 * 全项目共享的 Elasticsearch 索引名与 Redis Key / PubSub 频道常量中心。
 * <p>
 * 命名规范：全平台统一采用 {@code lg_}（ES 索引前缀）与 {@code lg:}（Redis 命名空间前缀），
 * 供 {@code ai-server}、{@code biz-server}、{@code rag-server} 统一引用，避免硬编码漂移及与外部系统冲突。
 */
public final class LexGuardConstants {

    private LexGuardConstants() {
    }

    // ==================== Elasticsearch 索引常量 ====================

    /** 笔录问答行检索索引（存储归一化后的 NoteQaVo，支持按案情关键词检索与 ABAC 前置过滤） */
    public static final String ES_IDX_NOTE_QA = "lg_note_qa";
    /** 法律法规父文档索引（按完整法条存储权威原文，用于精确条号直查与父文档回捞） */
    public static final String ES_IDX_LAW_PARENT = "lg_law_parent";
    /** 法律法规子切片索引（存储法条切片及稠密向量，用于 BM25 + KNN 混合召回） */
    public static final String ES_IDX_LAW_CHILD = "lg_law_child";
    /** 案件事实卡索引（存储从审讯笔录抽取的结构化实体与关系事实摘要） */
    public static final String ES_IDX_FACT_CARD = "lg_fact_card";
    /** 审讯质检分析结果索引（记录历次笔录 AI 质检产出及风险明细，供回溯与统计） */
    public static final String ES_IDX_ANALYSIS_RESULT = "lg_analysis_result";

    // ==================== Redis 配额、锁、缓存与消息频道常量 ====================

    /** GPU 推理全局并发配额信号量 Key（控制整套平台同时在途的大模型调用总量） */
    public static final String REDIS_QUOTA_GLOBAL = "lg:limit:gpu:global";
    /** 人工触发审讯质检的 GPU 专属配额桶 Key（保障办案民警手动质检优先获得算力） */
    public static final String REDIS_QUOTA_MANUAL = "lg:limit:gpu:manual";
    /** 智能问答/对话助手的 GPU 专属配额桶 Key（隔离长耗时后台任务对交互问答的抢占） */
    public static final String REDIS_QUOTA_QA = "lg:limit:gpu:qa";
    /** GPU 配额动态容量上限配置 Key 前缀（后接配额池名称，支持运行时热调整） */
    public static final String REDIS_QUOTA_CAP_PREFIX = "lg:limit:gpu:cap:";
    /** GPU 配额扩缩容互斥锁 Key（防止多实例并发变更容量上限导致计数错乱） */
    public static final String REDIS_LOCK_QUOTA_RESIZE = "lg:lock:quota:resize";
    /** 审讯质检执行中标记 Key 前缀（后接文书/审讯 ID，用于防并发重入与状态感知） */
    public static final String REDIS_RUNNING_PREFIX = "lg:running:";
    /** 审讯质检待触发防抖队列 Key 前缀（后接文书/审讯 ID，合并短时间内的连续保存事件） */
    public static final String REDIS_PENDING_PREFIX = "lg:pending:";
    /** 案件知识图谱重建分布式锁 Key 前缀（后接 caseId，防止同案多笔录并发写 Neo4j 产生竞态） */
    public static final String REDIS_GRAPH_LOCK_PREFIX = "lg:graph:lock:";
    /** 案件级事实卡缓存 Key 模板（使用 {@code String.format(REDIS_CASE_FACTS_FMT, caseId)} 格式化） */
    public static final String REDIS_CASE_FACTS_FMT = "lg:case:ctx:%s:facts";
    /** 民警已忽略质检告警的缓存 Key 前缀（记录已人工确认/忽略的风险项，避免重复提醒） */
    public static final String REDIS_IGN_PREFIX = "lg:ign:";
    /** 错别字/规范用语词典版本号 Key（后台修改词典后递增，驱动各服务本地缓存及时刷新） */
    public static final String REDIS_DICT_TYPO_VERSION = "lg:dict:typo:version";
    /**
     * Redis Pub/Sub 频道：跨节点广播终止流式问答任务（解决多实例部署下停止信号路由问题）。
     * <ul>
     *   <li>发布端：{@code lexguard-ai-server} → {@code SmartQaService#stopStream}</li>
     *   <li>订阅端：{@code lexguard-ai-server} → {@code SmartQaService#subscribeClusterStopTopic}</li>
     * </ul>
     */
    public static final String REDIS_TOPIC_QA_STOP = "lg:qa:stop";
    /**
     * Redis Stream 领域事件流：笔录权威保存落库后的跨服务解耦交接点，生产端与消费端分处不同微服务，对应类见下。
     * <ul>
     *   <li>生产端：{@code lexguard-biz-server} → {@code InquestController#saveInquest}
     *       → {@code InquestBizService#saveInquestNote} → {@code RedisStreamInquestEventPublisher#publishInquestSaved}</li>
     *   <li>消费端：{@code lexguard-ai-server} → {@code InquestSavedEventConsumer#pollLoop / dispatchMessage}
     *       → {@code FourLayerOrchestrator#handleInquestSavedEvent} → {@code executePipelineInternal}</li>
     * </ul>
     */
    public static final String REDIS_STREAM_INQUEST_SAVED = "lg:stream:inquest:saved";
    /** 笔录保存事件流消费者组名称（市级多副本 ai-server 共享同组竞争消费，防止同笔录重复消耗 GPU） */
    public static final String REDIS_STREAM_INQUEST_GROUP = "lg-ai-pipeline";
}

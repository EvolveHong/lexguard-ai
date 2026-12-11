package com.lexguard.common.model;

/**
 * 全项目 ES 索引名与 Redis Key 常量定义（统一 lg_ / lg: 命名空间）。
 */
public final class LexGuardConstants {

    private LexGuardConstants() {
    }

    // Elasticsearch Indices
    public static final String ES_IDX_NOTE_QA = "lg_note_qa";
    public static final String ES_IDX_LAW_PARENT = "lg_law_parent";
    public static final String ES_IDX_LAW_CHILD = "lg_law_child";
    public static final String ES_IDX_FACT_CARD = "lg_fact_card";
    public static final String ES_IDX_ANALYSIS_RESULT = "lg_analysis_result";

    // Redis Keys & Topics
    public static final String REDIS_QUOTA_GLOBAL = "lg:limit:gpu:global";
    public static final String REDIS_QUOTA_MANUAL = "lg:limit:gpu:manual";
    public static final String REDIS_QUOTA_QA = "lg:limit:gpu:qa";
    public static final String REDIS_QUOTA_CAP_PREFIX = "lg:limit:gpu:cap:";
    public static final String REDIS_LOCK_QUOTA_RESIZE = "lg:lock:quota:resize";
    public static final String REDIS_RUNNING_PREFIX = "lg:running:";
    public static final String REDIS_PENDING_PREFIX = "lg:pending:";
    public static final String REDIS_GRAPH_LOCK_PREFIX = "lg:graph:lock:";
    public static final String REDIS_CASE_FACTS_FMT = "lg:case:ctx:%s:facts";
    public static final String REDIS_IGN_PREFIX = "lg:ign:";
    public static final String REDIS_DICT_TYPO_VERSION = "lg:dict:typo:version";
    public static final String REDIS_TOPIC_QA_STOP = "lg:qa:stop";
}

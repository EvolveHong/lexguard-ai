package com.lexguard.ai.infrastructure.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.lexguard.common.model.LexGuardConstants;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.StringReader;

/**
 * AI 服务独占维护的 Elasticsearch 索引自动初始化器。
 * <p>
 * 由配置项 {@code lexguard.es.auto-init} 控制（默认开启），应用启动时幂等检查并创建以下两张索引：
 * <ol>
 *     <li>{@code lg_fact_card}：存储单份笔录抽取出的结构化事实卡，供同案跨笔录/跨人员矛盾比对使用；</li>
 *     <li>{@code lg_analysis_result}：存储四层管线产出的质检项与冲突告警，支持指纹状态继承与 1024 维余弦语义去重。</li>
 * </ol>
 * （注：业务笔录全文索引由 {@code biz-server} 初始化，法条向量索引由 {@code rag-server} 初始化，各服务按边界自治。）
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "lexguard.es.auto-init", havingValue = "true", matchIfMissing = true)
public class AiEsIndexInitializer {

    private final ElasticsearchClient esClient;

    /** Spring 容器装配完成后自动执行索引幂等建表检查 */
    @PostConstruct
    public void initIndices() {
        createIfAbsent(LexGuardConstants.ES_IDX_FACT_CARD, FACT_CARD_MAPPING);
        createIfAbsent(LexGuardConstants.ES_IDX_ANALYSIS_RESULT, ANALYSIS_RESULT_MAPPING);
    }

    /** 若目标索引尚不存在则按预定义 Mapping JSON 创建；ES 暂不可用时仅记错不阻断进程启动 */
    private void createIfAbsent(String indexName, String mappingJson) {
        try {
            boolean exists = esClient.indices().exists(e -> e.index(indexName)).value();
            if (!exists) {
                esClient.indices().create(c -> c
                        .index(indexName)
                        .withJson(new StringReader(mappingJson)));
                log.info("AiServer created ES index: {}", indexName);
            }
        } catch (Exception e) {
            log.error("Failed to initialize AI ES index {}: {}", indexName, e.getMessage());
        }
    }

    /**
     * 事实卡索引 Mapping：
     * - case_id / document_id / person_id 等元数据用 keyword 支持精确过滤；
     * - valid_flg 用于版本替换时的逻辑软删；
     * - fact_card_json 设为 index=false 仅原文存储不建倒排索引，避免大 JSON 膨胀内存。
     */
    private static final String FACT_CARD_MAPPING = """
            {
              "mappings": {
                "properties": {
                  "case_id":        { "type": "keyword" },
                  "document_id":    { "type": "keyword" },
                  "person_id":      { "type": "keyword" },
                  "person_name":    { "type": "keyword" },
                  "valid_flg":      { "type": "integer" },
                  "fact_card_json": { "type": "keyword", "index": false },
                  "update_time":    { "type": "date" }
                }
              }
            }
            """;

    /**
     * 分析结果索引 Mapping：
     * - fingerprint 配合 status（0待处理/1采纳/2忽略）实现跨轮次处置态继承与精确去重；
     * - summary_vector 为 1024 维 dense_vector（匹配 rag-server 的 text-embedding-v4），启用 cosine 相似度索引用于语义去重；
     * - payload_json 关闭索引仅用于原样回显完整告警 DTO；round_no 记录所属分析轮次。
     */
    private static final String ANALYSIS_RESULT_MAPPING = """
            {
              "mappings": {
                "properties": {
                  "result_id":      { "type": "keyword" },
                  "case_id":        { "type": "keyword" },
                  "document_id":    { "type": "keyword" },
                  "module_type":    { "type": "keyword" },
                  "sub_type":       { "type": "keyword" },
                  "qa_id_a":        { "type": "keyword" },
                  "qa_id_b":        { "type": "keyword" },
                  "status":         { "type": "integer" },
                  "valid_flg":      { "type": "integer" },
                  "fingerprint":    { "type": "keyword" },
                  "summary_vector": { "type": "dense_vector", "dims": 1024, "index": true, "similarity": "cosine" },
                  "payload_json":   { "type": "keyword", "index": false },
                  "round_no":       { "type": "integer" },
                  "update_time":    { "type": "date" }
                }
              }
            }
            """;
}

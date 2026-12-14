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
 * AI 服务独占初始化 ES 分析结果索引（lg_fact_card 与 lg_analysis_result）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "lexguard.es.auto-init", havingValue = "true", matchIfMissing = true)
public class AiEsIndexInitializer {

    private final ElasticsearchClient esClient;

    @PostConstruct
    public void initIndices() {
        createIfAbsent(LexGuardConstants.ES_IDX_FACT_CARD, FACT_CARD_MAPPING);
        createIfAbsent(LexGuardConstants.ES_IDX_ANALYSIS_RESULT, ANALYSIS_RESULT_MAPPING);
    }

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

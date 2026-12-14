package com.lexguard.biz.infrastructure.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.lexguard.common.model.LexGuardConstants;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.StringReader;

/**
 * 业务中台独占初始化 ES 笔录投影索引 lg_note_qa（严格遵循 Index per Service）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "lexguard.es.auto-init", havingValue = "true", matchIfMissing = true)
public class BizEsIndexInitializer {

    private final ElasticsearchClient esClient;

    @PostConstruct
    public void initIndex() {
        try {
            boolean exists = esClient.indices().exists(e -> e.index(LexGuardConstants.ES_IDX_NOTE_QA)).value();
            if (!exists) {
                esClient.indices().create(c -> c
                        .index(LexGuardConstants.ES_IDX_NOTE_QA)
                        .withJson(new StringReader(NOTE_QA_MAPPING)));
                log.info("BizServer created ES index: {}", LexGuardConstants.ES_IDX_NOTE_QA);
            }
        } catch (Exception e) {
            log.error("Failed to initialize ES index {}: {}", LexGuardConstants.ES_IDX_NOTE_QA, e.getMessage());
        }
    }

    private static final String NOTE_QA_MAPPING = """
            {
              "mappings": {
                "properties": {
                  "case_id":      { "type": "keyword" },
                  "document_id":  { "type": "keyword" },
                  "qa_id":        { "type": "keyword" },
                  "seq_no":       { "type": "integer" },
                  "qa_role":      { "type": "keyword" },
                  "person_name":  { "type": "keyword" },
                  "org_id":       { "type": "keyword" },
                  "org_path":     { "type": "keyword" },
                  "handler_ids":  { "type": "keyword" },
                  "plain_text":   { "type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart" },
                  "plain_hash":   { "type": "keyword" },
                  "content_hash": { "type": "keyword" },
                  "valid_flg":    { "type": "integer" },
                  "update_time":  { "type": "date" }
                }
              }
            }
            """;
}

package com.lexguard.rag.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.lexguard.common.model.LexGuardConstants;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.StringReader;

/**
 * 服务启动时幂等初始化全部 5 张 Elasticsearch 8.17 索引（含 IK 分词与 1024 维 cosine 向量）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "lexguard.es.auto-init", havingValue = "true", matchIfMissing = true)
public class EsIndexInitializer {

    private final ElasticsearchClient esClient;

    @PostConstruct
    public void initIndices() {
        createIfAbsent(LexGuardConstants.ES_IDX_NOTE_QA, NOTE_QA_MAPPING);
        createIfAbsent(LexGuardConstants.ES_IDX_LAW_PARENT, LAW_PARENT_MAPPING);
        createIfAbsent(LexGuardConstants.ES_IDX_LAW_CHILD, LAW_CHILD_MAPPING);
        createIfAbsent(LexGuardConstants.ES_IDX_FACT_CARD, FACT_CARD_MAPPING);
        createIfAbsent(LexGuardConstants.ES_IDX_ANALYSIS_RESULT, ANALYSIS_RESULT_MAPPING);
    }

    private void createIfAbsent(String indexName, String mappingJson) {
        try {
            boolean exists = esClient.indices().exists(e -> e.index(indexName)).value();
            if (exists) {
                log.debug("ES index already exists: {}", indexName);
                return;
            }
            esClient.indices().create(c -> c
                    .index(indexName)
                    .withJson(new StringReader(mappingJson))
            );
            log.info("Created ES index: {}", indexName);
        } catch (Exception e) {
            log.error("Failed to initialize ES index {}: {}", indexName, e.getMessage());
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

    private static final String LAW_PARENT_MAPPING = """
            {
              "mappings": {
                "properties": {
                  "parent_id":      { "type": "keyword" },
                  "law_code":       { "type": "keyword" },
                  "law_name":       { "type": "keyword" },
                  "version":        { "type": "keyword" },
                  "part_title":     { "type": "keyword" },
                  "chapter_title":  { "type": "keyword" },
                  "article_no":     { "type": "keyword" },
                  "article_seq":    { "type": "double" },
                  "article_hash":   { "type": "keyword" },
                  "status":         { "type": "keyword" },
                  "effective_date": { "type": "date", "format": "yyyy-MM-dd" },
                  "expire_date":    { "type": "date", "format": "yyyy-MM-dd" },
                  "full_text":      { "type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart" }
                }
              }
            }
            """;

    private static final String LAW_CHILD_MAPPING = """
            {
              "mappings": {
                "properties": {
                  "child_id":       { "type": "keyword" },
                  "parent_id":      { "type": "keyword" },
                  "law_code":       { "type": "keyword" },
                  "law_name":       { "type": "keyword" },
                  "version":        { "type": "keyword" },
                  "article_no":     { "type": "keyword" },
                  "status":         { "type": "keyword" },
                  "effective_date": { "type": "date", "format": "yyyy-MM-dd" },
                  "expire_date":    { "type": "date", "format": "yyyy-MM-dd" },
                  "text":           { "type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart" },
                  "embedding":      { "type": "dense_vector", "dims": 1024, "index": true, "similarity": "cosine" }
                }
              }
            }
            """;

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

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
 * 法律 RAG 微服务独占初始化 ES 法规索引（lg_law_parent 与 lg_law_child）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "lexguard.es.auto-init", havingValue = "true", matchIfMissing = true)
public class RagEsIndexInitializer {

    private final ElasticsearchClient esClient;

    @PostConstruct
    public void initIndices() {
        createIfAbsent(LexGuardConstants.ES_IDX_LAW_PARENT, LAW_PARENT_MAPPING);
        createIfAbsent(LexGuardConstants.ES_IDX_LAW_CHILD, LAW_CHILD_MAPPING);
    }

    private void createIfAbsent(String indexName, String mappingJson) {
        try {
            boolean exists = esClient.indices().exists(e -> e.index(indexName)).value();
            if (exists) {
                log.debug("RAG ES index already exists: {}", indexName);
                return;
            }
            esClient.indices().create(c -> c
                    .index(indexName)
                    .withJson(new StringReader(mappingJson)));
            log.info("RagServer created ES index: {}", indexName);
        } catch (Exception e) {
            log.error("Failed to initialize RAG ES index {}: {}", indexName, e.getMessage());
        }
    }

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
}

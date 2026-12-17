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
 * 法律 RAG 微服务独占初始化 ES 法规索引（{@code lg_law_parent} 与 {@code lg_law_child}）。
 * <p>通过配置 {@code lexguard.es.auto-init=true}（默认开启）在应用启动时自动检查并创建缺失索引，
 * 确保父子块混合检索、IK 中文分词与 1024 维余弦向量索引开箱即用。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "lexguard.es.auto-init", havingValue = "true", matchIfMissing = true)
public class RagEsIndexInitializer {

    private final ElasticsearchClient esClient;

    /**
     * 应用启动后依次校验并创建父条文索引（lg_law_parent）与子检索块索引（lg_law_child）。
     */
    @PostConstruct
    public void initIndices() {
        createIfAbsent(LexGuardConstants.ES_IDX_LAW_PARENT, LAW_PARENT_MAPPING);
        createIfAbsent(LexGuardConstants.ES_IDX_LAW_CHILD, LAW_CHILD_MAPPING);
    }

    /**
     * 幂等建索引：若目标索引已存在则直接跳过；不存在时按预设 Mapping JSON 创建。
     * ES 暂不可用时仅记录错误日志，不阻断服务自身启动（方便离线排查）。
     *
     * @param indexName   ES 索引名
     * @param mappingJson 索引映射定义 JSON
     */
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

    /**
     * 父条文索引（lg_law_parent）Mapping 定义：
     * 存储完整法条原文与版本/时效元数据，用于 RRF 后按 parent_id mget 回表、Self-Query 精确条号直查及版本发布管理；
     * {@code full_text} 采用写入 {@code ik_max_word}、检索 {@code ik_smart} 的中文分词组合。
     */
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

    /**
     * 子检索块索引（lg_law_child）Mapping 定义：
     * 存储注入了法名/章节/冒号引导句前缀的细粒度子块，承担双路召回职责：
     * <ul>
     *   <li>{@code text}：IK 分词支撑 BM25 词法精确与扩展召回；</li>
     *   <li>{@code embedding}：1024 维余弦相似度 {@code dense_vector} 支撑 kNN 语义向量召回；</li>
     *   <li>{@code status / effective_date / expire_date / law_code}：支撑三重过期过滤与 Self-Query 法典范围下推。</li>
     * </ul>
     */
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

package com.lexguard.biz.infrastructure.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.mapping.Property;
import co.elastic.clients.elasticsearch.indices.GetMappingResponse;
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord;
import com.lexguard.biz.service.NoteEsService;
import com.lexguard.common.model.LexGuardConstants;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.StringReader;
import java.util.Map;

/**
 * 业务中台独占初始化 ES 笔录投影索引 lg_note_qa（严格遵循 Index per Service）：
 * - plain_text 采用双子字段架构：主字段 ik_max_word/ik_smart 管中文语义词检索，子字段 plain_text.cjk（standard）
 *   支持倒排级 O(1) 精确字符/数词量词序列 match_phrase（如 “3万” 命中 “赌咨3万余元”）；
 * - 存量索引缺 plain_text.cjk 时自动无停机 putMapping 升级并幂等回刷存量笔录。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "lexguard.es.auto-init", havingValue = "true", matchIfMissing = true)
public class BizEsIndexInitializer {

    private final ElasticsearchClient esClient;
    private final NoteEsService noteEsService;
    private volatile boolean needBackfillCjkSubfield = false;

    @PostConstruct
    public void initIndex() {
        try {
            boolean exists = esClient.indices().exists(e -> e.index(LexGuardConstants.ES_IDX_NOTE_QA)).value();
            if (!exists) {
                esClient.indices().create(c -> c
                        .index(LexGuardConstants.ES_IDX_NOTE_QA)
                        .withJson(new StringReader(NOTE_QA_MAPPING)));
                log.info("BizServer created ES index: {}", LexGuardConstants.ES_IDX_NOTE_QA);
            } else if (!hasPlainTextCjkSubfield()) {
                esClient.indices().putMapping(p -> p
                        .index(LexGuardConstants.ES_IDX_NOTE_QA)
                        .withJson(new StringReader(PLAIN_TEXT_CJK_SUBFIELD_PATCH)));
                needBackfillCjkSubfield = true;
                log.info("BizServer upgraded {} mapping with plain_text.cjk (standard) multi-field.",
                        LexGuardConstants.ES_IDX_NOTE_QA);
            }
        } catch (Exception e) {
            log.error("Failed to initialize ES index {}: {}", LexGuardConstants.ES_IDX_NOTE_QA, e.getMessage());
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUpNoteProjection() {
        if (needBackfillCjkSubfield) {
            noteEsService.reprojectAllInquests();
        } else {
            noteEsService.ensureInitialProjectionIfEmpty();
        }
    }

    private boolean hasPlainTextCjkSubfield() {
        try {
            GetMappingResponse resp = esClient.indices().getMapping(g -> g.index(LexGuardConstants.ES_IDX_NOTE_QA));
            IndexMappingRecord rec = resp.get(LexGuardConstants.ES_IDX_NOTE_QA);
            if (rec == null || rec.mappings() == null) {
                return false;
            }
            Map<String, Property> props = rec.mappings().properties();
            Property plainText = props.get("plain_text");
            return plainText != null && plainText.isText() && plainText.text().fields().containsKey("cjk");
        } catch (Exception e) {
            log.debug("Failed to inspect {} mapping: {}", LexGuardConstants.ES_IDX_NOTE_QA, e.getMessage());
            return true;
        }
    }

    private static final String PLAIN_TEXT_CJK_SUBFIELD_PATCH = """
            {
              "properties": {
                "plain_text": {
                  "type": "text",
                  "analyzer": "ik_max_word",
                  "search_analyzer": "ik_smart",
                  "fields": {
                    "cjk": { "type": "text", "analyzer": "standard" }
                  }
                }
              }
            }
            """;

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
                  "plain_text":   {
                    "type": "text",
                    "analyzer": "ik_max_word",
                    "search_analyzer": "ik_smart",
                    "fields": {
                      "cjk": { "type": "text", "analyzer": "standard" }
                    }
                  },
                  "plain_hash":   { "type": "keyword" },
                  "content_hash": { "type": "keyword" },
                  "valid_flg":    { "type": "integer" },
                  "update_time":  { "type": "date" }
                }
              }
            }
            """;
}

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
 * 业务中台独占初始化 ES 笔录投影索引 {@code lg_note_qa}（严格遵循 Index per Service 架构原则）。
 *
 * <p>核心设计与启动生命周期：
 * <ul>
 *   <li><b>双子字段架构</b>：{@code plain_text} 主字段采用 {@code ik_max_word}/{@code ik_smart} 支撑中文语义词检索；
 *       子字段 {@code plain_text.cjk} 采用 {@code standard} 分词器，支持倒排级 O(1) 精确字符与数词量词序列
 *       {@code match_phrase}（解决 IK 将“赌咨3万余元”切开导致搜“3万”漏召回的典型问题）；</li>
 *   <li><b>无停机热升级</b>：若存量索引缺失 {@code plain_text.cjk}，启动期自动执行 {@code putMapping} 增量补齐映射，
 *       并在 {@code ApplicationReadyEvent} 阶段幂等回刷全量存量笔录，使新子字段立刻生效；</li>
 *   <li><b>冷库补齐兜底</b>：若索引已具备完整映射，则在应用就绪后仅补齐尚未投影的审讯笔录。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "lexguard.es.auto-init", havingValue = "true", matchIfMissing = true)
public class BizEsIndexInitializer {

    private final ElasticsearchClient esClient;
    private final NoteEsService noteEsService;
    /** 标记是否刚刚完成了 plain_text.cjk 映射热升级，若为 true 则需在应用就绪后触发全量回刷 */
    private volatile boolean needBackfillCjkSubfield = false;

    /**
     * Bean 初始化阶段检查并建表/升级 {@code lg_note_qa} 索引映射（不阻塞服务启动，异常仅记录错误日志）。
     */
    @PostConstruct
    public void initIndex() {
        try {
            boolean exists = esClient.indices().exists(e -> e.index(LexGuardConstants.ES_IDX_NOTE_QA)).value();
            if (!exists) {
                // 索引不存在：直接按最新双子字段 Mapping 创建
                esClient.indices().create(c -> c
                        .index(LexGuardConstants.ES_IDX_NOTE_QA)
                        .withJson(new StringReader(NOTE_QA_MAPPING)));
                log.info("BizServer created ES index: {}", LexGuardConstants.ES_IDX_NOTE_QA);
            } else if (!hasPlainTextCjkSubfield()) {
                // 存量老索引缺失 plain_text.cjk：无停机追加子字段定义，并打标待全量回刷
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

    /**
     * 应用完全启动就绪后执行 CQRS 笔录投影预热：
     * 若刚刚执行了映射热升级，则全量幂等重投影；否则仅补齐尚未进入 ES 的遗漏笔录。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUpNoteProjection() {
        if (needBackfillCjkSubfield) {
            noteEsService.reprojectAllInquests();
        } else {
            noteEsService.ensureInitialProjectionIfEmpty();
        }
    }

    /**
     * 探测现有 {@code lg_note_qa} 索引的 {@code plain_text} 字段下是否已声明 {@code cjk} 子字段。
     * 探测异常时保守返回 {@code true}，避免因 ES 瞬时抖动误触发全量重投影。
     */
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

    /** 存量索引热升级补丁：为已有 plain_text 字段在线追加 standard 分词的 cjk 多字段 */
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

    /**
     * {@code lg_note_qa} 完整索引映射定义：
     * 包含案件/文书/问答定位键、ABAC Pre-filter 权限标签（org_id/org_path/handler_ids）、
     * 双子字段正文（plain_text + plain_text.cjk）及软删有效位（valid_flg）。
     */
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

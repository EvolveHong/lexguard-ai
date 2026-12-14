package com.lexguard.ai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.ai.client.RagInternalClient;
import com.lexguard.ai.model.AnalysisModels;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.common.util.PiiMaskUtil;
import com.lexguard.common.util.VectorMathUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RMap;
import org.redisson.api.RSet;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AI 分析结论存储与幂等去重服务（独占 ES lg_fact_card / lg_analysis_result + Redis）：
 * - 事实卡 Cache-Aside（Redis 2h + ES 持久）；
 * - L1 质检项与六要素幂等 Upsert；
 * - L2 矛盾防误藏三条件去重（同 subType + qaId 锚点交集 + 经 8084 /internal/rag/embed 算出的余弦相似度 >= 0.80，异常降级 MD5）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnalysisResultStore {

    private static final double CONFLICT_DEDUP_COSINE = 0.80;

    private final ElasticsearchClient esClient;
    private final RedissonClient redissonClient;
    private final RagInternalClient ragClient;
    private final ObjectMapper objectMapper;

    public void saveFactCard(AnalysisModels.FactCard factCard) {
        try {
            String json = objectMapper.writeValueAsString(factCard);
            Map<String, Object> esDoc = new LinkedHashMap<>();
            esDoc.put("case_id", factCard.getCaseId());
            esDoc.put("document_id", factCard.getDocumentId());
            esDoc.put("person_id", factCard.getPersonId());
            esDoc.put("person_name", factCard.getPersonName());
            esDoc.put("valid_flg", 1);
            esDoc.put("fact_card_json", json);
            esDoc.put("update_time", Instant.now().toString());

            esClient.index(i -> i
                    .index(LexGuardConstants.ES_IDX_FACT_CARD)
                    .id(factCard.getDocumentId())
                    .document(esDoc)
                    .refresh(Refresh.True));

            String redisKey = String.format(LexGuardConstants.REDIS_CASE_FACTS_FMT, factCard.getCaseId());
            RMap<String, String> cache = redissonClient.getMap(redisKey, StringCodec.INSTANCE);
            cache.put(factCard.getDocumentId(), json);
            cache.expire(Duration.ofHours(2));
        } catch (Exception e) {
            log.warn("Failed to save FactCard docId={}: {}", factCard.getDocumentId(), e.getMessage());
        }
    }

    public List<AnalysisModels.FactCard> loadCaseFactCards(String caseId) {
        String redisKey = String.format(LexGuardConstants.REDIS_CASE_FACTS_FMT, caseId);
        List<AnalysisModels.FactCard> list = new ArrayList<>();
        try {
            RMap<String, String> cache = redissonClient.getMap(redisKey, StringCodec.INSTANCE);
            Map<String, String> cached = cache.readAllMap();
            if (!cached.isEmpty()) {
                for (String json : cached.values()) {
                    list.add(objectMapper.readValue(json, AnalysisModels.FactCard.class));
                }
                return list;
            }
        } catch (Exception e) {
            log.debug("Redis FactCard cache miss/error for case={}: {}", caseId, e.getMessage());
        }

        try {
            SearchResponse<JsonNode> resp = esClient.search(s -> s
                            .index(LexGuardConstants.ES_IDX_FACT_CARD)
                            .size(50)
                            .query(q -> q.bool(b -> b
                                    .filter(f -> f.term(t -> t.field("case_id").value(caseId)))
                                    .filter(f -> f.term(t -> t.field("valid_flg").value(1)))
                            )),
                    JsonNode.class);
            RMap<String, String> cache = redissonClient.getMap(redisKey, StringCodec.INSTANCE);
            for (Hit<JsonNode> hit : resp.hits().hits()) {
                JsonNode src = hit.source();
                if (src != null && src.hasNonNull("fact_card_json")) {
                    String json = src.path("fact_card_json").asText();
                    AnalysisModels.FactCard fc = objectMapper.readValue(json, AnalysisModels.FactCard.class);
                    list.add(fc);
                    cache.put(fc.getDocumentId(), json);
                }
            }
            if (!list.isEmpty()) {
                cache.expire(Duration.ofHours(2));
            }
        } catch (Exception e) {
            log.warn("Failed to load FactCards from ES for case={}: {}", caseId, e.getMessage());
        }
        return list;
    }

    public List<AnalysisModels.QcItem> persistQcItemsIdempotent(InquestContext ctx, List<AnalysisModels.QcItem> incoming) {
        Set<String> ignoredFingerprints = getIgnoredFingerprints(ctx.getDocumentId());
        Map<String, Integer> historicalStatus = loadHistoricalQcStatusByFingerprint(ctx.getDocumentId());

        List<AnalysisModels.QcItem> effective = new ArrayList<>();
        Set<String> seenFp = new HashSet<>();
        for (AnalysisModels.QcItem item : incoming) {
            String fp = PiiMaskUtil.md5Hex(ctx.getDocumentId() + "|" + item.getQaId() + "|" + item.getWrongText() + "|" + item.getCheckType());
            if (!seenFp.add(fp) || ignoredFingerprints.contains(fp)) {
                continue;
            }
            item.setFingerprint(fp);
            item.setResultId("QC_" + fp.substring(0, 12));
            item.setStatus(historicalStatus.getOrDefault(fp, 0));
            effective.add(item);
        }

        try {
            esClient.updateByQuery(u -> u
                    .index(LexGuardConstants.ES_IDX_ANALYSIS_RESULT)
                    .query(q -> q.bool(b -> b
                            .filter(f -> f.term(t -> t.field("document_id").value(ctx.getDocumentId())))
                            .filter(f -> f.term(t -> t.field("module_type").value("QC_ITEM")))
                            .filter(f -> f.term(t -> t.field("status").value(0)))
                    ))
                    .script(s -> s.source("ctx._source.valid_flg = 0"))
                    .refresh(false));

            if (!effective.isEmpty()) {
                BulkRequest.Builder br = new BulkRequest.Builder().refresh(Refresh.True);
                String nowIso = Instant.now().toString();
                for (AnalysisModels.QcItem item : effective) {
                    Map<String, Object> doc = new LinkedHashMap<>();
                    doc.put("result_id", item.getResultId());
                    doc.put("case_id", ctx.getCaseId());
                    doc.put("document_id", ctx.getDocumentId());
                    doc.put("module_type", "QC_ITEM");
                    doc.put("sub_type", String.valueOf(item.getCheckType()));
                    doc.put("qa_id_a", item.getQaId());
                    doc.put("status", item.getStatus());
                    doc.put("valid_flg", 1);
                    doc.put("fingerprint", item.getFingerprint());
                    doc.put("payload_json", objectMapper.writeValueAsString(item));
                    doc.put("update_time", nowIso);
                    br.operations(op -> op.index(i -> i
                            .index(LexGuardConstants.ES_IDX_ANALYSIS_RESULT)
                            .id(item.getResultId())
                            .document(doc)));
                }
                esClient.bulk(br.build());
            }
        } catch (Exception e) {
            log.warn("Failed to persist QC items for docId={}: {}", ctx.getDocumentId(), e.getMessage());
        }
        return effective;
    }

    public List<AnalysisModels.ConflictItem> persistConflictsWithDedup(InquestContext ctx, List<AnalysisModels.ConflictItem> incoming) {
        List<JsonNode> historyDocs = loadHistoricalConflictDocs(ctx.getDocumentId());
        List<AnalysisModels.ConflictItem> finalItems = new ArrayList<>();

        for (AnalysisModels.ConflictItem item : incoming) {
            String fp = PiiMaskUtil.md5Hex(ctx.getDocumentId() + "|" + item.getSubType() + "|" + item.getQaIdA() + "|" + item.getSummary());
            item.setFingerprint(fp);
            List<Float> vec = ragClient.embed(item.getSummary());

            JsonNode matchedHistory = findMatchingConflict(item, vec, historyDocs);
            if (matchedHistory != null) {
                item.setResultId(matchedHistory.path("result_id").asText(""));
                item.setStatus(matchedHistory.path("status").asInt(0));
            } else {
                item.setResultId("CF_" + fp.substring(0, 12));
                item.setStatus(0);
            }
            finalItems.add(item);

            try {
                Map<String, Object> doc = new LinkedHashMap<>();
                doc.put("result_id", item.getResultId());
                doc.put("case_id", ctx.getCaseId());
                doc.put("document_id", ctx.getDocumentId());
                doc.put("module_type", "CONFLICT");
                doc.put("sub_type", item.getSubType());
                doc.put("qa_id_a", item.getQaIdA());
                doc.put("qa_id_b", item.getQaIdB() == null ? "" : item.getQaIdB());
                doc.put("status", item.getStatus());
                doc.put("valid_flg", 1);
                doc.put("fingerprint", item.getFingerprint());
                if (!vec.isEmpty()) {
                    doc.put("summary_vector", vec);
                }
                doc.put("payload_json", objectMapper.writeValueAsString(item));
                doc.put("update_time", Instant.now().toString());

                esClient.index(i -> i
                        .index(LexGuardConstants.ES_IDX_ANALYSIS_RESULT)
                        .id(item.getResultId())
                        .document(doc)
                        .refresh(Refresh.True));
            } catch (Exception e) {
                log.warn("Failed to index conflict {}: {}", item.getResultId(), e.getMessage());
            }
        }
        return finalItems;
    }

    public void persistElementsIdempotent(InquestContext ctx, List<AnalysisModels.ElementCheckItem> elements) {
        if (elements == null || elements.isEmpty()) {
            return;
        }
        try {
            BulkRequest.Builder br = new BulkRequest.Builder().refresh(Refresh.True);
            String nowIso = Instant.now().toString();
            for (AnalysisModels.ElementCheckItem el : elements) {
                String id = "EL_" + ctx.getDocumentId() + "_" + el.getElementCode();
                Map<String, Object> doc = new LinkedHashMap<>();
                doc.put("result_id", id);
                doc.put("case_id", ctx.getCaseId());
                doc.put("document_id", ctx.getDocumentId());
                doc.put("module_type", "ELEMENT");
                doc.put("sub_type", el.getElementCode());
                doc.put("qa_id_a", el.getQaId() == null ? "" : el.getQaId());
                doc.put("status", el.getCoverStatus());
                doc.put("valid_flg", 1);
                doc.put("payload_json", objectMapper.writeValueAsString(el));
                doc.put("update_time", nowIso);
                br.operations(op -> op.index(i -> i
                        .index(LexGuardConstants.ES_IDX_ANALYSIS_RESULT)
                        .id(id)
                        .document(doc)));
            }
            esClient.bulk(br.build());
        } catch (Exception e) {
            log.warn("Failed to persist elements for docId={}: {}", ctx.getDocumentId(), e.getMessage());
        }
    }

    public void disposeResult(String documentId, String resultId, String fingerprint, int status) {
        if (status == 2 && fingerprint != null && !fingerprint.isBlank()) {
            RSet<String> ignSet = redissonClient.getSet(LexGuardConstants.REDIS_IGN_PREFIX + documentId, StringCodec.INSTANCE);
            ignSet.add(fingerprint);
        }
        if (resultId != null && !resultId.isBlank()) {
            try {
                esClient.update(u -> u
                        .index(LexGuardConstants.ES_IDX_ANALYSIS_RESULT)
                        .id(resultId)
                        .doc(Map.of("status", status, "update_time", Instant.now().toString()))
                        .refresh(Refresh.True), Map.class);
            } catch (Exception e) {
                log.warn("Failed to update ES result status for {}: {}", resultId, e.getMessage());
            }
        }
    }

    public Set<String> getIgnoredFingerprints(String documentId) {
        try {
            RSet<String> set = redissonClient.getSet(LexGuardConstants.REDIS_IGN_PREFIX + documentId, StringCodec.INSTANCE);
            return new HashSet<>(set.readAll());
        } catch (Exception e) {
            return Set.of();
        }
    }

    public List<AnalysisModels.ElementCheckItem> loadLatestElements(String documentId) {
        List<AnalysisModels.ElementCheckItem> list = new ArrayList<>();
        try {
            SearchResponse<JsonNode> resp = esClient.search(s -> s
                            .index(LexGuardConstants.ES_IDX_ANALYSIS_RESULT)
                            .size(50)
                            .query(q -> q.bool(b -> b
                                    .filter(f -> f.term(t -> t.field("document_id").value(documentId)))
                                    .filter(f -> f.term(t -> t.field("module_type").value("ELEMENT")))
                                    .filter(f -> f.term(t -> t.field("valid_flg").value(1)))
                            )),
                    JsonNode.class);
            for (Hit<JsonNode> hit : resp.hits().hits()) {
                JsonNode src = hit.source();
                if (src != null && src.hasNonNull("payload_json")) {
                    list.add(objectMapper.readValue(src.path("payload_json").asText(), AnalysisModels.ElementCheckItem.class));
                }
            }
        } catch (Exception e) {
            log.debug("Failed to load latest elements for {}: {}", documentId, e.getMessage());
        }
        return list;
    }

    private JsonNode findMatchingConflict(AnalysisModels.ConflictItem item,
                                          List<Float> incomingVec,
                                          List<JsonNode> historyDocs) {
        Set<String> incomingAnchors = new HashSet<>();
        if (item.getQaIdA() != null && !item.getQaIdA().isBlank()) {
            incomingAnchors.add(item.getQaIdA());
        }
        if (item.getQaIdB() != null && !item.getQaIdB().isBlank()) {
            incomingAnchors.add(item.getQaIdB());
        }

        for (JsonNode hist : historyDocs) {
            String histSub = hist.path("sub_type").asText("");
            if (!histSub.equals(item.getSubType())) {
                continue;
            }
            String hA = hist.path("qa_id_a").asText("");
            String hB = hist.path("qa_id_b").asText("");
            boolean anchorIntersect = (!hA.isEmpty() && incomingAnchors.contains(hA))
                    || (!hB.isEmpty() && incomingAnchors.contains(hB));
            if (!anchorIntersect) {
                continue;
            }
            List<Float> histVec = extractFloatList(hist.path("summary_vector"));
            if (!incomingVec.isEmpty() && !histVec.isEmpty()) {
                if (VectorMathUtil.cosineSimilarity(incomingVec, histVec) >= CONFLICT_DEDUP_COSINE) {
                    return hist;
                }
            } else if (item.getFingerprint().equals(hist.path("fingerprint").asText(""))) {
                return hist;
            }
        }
        return null;
    }

    private List<Float> extractFloatList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<Float> out = new ArrayList<>(node.size());
        for (JsonNode n : node) {
            out.add((float) n.asDouble());
        }
        return out;
    }

    private Map<String, Integer> loadHistoricalQcStatusByFingerprint(String documentId) {
        Map<String, Integer> map = new HashMap<>();
        try {
            SearchResponse<JsonNode> resp = esClient.search(s -> s
                            .index(LexGuardConstants.ES_IDX_ANALYSIS_RESULT)
                            .size(200)
                            .query(q -> q.bool(b -> b
                                    .filter(f -> f.term(t -> t.field("document_id").value(documentId)))
                                    .filter(f -> f.term(t -> t.field("module_type").value("QC_ITEM")))
                            )),
                    JsonNode.class);
            for (Hit<JsonNode> hit : resp.hits().hits()) {
                JsonNode src = hit.source();
                if (src != null && src.hasNonNull("fingerprint")) {
                    map.put(src.path("fingerprint").asText(), src.path("status").asInt(0));
                }
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    private List<JsonNode> loadHistoricalConflictDocs(String documentId) {
        List<JsonNode> list = new ArrayList<>();
        try {
            SearchResponse<JsonNode> resp = esClient.search(s -> s
                            .index(LexGuardConstants.ES_IDX_ANALYSIS_RESULT)
                            .size(100)
                            .query(q -> q.bool(b -> b
                                    .filter(f -> f.term(t -> t.field("document_id").value(documentId)))
                                    .filter(f -> f.term(t -> t.field("module_type").value("CONFLICT")))
                                    .filter(f -> f.term(t -> t.field("valid_flg").value(1)))
                            )),
                    JsonNode.class);
            for (Hit<JsonNode> hit : resp.hits().hits()) {
                if (hit.source() != null) {
                    list.add(hit.source());
                }
            }
        } catch (Exception ignored) {
        }
        return list;
    }
}

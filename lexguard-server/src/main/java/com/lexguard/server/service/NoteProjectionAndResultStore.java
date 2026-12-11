package com.lexguard.server.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.util.PiiMaskUtil;
import com.lexguard.rag.client.BailianEmbeddingClient;
import com.lexguard.server.model.AnalysisModels;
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
 * 笔录投影、事实卡 Cache-Aside（Redis 2h + ES 持久）、以及 L1/L2 结论去重持久化服务：
 * - L1 质检项：按 fingerprint 过滤 lg:ign:{docId}、保留历史“已采纳”状态、本轮消失的旧待处理项软置 valid_flg=0；
 * - L2 矛盾项：同 subType + qaId 锚点集合交集 + text-embedding-v4 余弦相似度 >= 0.80（异常降级 MD5）才合并并继承历史处置状态。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NoteProjectionAndResultStore {

    private static final double CONFLICT_DEDUP_COSINE = 0.80;

    private final ElasticsearchClient esClient;
    private final RedissonClient redissonClient;
    private final BailianEmbeddingClient embeddingClient;
    private final ObjectMapper objectMapper;

    /**
     * 计算与上次投影的增量字数并将最新笔录问答行投影入 ES lg_note_qa（含 ABAC 权限字段）。
     */
    public int projectNoteAndComputeDeltaChars(InquestContext ctx, List<NoteQaVo> lines) {
        int prevTotalChars = loadPreviousNoteCharCount(ctx.getDocumentId());
        int currTotalChars = lines.stream().mapToInt(l -> l.getPlainText().length()).sum();
        int deltaChars = Math.abs(currTotalChars - prevTotalChars);

        try {
            // 先把该笔录历史有效行软置 0，再批量写入本轮最新投影
            esClient.updateByQuery(u -> u
                    .index(LexGuardConstants.ES_IDX_NOTE_QA)
                    .query(q -> q.term(t -> t.field("document_id").value(ctx.getDocumentId())))
                    .script(s -> s.source("ctx._source.valid_flg = 0"))
                    .refresh(false));

            String contentHash = PiiMaskUtil.md5Hex(lines.stream().map(NoteQaVo::getPlainHash).reduce("", String::concat));
            BulkRequest.Builder br = new BulkRequest.Builder().refresh(Refresh.True);
            String nowIso = Instant.now().toString();
            for (NoteQaVo line : lines) {
                String docId = PiiMaskUtil.md5Hex(ctx.getDocumentId() + "|" + line.getQaId() + "|" + line.getSeqNo());
                Map<String, Object> doc = new LinkedHashMap<>();
                doc.put("case_id", ctx.getCaseId());
                doc.put("document_id", ctx.getDocumentId());
                doc.put("qa_id", line.getQaId());
                doc.put("seq_no", line.getSeqNo());
                doc.put("qa_role", line.getQaRole());
                doc.put("person_name", ctx.getPersonName());
                doc.put("org_id", ctx.getOrgId());
                doc.put("org_path", ctx.getOrgPath());
                doc.put("handler_ids", ctx.getHandlerIds());
                doc.put("plain_text", line.getPlainText());
                doc.put("plain_hash", line.getPlainHash());
                doc.put("content_hash", contentHash);
                doc.put("valid_flg", 1);
                doc.put("update_time", nowIso);

                br.operations(op -> op.index(i -> i
                        .index(LexGuardConstants.ES_IDX_NOTE_QA)
                        .id(docId)
                        .document(doc)));
            }
            esClient.bulk(br.build());
        } catch (Exception e) {
            log.warn("Failed to project lg_note_qa for docId={}: {}", ctx.getDocumentId(), e.getMessage());
        }
        return deltaChars == 0 && prevTotalChars == 0 ? currTotalChars : deltaChars;
    }

    /**
     * 保存 FactCard：双写 ES lg_fact_card（持久化权威）+ Redis lg:case:ctx:{caseId}:facts（2h Cache-Aside）。
     */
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

    /**
     * Cache-Aside 拉取同案所有有效笔录的 FactCard（Redis 2h 命中直返，未命中回源 ES lg_fact_card 并回填缓存）。
     */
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

    /**
     * L1 质检项幂等更新：
     * 1) 过滤 lg:ign:{docId} 民警已忽略指纹；
     * 2) 继承历史已采纳状态；
     * 3) 本轮未再出现的旧待处理项软置 valid_flg = 0。
     */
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
            // 将旧待处理项先软删，再 Upsert 本轮有效项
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

    /**
     * L2 矛盾防误藏三条件去重落库：
     * ① 同 subType 且 ② {qaIdA, qaIdB} 集合与历史有交集 且 ③ text-embedding-v4 余弦相似度 >= 0.80（异常降级 MD5）才合并继承历史状态。
     */
    public List<AnalysisModels.ConflictItem> persistConflictsWithDedup(InquestContext ctx, List<AnalysisModels.ConflictItem> incoming) {
        List<JsonNode> historyDocs = loadHistoricalConflictDocs(ctx.getDocumentId());
        List<AnalysisModels.ConflictItem> finalItems = new ArrayList<>();

        for (AnalysisModels.ConflictItem item : incoming) {
            String fp = PiiMaskUtil.md5Hex(ctx.getDocumentId() + "|" + item.getSubType() + "|" + item.getQaIdA() + "|" + item.getSummary());
            item.setFingerprint(fp);
            List<Float> vec = safeEmbed(item.getSummary());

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
            // 条件②：qaId 锚点集合必须存在交集
            String hA = hist.path("qa_id_a").asText("");
            String hB = hist.path("qa_id_b").asText("");
            boolean anchorIntersect = (!hA.isEmpty() && incomingAnchors.contains(hA))
                    || (!hB.isEmpty() && incomingAnchors.contains(hB));
            if (!anchorIntersect) {
                continue;
            }
            // 条件③：向量余弦相似度 >= 0.80（降级 MD5）
            List<Float> histVec = extractFloatList(hist.path("summary_vector"));
            if (!incomingVec.isEmpty() && !histVec.isEmpty()) {
                if (BailianEmbeddingClient.cosineSimilarity(incomingVec, histVec) >= CONFLICT_DEDUP_COSINE) {
                    return hist;
                }
            } else if (item.getFingerprint().equals(hist.path("fingerprint").asText(""))) {
                return hist;
            }
        }
        return null;
    }

    private List<Float> safeEmbed(String text) {
        try {
            return embeddingClient.embed(text);
        } catch (Exception e) {
            log.debug("Conflict summary embedding failed, falling back to MD5: {}", e.getMessage());
            return List.of();
        }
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

    private int loadPreviousNoteCharCount(String documentId) {
        try {
            SearchResponse<JsonNode> resp = esClient.search(s -> s
                            .index(LexGuardConstants.ES_IDX_NOTE_QA)
                            .size(500)
                            .query(q -> q.bool(b -> b
                                    .filter(f -> f.term(t -> t.field("document_id").value(documentId)))
                                    .filter(f -> f.term(t -> t.field("valid_flg").value(1)))
                            )),
                    JsonNode.class);
            int total = 0;
            for (Hit<JsonNode> hit : resp.hits().hits()) {
                if (hit.source() != null) {
                    total += hit.source().path("plain_text").asText("").length();
                }
            }
            return total;
        } catch (Exception e) {
            return 0;
        }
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

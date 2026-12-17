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
 * AI 分析结论持久化与幂等去重存储服务（独占 ES {@code lg_fact_card} / {@code lg_analysis_result} + Redis 缓存与忽略集）。
 *
 * <p>核心解决反复保存/重跑分析时的三大一致性难题：
 * <ol>
 *   <li><b>事实卡 Cache-Aside（Redis 2h + ES 持久）</b>：
 *       写入时先写 ES（{@code Refresh.True}）再同步更新案件级 Redis Hash（2h TTL）；
 *       读取同案全量事实卡时优先命中 Redis Hash，未命中或异常时回源 ES 并回填缓存。</li>
 *   <li><b>L1 质检项按 MD5 指纹幂等 Upsert</b>：
 *       指纹为 {@code md5(docId | qaId | wrongText | checkType)}；先剔除本批重复与 Redis 永久忽略集 {@code lg:ign:{docId}}，
 *       再从 ES 继承历史处置状态（防止已采纳/已忽略项被重跑重置为待处理），最后将旧的待处理项（{@code status=0}）软置 {@code valid_flg=0}
 *       并批量覆盖写入最新有效项。</li>
 *   <li><b>L2 矛盾防误藏三条件语义去重</b>：
 *       大模型重跑时对同一矛盾的摘要措辞会微调，仅靠 MD5 会反复重报，仅靠向量又易误合不同位置的真矛盾；
 *       因此必须<b>同时满足</b>：① 同 {@code subType} + ② {@code qaIdA/qaIdB} 锚点存在交集 + ③ 经 8084 {@code /internal/rag/embed}
 *       计算余弦相似度 &gt;= 0.80（向量异常时降级精确 MD5）才视为同一历史矛盾并继承原 {@code resultId} 与处置状态。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnalysisResultStore {

    /** L2 矛盾语义去重的余弦相似度判定阈值 */
    private static final double CONFLICT_DEDUP_COSINE = 0.80;

    private final ElasticsearchClient esClient;
    private final RedissonClient redissonClient;
    private final RagInternalClient ragClient;
    private final ObjectMapper objectMapper;

    /**
     * 持久化单份笔录的结构化事实卡（Cache-Aside 写路径：先落 ES 持久化，再更新 2h Redis Hash 缓存）。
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

            // 以 documentId 作为主键幂等覆盖，并立即 Refresh 确保紧接着的图谱重建与 L2 检索可见
            esClient.index(i -> i
                    .index(LexGuardConstants.ES_IDX_FACT_CARD)
                    .id(factCard.getDocumentId())
                    .document(esDoc)
                    .refresh(Refresh.True));

            // 同步刷新案件级 Redis Hash（field=documentId, value=json），设置 2 小时 TTL 防止冷案长驻内存
            String redisKey = String.format(LexGuardConstants.REDIS_CASE_FACTS_FMT, factCard.getCaseId());
            RMap<String, String> cache = redissonClient.getMap(redisKey, StringCodec.INSTANCE);
            cache.put(factCard.getDocumentId(), json);
            cache.expire(Duration.ofHours(2));
        } catch (Exception e) {
            log.warn("Failed to save FactCard docId={}: {}", factCard.getDocumentId(), e.getMessage());
        }
    }

    /**
     * 加载同案全部有效笔录的事实卡列表（Cache-Aside 读路径：Redis 2h Hash 优先，未命中回源 ES 并回填缓存）。
     */
    public List<AnalysisModels.FactCard> loadCaseFactCards(String caseId) {
        String redisKey = String.format(LexGuardConstants.REDIS_CASE_FACTS_FMT, caseId);
        List<AnalysisModels.FactCard> list = new ArrayList<>();
        // 1. 优先读 Redis Hash，命中直接反序列化返回，避免高频全案检索打穿 ES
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

        // 2. 缓存未命中或 Redis 异常：回源 ES lg_fact_card 拉取有效事实卡并回填 Redis 2h 缓存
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
     * 幂等落库 L0+L1 质检项（错别字/语境规范/涉法表述）。
     *
     * <p>完整处理步骤：
     * <ol>
     *   <li>按 {@code md5(docId|qaId|wrongText|checkType)} 生成确定性指纹；</li>
     *   <li>过滤本批内重复指纹及 Redis 永久忽略集（民警点过“忽略”的项永不再弹）；</li>
     *   <li>从 ES 查询历史同指纹状态并继承（避免已采纳/已处理项重跑后退回待处理 {@code status=0}）；</li>
     *   <li>将当前文档旧的待处理质检项（{@code status=0}）软置 {@code valid_flg=0}（清理已被改掉的过期告警，同时保留历史已处置留痕），
     *       再用 {@code BulkRequest(Refresh.True)} 覆盖写入本轮有效项。</li>
     * </ol>
     */
    public List<AnalysisModels.QcItem> persistQcItemsIdempotent(InquestContext ctx, List<AnalysisModels.QcItem> incoming) {
        Set<String> ignoredFingerprints = getIgnoredFingerprints(ctx.getDocumentId());
        Map<String, Integer> historicalStatus = loadHistoricalQcStatusByFingerprint(ctx.getDocumentId());

        List<AnalysisModels.QcItem> effective = new ArrayList<>();
        Set<String> seenFp = new HashSet<>();
        for (AnalysisModels.QcItem item : incoming) {
            // 指纹绑定文档、问答行、原文错误片段与检查类型（与 PrintComplianceService 计算口径完全一致）
            String fp = PiiMaskUtil.md5Hex(ctx.getDocumentId() + "|" + item.getQaId() + "|" + item.getWrongText() + "|" + item.getCheckType());
            if (!seenFp.add(fp) || ignoredFingerprints.contains(fp)) {
                continue;
            }
            item.setFingerprint(fp);
            item.setResultId("QC_" + fp.substring(0, 12));
            // 若历史已被民警处置（如 status=1 已采纳），继承原状态而非重置为 0
            item.setStatus(historicalStatus.getOrDefault(fp, 0));
            effective.add(item);
        }

        try {
            // 先把旧轮次仍处于「待处理(status=0)」的告警软置无效，避免民警改正笔录后残留“幽灵告警”；
            // 已采纳/已忽略的历史记录不受影响，完整保留操作留痕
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
                // 批量 Upsert 本轮有效质检项（确定性 ID 覆盖并将 valid_flg 恢复为 1）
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
     * L2 矛盾项语义去重与幂等持久化（防误藏三条件去重）。
     *
     * <p>对每条新检出矛盾调 8084 {@code /internal/rag/embed} 生成摘要向量，与 ES 历史有效矛盾做三条件比对：
     * 命中历史同源矛盾时复用原 {@code resultId} 与民警历史处置状态 {@code status}（如已核实/已忽略）；
     * 未命中则分配新 {@code CF_<md5前12位>} 并落库同时保存 {@code summary_vector} 供后续轮次比对。
     */
    public List<AnalysisModels.ConflictItem> persistConflictsWithDedup(InquestContext ctx, List<AnalysisModels.ConflictItem> incoming) {
        List<JsonNode> historyDocs = loadHistoricalConflictDocs(ctx.getDocumentId());
        List<AnalysisModels.ConflictItem> finalItems = new ArrayList<>();

        for (AnalysisModels.ConflictItem item : incoming) {
            String fp = PiiMaskUtil.md5Hex(ctx.getDocumentId() + "|" + item.getSubType() + "|" + item.getQaIdA() + "|" + item.getSummary());
            item.setFingerprint(fp);
            // 通过 8084 rag-server 获取摘要语义向量（若嵌入服务异常返回空列表，后续自动降级为 MD5 比对）
            List<Float> vec = ragClient.embed(item.getSummary());

            JsonNode matchedHistory = findMatchingConflict(item, vec, historyDocs);
            if (matchedHistory != null) {
                // 判定为同一历史矛盾：复用历史 ID 与处置状态，不重复弹出打扰民警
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
                    // 持久化摘要向量，供下一轮重跑分析执行语义去重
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

    /**
     * 幂等批量覆盖落库 L1-W2 产出的六要素覆盖核查结果（主键 {@code EL_{docId}_{elementCode}}），
     * 供前端要素面板与打印前合规检查 {@link com.lexguard.ai.service.pipeline.PrintComplianceService} 读取。
     */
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

    /**
     * 记录民警对质检项/矛盾项的人工处置动作（{@code status}: 1=采纳/核实，2=忽略）。
     *
     * <p>当 {@code status == 2}（忽略）时，额外将指纹写入文档级 Redis 忽略集 {@code lg:ign:{docId}}，
     * 使后续 L0/L1 分析与打印前合规门禁均自动跳过该条误报。
     */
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

    /**
     * 读取指定笔录已被民警忽略的质检项指纹集合（Redis 异常时安全降级返回空集，不阻塞主链路）。
     */
    public Set<String> getIgnoredFingerprints(String documentId) {
        try {
            RSet<String> set = redissonClient.getSet(LexGuardConstants.REDIS_IGN_PREFIX + documentId, StringCodec.INSTANCE);
            return new HashSet<>(set.readAll());
        } catch (Exception e) {
            return Set.of();
        }
    }

    /**
     * 从 ES 加载指定笔录最近一次有效的六要素覆盖核查列表（供打印前必填要素缺失门禁使用）。
     */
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

    /**
     * L2 矛盾防误藏三条件匹配器（三个条件必须全部满足才判定为同一历史矛盾）：
     * <ol>
     *   <li><b>条件 1（同子类型）</b>：{@code hist.sub_type == item.subType}；</li>
     *   <li><b>条件 2（qaId 锚点交集）</b>：新旧矛盾涉及的 {@code {qaIdA, qaIdB}} 集合存在至少一个公共行号，防止把不同供述位置的不同矛盾误合隐藏；</li>
     *   <li><b>条件 3（语义余弦 &gt;= 0.80，异常降级 MD5）</b>：新旧摘要向量均非空时要求余弦相似度 &gt;= 0.80；
     *       任一侧缺失向量（如 8084 嵌入服务暂不可用）时降级为精确 MD5 指纹相等判定。</li>
     * </ol>
     */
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
            // 条件 1：矛盾子类型必须一致
            String histSub = hist.path("sub_type").asText("");
            if (!histSub.equals(item.getSubType())) {
                continue;
            }
            // 条件 2：问答行锚点集合必须存在交集（防不同位置的真矛盾被错误吞并）
            String hA = hist.path("qa_id_a").asText("");
            String hB = hist.path("qa_id_b").asText("");
            boolean anchorIntersect = (!hA.isEmpty() && incomingAnchors.contains(hA))
                    || (!hB.isEmpty() && incomingAnchors.contains(hB));
            if (!anchorIntersect) {
                continue;
            }
            // 条件 3：优先计算摘要向量余弦相似度 >= 0.80；无向量时降级精确 MD5 比对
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

    /** 将 ES 文档中存储的 JSON 浮点数组转换为 Java {@code List<Float>} 向量 */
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

    /** 查询指定笔录全量历史 QC 项的「指纹 -> 处置状态」映射，用于重跑时继承民警人工处置结果 */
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

    /** 查询指定笔录当前全部有效的历史矛盾文档（含 {@code summary_vector}），供三条件语义去重使用 */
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

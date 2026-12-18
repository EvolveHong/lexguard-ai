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
import com.lexguard.common.model.NoteQaVo;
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
 *       指纹为 {@code md5(docId | qaId | wrongText | checkType)}；剔除本批重复与 Redis 永久忽略集 {@code lg:ign:{docId}} 后，
 *       将旧轮次质检项软置 {@code valid_flg=0} 并批量覆盖写入本轮结果。
 *       <b>质检项只有“待处理 / 已忽略”两种持久状态</b>：“采纳”的本质是修改正文，正文改好后下一轮扫描自然不再命中，
 *       因此不存在也不允许继承“已采纳”状态（否则会出现“标着已采纳、原文却没改”的状态分裂）。</li>
 *   <li><b>L2 矛盾防误藏三条件语义去重</b>：
 *       大模型重跑时对同一矛盾的摘要措辞会微调，仅靠 MD5 会反复重报，仅靠向量又易误合不同位置的真矛盾；
 *       因此必须<b>同时满足</b>：① 同 {@code subType} + ② {@code qaIdA/qaIdB} 锚点存在交集 + ③ 经 {@code rag-server} 的 {@code /internal/rag/embed}
 *       计算余弦相似度 &gt;= 0.80（向量异常时降级精确 MD5）才视为同一历史矛盾并继承原 {@code resultId} 与处置状态。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnalysisResultStore {

    /** L2 矛盾语义去重的余弦相似度判定阈值 */
    private static final double CONFLICT_DEDUP_COSINE = 0.80;
    /** 质检项上下文锚点指纹在错词左右各采集的非空白字符数（抗前文增删偏移漂移，且对同行同词两处互不干扰） */
    private static final int FP_CONTEXT_WINDOW = 4;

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
     * 质检项“上下文锚点级”指纹：{@code md5(docId|qaId|checkType|leftCtx(4)|wrongText|rightCtx(4)|sameCtxOrd)}。
     *
     * <p>对标 SonarQube / LanguageTool 上下文锚定诊断模型，同时解决全部并发与重复词边界：
     * <ul>
     *   <li><b>同行多处相同错词不互吞</b>：前后文窗口不同则指纹不同，各自独立展示；</li>
     *   <li><b>完全免疫前文编辑/采纳导致的序号与偏移漂移</b>：无论先采纳前处再忽略后处，还是先忽略后处再采纳前处，后处上下文窗口不变，指纹 100% 恒定；</li>
     *   <li><b>精准忽略不误伤新错</b>：忽略只作用于该上下文处的错词，后来同行别处新写出同样错词会生成新指纹正常提示；</li>
     *   <li><b>极端重复粘贴兜底</b>：若同行出现前后 4 字都完全一致的连续复制错词，追加 {@code sameCtxOrd} 打破平局。</li>
     * </ul>
     * L0 首推、L1 落库、手动处置、刷新回显与打印门禁五处必须严格复用本方法。
     */
    public static String qcFingerprint(String documentId, String qaId, String wrongText, int checkType,
                                       String lineText, int startOffset) {
        String safeDoc = documentId == null ? "" : documentId;
        String safeQa = qaId == null ? "" : qaId;
        String safeWrong = wrongText == null ? "" : wrongText;
        String leftCtx = "";
        String rightCtx = "";
        int sameCtxOrd = 0;
        if (lineText != null && !safeWrong.isEmpty()) {
            int pos = resolveExactOffset(lineText, safeWrong, startOffset);
            if (pos >= 0) {
                leftCtx = extractContextWindow(lineText, pos, false);
                rightCtx = extractContextWindow(lineText, pos + safeWrong.length(), true);
                int from = 0;
                int idx;
                while ((idx = lineText.indexOf(safeWrong, from)) >= 0 && idx < pos) {
                    if (leftCtx.equals(extractContextWindow(lineText, idx, false))
                            && rightCtx.equals(extractContextWindow(lineText, idx + safeWrong.length(), true))) {
                        sameCtxOrd++;
                    }
                    from = idx + 1;
                }
            }
        }
        return PiiMaskUtil.md5Hex(safeDoc + "|" + safeQa + "|" + checkType + "|"
                + leftCtx + "|" + safeWrong + "|" + rightCtx + "|" + sameCtxOrd);
    }

    /**
     * 将质检诊断列表与最新权威笔录正文对账（OCC 乐观并发核验 + 偏移重对齐）：
     * <ul>
     *   <li>目标问答行已被删除，或 {@code wrongText} 在最新正文中已不存在（例如在 L1 分析期间已被民警采纳替换或手动改掉）：直接丢弃，杜绝过期告警回魂；</li>
     *   <li>仍存在于最新正文中的有效告警：同步将 {@code [startOffset, endOffset)} 重校准为最新正文中的精确坐标。</li>
     * </ul>
     */
    public static List<AnalysisModels.QcItem> reconcileQcAgainstLines(List<AnalysisModels.QcItem> items,
                                                                      List<NoteQaVo> authoritativeLines) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        if (authoritativeLines == null || authoritativeLines.isEmpty()) {
            return items;
        }
        Map<String, String> lineTextByQa = lineTextIndex(authoritativeLines);
        List<AnalysisModels.QcItem> valid = new ArrayList<>(items.size());
        for (AnalysisModels.QcItem item : items) {
            String lineText = lineTextByQa.get(item.getQaId());
            if (lineText == null) {
                continue;
            }
            String wrong = item.getWrongText();
            if (wrong != null && !wrong.isBlank()) {
                int pos = resolveExactOffset(lineText, wrong, item.getStartOffset());
                String matched = wrong;
                if (pos < 0 && !wrong.equals(wrong.trim())) {
                    matched = wrong.trim();
                    pos = resolveExactOffset(lineText, matched, item.getStartOffset());
                }
                if (pos < 0) {
                    // 该错词在最新权威正文中已不存在（已被采纳替换或手动修正），丢弃过期诊断
                    continue;
                }
                item.setStartOffset(pos);
                item.setEndOffset(pos + matched.length());
                item.setLocateFlg(1);
            } else {
                int s = Math.clamp(item.getStartOffset(), 0, lineText.length());
                int e = Math.clamp(item.getEndOffset(), s, lineText.length());
                item.setStartOffset(s);
                item.setEndOffset(e);
            }
            valid.add(item);
        }
        return valid;
    }

    /** 在单行正文中定位 {@code target} 离 {@code hintStart} 最近的精确出现下标；不存在返回 -1 */
    public static int resolveExactOffset(String lineText, String target, int hintStart) {
        if (lineText == null || target == null || target.isEmpty()) {
            return -1;
        }
        if (hintStart >= 0 && hintStart + target.length() <= lineText.length()
                && lineText.startsWith(target, hintStart)) {
            return hintStart;
        }
        int anchor = Math.max(0, hintStart);
        int bestIdx = -1;
        int bestDist = Integer.MAX_VALUE;
        int from = 0;
        while (from <= lineText.length() - target.length()) {
            int idx = lineText.indexOf(target, from);
            if (idx < 0) {
                break;
            }
            int dist = Math.abs(idx - anchor);
            if (dist < bestDist) {
                bestDist = dist;
                bestIdx = idx;
            }
            from = idx + 1;
        }
        return bestIdx;
    }

    /** 采集错词左侧或右侧最多 {@value #FP_CONTEXT_WINDOW} 个非空白字符作为稳定上下文锚点 */
    private static String extractContextWindow(String text, int boundary, boolean forward) {
        StringBuilder sb = new StringBuilder(FP_CONTEXT_WINDOW);
        if (forward) {
            for (int i = Math.max(0, boundary); i < text.length() && sb.length() < FP_CONTEXT_WINDOW; i++) {
                char c = text.charAt(i);
                if (!Character.isWhitespace(c)) {
                    sb.append(c);
                }
            }
        } else {
            for (int i = Math.min(text.length(), boundary) - 1; i >= 0 && sb.length() < FP_CONTEXT_WINDOW; i--) {
                char c = text.charAt(i);
                if (!Character.isWhitespace(c)) {
                    sb.append(c);
                }
            }
            sb.reverse();
        }
        return sb.toString();
    }

    /** 构造 {@code qaId -> 正文} 索引，供指纹计算查找所在行文本 */
    private static Map<String, String> lineTextIndex(List<NoteQaVo> lines) {
        Map<String, String> map = new HashMap<>();
        if (lines != null) {
            for (NoteQaVo l : lines) {
                map.put(l.getQaId(), l.getPlainText());
            }
        }
        return map;
    }

    /**
     * 对 L0 刚扫出的确定性硬错字赋予指纹并执行忽略集过滤（确保 {@code QC_TYPO_RULE} 首推不闪现已忽略词条，
     * 且首推瞬间点击“忽略”已具备有效 {@code resultId/fingerprint}）。仍能在正文中扫到的项一律为待处理。
     */
    public List<AnalysisModels.QcItem> filterAndEnrichL0Items(String documentId, List<AnalysisModels.QcItem> items,
                                                              List<NoteQaVo> lines) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        Set<String> ignored = getIgnoredFingerprints(documentId);
        Map<String, String> lineText = lineTextIndex(lines);
        List<AnalysisModels.QcItem> out = new ArrayList<>();
        Set<String> seenFp = new HashSet<>();
        for (AnalysisModels.QcItem item : items) {
            String fp = qcFingerprint(documentId, item.getQaId(), item.getWrongText(), item.getCheckType(),
                    lineText.get(item.getQaId()), item.getStartOffset());
            item.setFingerprint(fp);
            item.setResultId("QC_" + fp.substring(0, 12));
            if (!seenFp.add(fp) || ignored.contains(fp)) {
                continue;
            }
            item.setStatus(0);
            out.add(item);
        }
        return out;
    }

    /**
     * 幂等落库 L0+L1 质检项（错别字/语境规范/涉法表述）。
     *
     * <p>完整处理步骤：
     * <ol>
     *   <li>按 {@code md5(docId|qaId|wrongText|checkType)} 生成确定性指纹；</li>
     *   <li>过滤本批内重复指纹及 Redis 永久忽略集（民警点过“忽略”的项永不再弹）；</li>
     *   <li>本轮仍在正文中被检出的项一律为待处理（{@code status=0}），不继承任何“已采纳”状态；</li>
     *   <li>先将当前文档旧轮次所有 {@code QC_ITEM} 软置 {@code valid_flg=0}（清理已修复的过时告警，同时完整保留历史处置记录供指纹继承与审计），
     *       再用 {@code BulkRequest(Refresh.True)} 覆盖写入本轮有效项（{@code valid_flg=1}）。</li>
     * </ol>
     */
    public List<AnalysisModels.QcItem> persistQcItemsIdempotent(InquestContext ctx, List<AnalysisModels.QcItem> incoming,
                                                                List<NoteQaVo> lines) {
        Set<String> ignoredFingerprints = getIgnoredFingerprints(ctx.getDocumentId());
        Map<String, String> lineText = lineTextIndex(lines);

        List<AnalysisModels.QcItem> effective = new ArrayList<>();
        Set<String> seenFp = new HashSet<>();
        for (AnalysisModels.QcItem item : incoming) {
            // 指纹绑定文档、问答行、错误片段、检查类型与“第几次出现”（与 L0 首推、打印门禁口径完全一致）
            String fp = qcFingerprint(ctx.getDocumentId(), item.getQaId(), item.getWrongText(), item.getCheckType(),
                    lineText.get(item.getQaId()), item.getStartOffset());
            if (!seenFp.add(fp) || ignoredFingerprints.contains(fp)) {
                continue;
            }
            item.setFingerprint(fp);
            item.setResultId("QC_" + fp.substring(0, 12));
            item.setStatus(0);
            effective.add(item);
        }

        try {
            // 将旧轮次全部 QC_ITEM 软置 valid_flg=0（历史处置 status 仍完整留在 ES 中可追溯，且刷新页面只回显本轮有效项）
            esClient.updateByQuery(u -> u
                    .index(LexGuardConstants.ES_IDX_ANALYSIS_RESULT)
                    .query(q -> q.bool(b -> b
                            .filter(f -> f.term(t -> t.field("document_id").value(ctx.getDocumentId())))
                            .filter(f -> f.term(t -> t.field("module_type").value("QC_ITEM")))
                            .filter(f -> f.term(t -> t.field("valid_flg").value(1)))
                    ))
                    .script(s -> s.source("ctx._source.valid_flg = 0"))
                    .refresh(effective.isEmpty()));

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
     * <p>对每条新检出矛盾调用 {@code rag-server} 的 {@code /internal/rag/embed} 生成摘要向量，与 ES 历史有效矛盾做三条件比对：
     * 命中历史同源矛盾时复用原 {@code resultId} 与民警历史处置状态 {@code status}（如已核实/已忽略）；
     * 未命中则分配新 {@code CF_<md5前12位>} 并落库同时保存 {@code summary_vector} 供后续轮次比对。
     */
    public List<AnalysisModels.ConflictItem> persistConflictsWithDedup(InquestContext ctx, List<AnalysisModels.ConflictItem> incoming) {
        List<JsonNode> historyDocs = loadHistoricalConflictDocs(ctx.getDocumentId());
        List<AnalysisModels.ConflictItem> finalItems = new ArrayList<>();

        // 先将当前文档旧轮次有效矛盾软置 valid_flg=0（历史记录仍保留在 ES 供跨轮次三条件语义继承，避免已核销矛盾在刷新回显中幽灵残留）
        try {
            esClient.updateByQuery(u -> u
                    .index(LexGuardConstants.ES_IDX_ANALYSIS_RESULT)
                    .query(q -> q.bool(b -> b
                            .filter(f -> f.term(t -> t.field("document_id").value(ctx.getDocumentId())))
                            .filter(f -> f.term(t -> t.field("module_type").value("CONFLICT")))
                            .filter(f -> f.term(t -> t.field("valid_flg").value(1)))
                    ))
                    .script(s -> s.source("ctx._source.valid_flg = 0"))
                    .refresh(incoming == null || incoming.isEmpty()));
        } catch (Exception e) {
            log.warn("Failed to soft-invalidate old conflicts for docId={}: {}", ctx.getDocumentId(), e.getMessage());
        }

        if (incoming == null || incoming.isEmpty()) {
            return finalItems;
        }

        for (AnalysisModels.ConflictItem item : incoming) {
            String fp = PiiMaskUtil.md5Hex(ctx.getDocumentId() + "|" + item.getSubType() + "|" + item.getQaIdA() + "|" + item.getSummary());
            item.setFingerprint(fp);
            // 通过 rag-server 获取摘要语义向量（若嵌入服务异常返回空列表，后续自动降级为 MD5 比对）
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
     * 从 ES 加载指定笔录最近一次有效落盘的分析结果快照（质检项、六要素、事实卡、矛盾项），
     * 并与 MySQL 当前权威正文做对账：自动剔除已被采纳替换/手动改掉的过期质检项与已被忽略的指纹，
     * 同步重校准幸存项偏移，确保刷新页面或切回笔录时视图与正文 100% 一致。
     */
    public Map<String, Object> loadLatestAnalysisSnapshot(String documentId, List<NoteQaVo> authoritativeLines) {
        List<AnalysisModels.QcItem> rawQcItems = new ArrayList<>();
        List<AnalysisModels.ElementCheckItem> elements = new ArrayList<>();
        List<AnalysisModels.ConflictItem> conflicts = new ArrayList<>();
        AnalysisModels.FactCard factCard = null;
        try {
            SearchResponse<JsonNode> resp = esClient.search(s -> s
                            .index(LexGuardConstants.ES_IDX_ANALYSIS_RESULT)
                            .size(200)
                            .query(q -> q.bool(b -> b
                                    .filter(f -> f.term(t -> t.field("document_id").value(documentId)))
                                    .filter(f -> f.term(t -> t.field("valid_flg").value(1)))
                            )),
                    JsonNode.class);
            for (Hit<JsonNode> hit : resp.hits().hits()) {
                JsonNode src = hit.source();
                if (src == null || !src.hasNonNull("payload_json")) {
                    continue;
                }
                String moduleType = src.path("module_type").asText("");
                int currentStatus = src.path("status").asInt(0);
                String payload = src.path("payload_json").asText();
                switch (moduleType) {
                    case "QC_ITEM" -> {
                        AnalysisModels.QcItem item = objectMapper.readValue(payload, AnalysisModels.QcItem.class);
                        if (currentStatus == 2) {
                            continue;
                        }
                        item.setStatus(0);
                        rawQcItems.add(item);
                    }
                    case "ELEMENT" -> elements.add(objectMapper.readValue(payload, AnalysisModels.ElementCheckItem.class));
                    case "CONFLICT" -> {
                        AnalysisModels.ConflictItem c = objectMapper.readValue(payload, AnalysisModels.ConflictItem.class);
                        c.setStatus(currentStatus);
                        conflicts.add(c);
                    }
                    default -> {
                    }
                }
            }
            elements.sort(java.util.Comparator.comparing(e -> e.getElementCode() == null ? "" : e.getElementCode()));
        } catch (Exception e) {
            log.debug("Failed to load latest analysis results for {}: {}", documentId, e.getMessage());
        }

        // 将 ES 加载出的质检项与当前 MySQL 权威正文对账：已修正的错词直接过滤，幸存项重算最新偏移与指纹并剔除已忽略项
        List<AnalysisModels.QcItem> reconciled = reconcileQcAgainstLines(rawQcItems, authoritativeLines);
        Set<String> ignored = getIgnoredFingerprints(documentId);
        Map<String, String> lineText = lineTextIndex(authoritativeLines);
        List<AnalysisModels.QcItem> qcItems = new ArrayList<>();
        Set<String> seenFp = new HashSet<>();
        for (AnalysisModels.QcItem item : reconciled) {
            String fp = qcFingerprint(documentId, item.getQaId(), item.getWrongText(), item.getCheckType(),
                    lineText.get(item.getQaId()), item.getStartOffset());
            if (!seenFp.add(fp) || ignored.contains(fp)) {
                continue;
            }
            item.setFingerprint(fp);
            item.setResultId("QC_" + fp.substring(0, 12));
            qcItems.add(item);
        }

        try {
            var fcResp = esClient.get(g -> g.index(LexGuardConstants.ES_IDX_FACT_CARD).id(documentId), JsonNode.class);
            if (fcResp.found() && fcResp.source() != null && fcResp.source().hasNonNull("fact_card_json")) {
                factCard = objectMapper.readValue(fcResp.source().path("fact_card_json").asText(), AnalysisModels.FactCard.class);
            }
        } catch (Exception e) {
            log.debug("Failed to load latest FactCard for {}: {}", documentId, e.getMessage());
        }

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("documentId", documentId);
        snapshot.put("qcItems", qcItems);
        snapshot.put("elements", elements);
        snapshot.put("factCard", factCard);
        snapshot.put("conflicts", conflicts);
        return snapshot;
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
     *       任一侧缺失向量（如 {@code rag-server} 嵌入服务暂不可用）时降级为精确 MD5 指纹相等判定。</li>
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

    /** 查询指定笔录全部历史矛盾文档（含 {@code summary_vector}，不限 {@code valid_flg} 以便跨轮次继承已忽略/已核实处置态） */
    private List<JsonNode> loadHistoricalConflictDocs(String documentId) {
        List<JsonNode> list = new ArrayList<>();
        try {
            SearchResponse<JsonNode> resp = esClient.search(s -> s
                            .index(LexGuardConstants.ES_IDX_ANALYSIS_RESULT)
                            .size(100)
                            .query(q -> q.bool(b -> b
                                    .filter(f -> f.term(t -> t.field("document_id").value(documentId)))
                                    .filter(f -> f.term(t -> t.field("module_type").value("CONFLICT")))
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

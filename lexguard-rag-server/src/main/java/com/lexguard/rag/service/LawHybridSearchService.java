package com.lexguard.rag.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.MgetResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.json.JsonData;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.rag.client.BailianEmbeddingClient;
import com.lexguard.rag.client.BailianQueryRewriteClient;
import com.lexguard.rag.client.BailianRerankerClient;
import com.lexguard.rag.entity.LawDocEntity;
import com.lexguard.rag.mapper.LawDocMapper;
import com.lexguard.rag.model.LawChildChunk;
import com.lexguard.rag.model.LawParentChunk;
import com.lexguard.rag.model.LawSearchHit;
import com.lexguard.rag.model.LawSearchTrace;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 法律垂直混合检索与精排服务（lexguard-rag-server 8084 独占执行）：
 * 1) qwen-flash 意图分流与忠实改写（ARTICLE_LOOKUP 提取目标法名/中文条号；FACT_SEARCH 口语转法言法语）；
 * 2) Self-Query 确定性路由（仅 ARTICLE_LOOKUP）：按 lg_law_doc 生效目录对齐法名并下推 law_code 过滤（库内未收录直接短路返回空，
 *    绝不拿近名法典同条号充数），叠加 article_no 精确直查路保送主法条（不对 article_no 做硬过滤防漏单行司法解释）；
 * 3) ES lg_law_child 双路召回（IK BM25 Query Expansion Top-30 + 1024维 kNN Top-30），均强制三重过期 Filter；
 * 4) 单路按 parent_id 首次命中去重 + 应用层加权 RRF（K=60，ARTICLE_LOOKUP 下 BM25 1.5x）融合取 Top-20 回表 mget 完整父块；
 * 5) 切换毫秒窗口防重：按 lawCode + articleNo 取 effective_date 最新版本；
 * 6) qwen3-rerank（带场景 instruct）精排输出 Top-K（默认 5），超时优雅降级为 RRF 顺序。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LawHybridSearchService {

    private static final int RECALL_TOP_N = 30;
    private static final int RRF_TOP_N = 20;
    private static final double RRF_K = 60.0;
    private static final double RRF_BM25_WEIGHT_DEFAULT = 1.0;
    private static final double RRF_BM25_WEIGHT_LOOKUP = 1.5;
    private static final double RRF_KNN_WEIGHT = 1.0;
    private static final double RRF_EXACT_ARTICLE_BOOST = 2.0 / (RRF_K + 1.0);
    private static final String STATUS_ACTIVE = "ACTIVE";

    private static final String RERANK_INSTRUCT_LOOKUP =
            "精准定位问句所指特定法律及具体条号的条文原文及其对应司法解释；法律名称不一致（如刑法与刑事诉讼法）或条号无关的条文必须判定为不相关。";
    private static final String RERANK_INSTRUCT_FACT =
            "检索与公安办案问句的案情事实、行为要件或法律问题最相关的现行有效法条与司法解释；若问句明确指定了法律名称或条号，不同法律或无关条文应判为低相关性。";

    private final ElasticsearchClient esClient;
    private final LawDocMapper lawDocMapper;
    private final BailianQueryRewriteClient rewriteClient;
    private final BailianEmbeddingClient embeddingClient;
    private final BailianRerankerClient rerankerClient;

    public LawSearchTrace search(String rawQuery, List<String> recentTurns, int topK, boolean enableRewrite) {
        return search(rawQuery, recentTurns, topK, enableRewrite, null, null);
    }

    public LawSearchTrace search(String rawQuery,
                                 List<String> recentTurns,
                                 int topK,
                                 boolean enableRewrite,
                                 String callerTargetLawName,
                                 String callerTargetArticleNo) {
        long start = System.currentTimeMillis();
        int k = topK > 0 ? topK : 5;
        String cleanRaw = rawQuery == null ? "" : rawQuery.trim();
        String cleanCallerLaw = callerTargetLawName == null
                ? ""
                : callerTargetLawName.replace("《", "").replace("》", "").trim();
        String cleanCallerArt = callerTargetArticleNo == null ? "" : callerTargetArticleNo.trim();

        if (cleanRaw.isEmpty() && cleanCallerLaw.isEmpty() && cleanCallerArt.isEmpty()) {
            return LawSearchTrace.builder()
                    .rawQuery("")
                    .queryType(BailianQueryRewriteClient.QUERY_TYPE_BYPASSED)
                    .targetLawName("")
                    .targetArticleNo("")
                    .filterNote("")
                    .rewrittenQuery("")
                    .keywords(List.of())
                    .exactArticleHitCount(0)
                    .bm25HitCount(0)
                    .knnHitCount(0)
                    .rrfCandidateCount(0)
                    .rerankUsed(false)
                    .costMs(System.currentTimeMillis() - start)
                    .results(List.of())
                    .build();
        }

        String effectiveRaw = !cleanRaw.isEmpty()
                ? cleanRaw
                : (cleanCallerLaw + cleanCallerArt).trim();
        String queryType = BailianQueryRewriteClient.QUERY_TYPE_BYPASSED;
        String targetLawName = "";
        String targetArticleNo = "";
        String filterNote = "";
        String rewrittenQuery = effectiveRaw;
        List<String> keywords = List.of();

        if (enableRewrite) {
            BailianQueryRewriteClient.RewriteResult rw = rewriteClient.rewrite(effectiveRaw, recentTurns);
            queryType = rw.queryType();
            targetLawName = rw.targetLawName();
            targetArticleNo = rw.targetArticleNo();
            rewrittenQuery = rw.rewrittenQuery();
            keywords = rw.keywords();
        } else if (!cleanCallerLaw.isEmpty() || !cleanCallerArt.isEmpty()) {
            // MCP 工具（8081 大模型直填 lawName/articleNo）零额外改写调用，直接进入同一套 Self-Query 确定性路由
            queryType = BailianQueryRewriteClient.QUERY_TYPE_ARTICLE_LOOKUP;
            targetLawName = cleanCallerLaw;
            targetArticleNo = cleanCallerArt;
            List<String> callerKws = new ArrayList<>();
            if (!cleanCallerLaw.isEmpty()) {
                callerKws.add(cleanCallerLaw);
            }
            if (!cleanCallerArt.isEmpty()) {
                callerKws.add(cleanCallerArt);
            }
            keywords = callerKws;
        }

        LocalDate todayDate = LocalDate.now();
        String today = todayDate.toString();
        List<Query> activeFilters = new ArrayList<>(buildTripleExpirationFilters(today));
        boolean isArticleLookup = BailianQueryRewriteClient.QUERY_TYPE_ARTICLE_LOOKUP.equals(queryType);

        // Self-Query 确定性法典范围对齐（仅 ARTICLE_LOOKUP 且明确指定了法名时触发）
        if (isArticleLookup && targetLawName != null && !targetLawName.isBlank()) {
            List<String> matchedLawCodes = resolveMatchedLawCodes(targetLawName, todayDate);
            if (matchedLawCodes != null) {
                if (matchedLawCodes.isEmpty()) {
                    String missingNote = "知识库暂未收录《" + targetLawName + "》现行有效条文";
                    return LawSearchTrace.builder()
                            .rawQuery(effectiveRaw)
                            .queryType(queryType)
                            .targetLawName(targetLawName)
                            .targetArticleNo(targetArticleNo)
                            .filterNote(missingNote)
                            .rewrittenQuery(rewrittenQuery)
                            .keywords(keywords)
                            .exactArticleHitCount(0)
                            .bm25HitCount(0)
                            .knnHitCount(0)
                            .rrfCandidateCount(0)
                            .rerankUsed(false)
                            .costMs(System.currentTimeMillis() - start)
                            .results(List.of())
                            .build();
                }
                filterNote = "已限定法典范围: " + String.join(", ", matchedLawCodes);
                List<FieldValue> codeValues = matchedLawCodes.stream().map(FieldValue::of).toList();
                activeFilters.add(Query.of(q -> q.terms(t -> t.field("law_code").terms(v -> v.value(codeValues)))));
            }
        }

        // Self-Query 精确条号直查路（并行保送主法条进候选池，不对 article_no 做硬过滤以防漏掉单行司法解释）
        List<String> exactParentIds = List.of();
        if (isArticleLookup && targetArticleNo != null && !targetArticleNo.isBlank()) {
            exactParentIds = recallExactArticleParents(targetArticleNo, activeFilters);
        }

        Map<String, Integer> bm25RankByParent = new LinkedHashMap<>();
        Map<String, Integer> knnRankByParent = new LinkedHashMap<>();

        try {
            // BM25 路（Query Expansion 而非替换）：并列保留 rawQuery、rewrittenQuery 与高权重 keywords（boost=2.0），
            // 既提升口语→法言法语召回，又防止改写偶发丢词/跑偏时丢失原始精准词。
            bm25RankByParent = recallBm25(effectiveRaw, rewrittenQuery, keywords, activeFilters);
        } catch (Exception e) {
            log.warn("BM25 recall failed: {}", e.getMessage());
        }

        try {
            List<Float> queryVec = embeddingClient.embed(rewrittenQuery);
            if (!queryVec.isEmpty()) {
                knnRankByParent = recallKnn(queryVec, activeFilters);
            }
        } catch (Exception e) {
            log.warn("kNN recall failed, continuing with BM25 only: {}", e.getMessage());
        }

        // 应用层加权 RRF 融合（K=60；ARTICLE_LOOKUP 下 BM25 1.5x + 精确直查条文保送 Top-20）
        Map<String, Double> rrfScores = new HashMap<>();
        List<String> topParentIds = mergeTopParentIds(
                exactParentIds, bm25RankByParent, knnRankByParent, isArticleLookup, rrfScores
        );

        if (topParentIds.isEmpty()) {
            return LawSearchTrace.builder()
                    .rawQuery(effectiveRaw)
                    .queryType(queryType)
                    .targetLawName(targetLawName)
                    .targetArticleNo(targetArticleNo)
                    .filterNote(filterNote)
                    .rewrittenQuery(rewrittenQuery)
                    .keywords(keywords)
                    .exactArticleHitCount(exactParentIds.size())
                    .bm25HitCount(bm25RankByParent.size())
                    .knnHitCount(knnRankByParent.size())
                    .rrfCandidateCount(0)
                    .rerankUsed(false)
                    .costMs(System.currentTimeMillis() - start)
                    .results(List.of())
                    .build();
        }

        // 回表 mget 完整父块 + 按 lawCode+articleNo 取最新生效版去重
        List<LawParentChunk> parents = fetchActiveParentsDeduped(topParentIds, today);
        List<LawSearchHit> candidates = new ArrayList<>();
        for (LawParentChunk p : parents) {
            candidates.add(LawSearchHit.builder()
                    .parentId(p.getParentId())
                    .lawCode(p.getLawCode())
                    .lawName(p.getLawName())
                    .version(p.getVersion())
                    .chapterTitle(p.getChapterTitle())
                    .articleNo(p.getArticleNo())
                    .effectiveDate(p.getEffectiveDate())
                    .fullText(p.getFullText())
                    .bm25Rank(bm25RankByParent.getOrDefault(p.getParentId(), 0))
                    .knnRank(knnRankByParent.getOrDefault(p.getParentId(), 0))
                    .rrfScore(rrfScores.getOrDefault(p.getParentId(), 0.0))
                    .build());
        }
        candidates.sort(Comparator.comparingDouble(LawSearchHit::getRrfScore).reversed());

        // qwen3-rerank 精排（用原始问题 effectiveRaw + 完整父块原文 + 场景 instruct）
        boolean rerankUsed = false;
        List<LawSearchHit> finalHits;
        try {
            List<String> docs = candidates.stream()
                    .map(h -> "《" + h.getLawName() + "》" + h.getArticleNo() + " " + h.getFullText())
                    .toList();
            String rerankInstruct = isArticleLookup ? RERANK_INSTRUCT_LOOKUP : RERANK_INSTRUCT_FACT;
            List<BailianRerankerClient.RerankItem> reranked = rerankerClient.rerank(effectiveRaw, docs, k, rerankInstruct);
            if (!reranked.isEmpty()) {
                rerankUsed = true;
                finalHits = new ArrayList<>(reranked.size());
                for (BailianRerankerClient.RerankItem item : reranked) {
                    if (item.index() >= 0 && item.index() < candidates.size()) {
                        LawSearchHit hit = candidates.get(item.index());
                        hit.setRerankScore(item.relevanceScore());
                        finalHits.add(hit);
                    }
                }
            } else {
                finalHits = candidates.stream().limit(k).toList();
            }
        } catch (Exception e) {
            log.warn("Rerank failed, fallback to RRF ranking: {}", e.getMessage());
            finalHits = candidates.stream().limit(k).toList();
        }

        return LawSearchTrace.builder()
                .rawQuery(effectiveRaw)
                .queryType(queryType)
                .targetLawName(targetLawName)
                .targetArticleNo(targetArticleNo)
                .filterNote(filterNote)
                .rewrittenQuery(rewrittenQuery)
                .keywords(keywords)
                .exactArticleHitCount(exactParentIds.size())
                .bm25HitCount(bm25RankByParent.size())
                .knnHitCount(knnRankByParent.size())
                .rrfCandidateCount(candidates.size())
                .rerankUsed(rerankUsed)
                .costMs(System.currentTimeMillis() - start)
                .results(finalHits)
                .build();
    }

    /**
     * 查询当前生效法规目录并按法名边界匹配 law_code；若数据库查询异常返回 null（降级为全库检索不中断主链路）。
     */
    private List<String> resolveMatchedLawCodes(String targetLawName, LocalDate today) {
        try {
            List<LawDocEntity> activeDocs = lawDocMapper.selectList(new LambdaQueryWrapper<LawDocEntity>()
                    .eq(LawDocEntity::getStatus, STATUS_ACTIVE)
                    .le(LawDocEntity::getEffectiveDate, today)
                    .ge(LawDocEntity::getExpireDate, today));
            return matchLawCodesByCatalog(targetLawName, activeDocs);
        } catch (Exception e) {
            log.warn("Failed to resolve law catalog for '{}', falling back to unfiltered search: {}",
                    targetLawName, e.getMessage());
            return null;
        }
    }

    /**
     * 基于 3 条通用中文法名边界规则做目录对齐（零单法硬编码）：
     * 1) 去“中华人民共和国”与书名号后精确相等（刑法 ↔ 中华人民共和国刑法）；
     * 2) 标题内书名号引用匹配（刑事诉讼法 ↔ 关于《中华人民共和国刑事诉讼法》第二百九十二条的解释）；
     * 3) 前缀匹配修正案/法典（刑法 ↔ 刑法修正案（十一））。
     * 天然防止“合同法”误匹配“劳动合同法”、“刑事诉讼法”误匹配“刑法”。
     */
    public static List<String> matchLawCodesByCatalog(String targetLawName, List<LawDocEntity> activeDocs) {
        String coreTarget = normalizeLawCoreName(targetLawName);
        if (coreTarget.isEmpty() || activeDocs == null || activeDocs.isEmpty()) {
            return List.of();
        }
        Set<String> matchedCodes = new LinkedHashSet<>();
        for (LawDocEntity doc : activeDocs) {
            if (doc == null || doc.getLawCode() == null || doc.getLawCode().isBlank()) {
                continue;
            }
            if (matchesLawTitle(doc.getLawName(), coreTarget)) {
                matchedCodes.add(doc.getLawCode());
            }
        }
        return new ArrayList<>(matchedCodes);
    }

    static boolean matchesLawTitle(String docLawName, String coreTarget) {
        if (docLawName == null || docLawName.isBlank() || coreTarget == null || coreTarget.isBlank()) {
            return false;
        }
        String compactTitle = docLawName.replaceAll("\\s+", "");
        String coreDoc = normalizeLawCoreName(compactTitle);
        if (coreDoc.equals(coreTarget) || coreDoc.startsWith(coreTarget)) {
            return true;
        }
        return compactTitle.contains("《" + coreTarget + "》")
                || compactTitle.contains("《中华人民共和国" + coreTarget + "》");
    }

    private static String normalizeLawCoreName(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replace("《", "")
                .replace("》", "")
                .replaceAll("\\s+", "")
                .trim();
        if (s.startsWith("中华人民共和国")) {
            s = s.substring("中华人民共和国".length());
        }
        return s;
    }

    /**
     * 在 activeFilters（已含生效日期与 law_code 范围）内精确直查 article_no，确保超大法库下主条文 100% 进入 Top-20 候选池。
     */
    private List<String> recallExactArticleParents(String targetArticleNo, List<Query> activeFilters) {
        try {
            List<Query> filters = new ArrayList<>(activeFilters);
            filters.add(Query.of(q -> q.term(t -> t.field("article_no").value(targetArticleNo))));
            SearchResponse<LawParentChunk> resp = esClient.search(s -> s
                            .index(LexGuardConstants.ES_IDX_LAW_PARENT)
                            .size(10)
                            .source(src -> src.fetch(false))
                            .query(q -> q.bool(b -> b.filter(filters))),
                    LawParentChunk.class);
            List<String> ids = new ArrayList<>();
            for (Hit<LawParentChunk> hit : resp.hits().hits()) {
                if (hit.id() != null && !hit.id().isBlank()) {
                    ids.add(hit.id());
                }
            }
            return ids;
        } catch (Exception e) {
            log.warn("Exact article lookup failed for '{}': {}", targetArticleNo, e.getMessage());
            return List.of();
        }
    }

    public static List<String> mergeTopParentIds(List<String> exactParentIds,
                                                 Map<String, Integer> bm25RankByParent,
                                                 Map<String, Integer> knnRankByParent,
                                                 boolean isArticleLookup,
                                                 Map<String, Double> outRrfScores) {
        double bm25Weight = isArticleLookup ? RRF_BM25_WEIGHT_LOOKUP : RRF_BM25_WEIGHT_DEFAULT;
        if (bm25RankByParent != null) {
            for (Map.Entry<String, Integer> e : bm25RankByParent.entrySet()) {
                outRrfScores.merge(e.getKey(), bm25Weight / (RRF_K + e.getValue()), Double::sum);
            }
        }
        if (knnRankByParent != null) {
            for (Map.Entry<String, Integer> e : knnRankByParent.entrySet()) {
                outRrfScores.merge(e.getKey(), RRF_KNN_WEIGHT / (RRF_K + e.getValue()), Double::sum);
            }
        }
        Set<String> merged = new LinkedHashSet<>();
        if (exactParentIds != null) {
            for (String pid : exactParentIds) {
                if (pid != null && !pid.isBlank()) {
                    outRrfScores.merge(pid, RRF_EXACT_ARTICLE_BOOST, Double::sum);
                    if (merged.size() < RRF_TOP_N) {
                        merged.add(pid);
                    }
                }
            }
        }
        List<String> ranked = outRrfScores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .map(Map.Entry::getKey)
                .toList();
        for (String pid : ranked) {
            if (merged.size() >= RRF_TOP_N) {
                break;
            }
            merged.add(pid);
        }
        return new ArrayList<>(merged);
    }

    private List<Query> buildTripleExpirationFilters(String today) {
        return List.of(
                Query.of(q -> q.term(t -> t.field("status").value(STATUS_ACTIVE))),
                Query.of(q -> q.range(r -> r.untyped(u -> u.field("effective_date").lte(JsonData.of(today))))),
                Query.of(q -> q.range(r -> r.untyped(u -> u.field("expire_date").gte(JsonData.of(today)))))
        );
    }

    private Map<String, Integer> recallBm25(String rawQuery,
                                            String rewrittenQuery,
                                            List<String> keywords,
                                            List<Query> filters) throws IOException {
        Query bm25Must = buildBm25MustQuery(rawQuery, rewrittenQuery, keywords);
        SearchResponse<LawChildChunk> resp = esClient.search(s -> s
                        .index(LexGuardConstants.ES_IDX_LAW_CHILD)
                        .size(RECALL_TOP_N)
                        .source(src -> src.filter(f -> f.excludes("embedding")))
                        .query(q -> q.bool(b -> b.filter(filters).must(bm25Must))),
                LawChildChunk.class);

        return extractDedupedParentRanks(resp.hits().hits());
    }

    public static Query buildBm25MustQuery(String rawQuery, String rewrittenQuery, List<String> keywords) {
        String raw = rawQuery == null ? "" : rawQuery.trim();
        String rewritten = rewrittenQuery == null ? "" : rewrittenQuery.trim();
        String keywordText = (keywords == null || keywords.isEmpty())
                ? ""
                : String.join(" ", keywords).trim();

        boolean includeRaw = !raw.isEmpty() && !raw.equals(rewritten);
        boolean includeRewritten = !rewritten.isEmpty();
        boolean includeKeywords = !keywordText.isEmpty();

        if (!includeRaw && !includeKeywords) {
            return Query.of(m -> m.match(mt -> mt.field("text").query(rewritten)));
        }
        return Query.of(m -> m.bool(sb -> {
            if (includeRewritten) {
                sb.should(sh -> sh.match(mt -> mt.field("text").query(rewritten).boost(1.0f)));
            }
            if (includeRaw) {
                sb.should(sh -> sh.match(mt -> mt.field("text").query(raw).boost(1.0f)));
            }
            if (includeKeywords) {
                sb.should(sh -> sh.match(mt -> mt.field("text").query(keywordText).boost(2.0f)));
            }
            return sb.minimumShouldMatch("1");
        }));
    }

    private Map<String, Integer> recallKnn(List<Float> queryVec, List<Query> filters) throws IOException {
        SearchResponse<LawChildChunk> resp = esClient.search(s -> s
                        .index(LexGuardConstants.ES_IDX_LAW_CHILD)
                        .size(RECALL_TOP_N)
                        .source(src -> src.filter(f -> f.excludes("embedding")))
                        .knn(k -> k
                                .field("embedding")
                                .queryVector(queryVec)
                                .k(RECALL_TOP_N)
                                .numCandidates(RECALL_TOP_N * 2)
                                .filter(filters)
                        ),
                LawChildChunk.class);

        return extractDedupedParentRanks(resp.hits().hits());
    }

    /**
     * 将单路子块命中结果按 parentId 折叠去重并计算连续秩次（1, 2, 3...）：
     * 仅在首次遇到某个 parentId 时递增 rank，避免多子块长法条占用多个连续排名而挤偏后续短法条的 RRF 分数。
     */
    private Map<String, Integer> extractDedupedParentRanks(List<Hit<LawChildChunk>> hits) {
        Map<String, Integer> rankMap = new LinkedHashMap<>();
        int rank = 1;
        for (Hit<LawChildChunk> hit : hits) {
            if (hit.source() != null && hit.source().getParentId() != null) {
                String parentId = hit.source().getParentId();
                if (!rankMap.containsKey(parentId)) {
                    rankMap.put(parentId, rank++);
                }
            }
        }
        return rankMap;
    }

    private List<LawParentChunk> fetchActiveParentsDeduped(List<String> parentIds, String today) {
        try {
            MgetResponse<LawParentChunk> mget = esClient.mget(m -> m
                            .index(LexGuardConstants.ES_IDX_LAW_PARENT)
                            .ids(parentIds),
                    LawParentChunk.class);
            // 按 lawCode + articleNo 去重，保留 effective_date 最新版本（防切换毫秒窗口双 ACTIVE 重复）
            Map<String, LawParentChunk> dedupByArticle = new LinkedHashMap<>();
            for (MultiGetResponseItem<LawParentChunk> item : mget.docs()) {
                if (!item.isResult() || !item.result().found()) {
                    continue;
                }
                LawParentChunk p = item.result().source();
                if (p == null || !STATUS_ACTIVE.equals(p.getStatus())) {
                    continue;
                }
                if (p.getEffectiveDate() != null && p.getEffectiveDate().compareTo(today) > 0) {
                    continue;
                }
                if (p.getExpireDate() != null && p.getExpireDate().compareTo(today) < 0) {
                    continue;
                }
                String key = p.getLawCode() + "#" + p.getArticleNo();
                dedupByArticle.merge(key, p, (oldP, newP) -> {
                    String oldEff = oldP.getEffectiveDate() == null ? "" : oldP.getEffectiveDate();
                    String newEff = newP.getEffectiveDate() == null ? "" : newP.getEffectiveDate();
                    return newEff.compareTo(oldEff) >= 0 ? newP : oldP;
                });
            }
            return new ArrayList<>(dedupByArticle.values());
        } catch (IOException e) {
            log.error("Failed to mget lg_law_parent: {}", e.getMessage());
            return List.of();
        }
    }
}

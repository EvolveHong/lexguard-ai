package com.lexguard.rag.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.MgetResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.json.JsonData;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.rag.client.BailianEmbeddingClient;
import com.lexguard.rag.client.BailianQueryRewriteClient;
import com.lexguard.rag.client.BailianRerankerClient;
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
import java.util.List;
import java.util.Map;

/**
 * 法律垂直混合检索与精排服务（lexguard-rag-server 8084 独占执行）：
 * 1) qwen-flash Query Rewrite（消除多轮指代 + 口语转法言法语）；
 * 2) ES lg_law_child 双路召回（IK BM25 Top-30 + 1024维 kNN Top-30），均强制三重过期 Filter；
 * 3) 单路按 parent_id 取最高名次去重 + 应用层 RRF（K=60）融合取 Top-20 回表 mget 完整父块；
 * 4) 切换毫秒窗口防重：按 lawCode + articleNo 取 effective_date 最新版本；
 * 5) qwen3-rerank 精排输出 Top-K（默认 5），超时优雅降级为 RRF 顺序。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LawHybridSearchService {

    private static final int RECALL_TOP_N = 30;
    private static final int RRF_TOP_N = 20;
    private static final double RRF_K = 60.0;

    private final ElasticsearchClient esClient;
    private final BailianQueryRewriteClient rewriteClient;
    private final BailianEmbeddingClient embeddingClient;
    private final BailianRerankerClient rerankerClient;

    public LawSearchTrace search(String rawQuery, List<String> recentTurns, int topK, boolean enableRewrite) {
        long start = System.currentTimeMillis();
        int k = topK > 0 ? topK : 5;
        String rewrittenQuery = rawQuery;
        List<String> keywords = List.of();

        if (enableRewrite) {
            BailianQueryRewriteClient.RewriteResult rw = rewriteClient.rewrite(rawQuery, recentTurns);
            rewrittenQuery = rw.rewrittenQuery();
            keywords = rw.keywords();
        }

        String today = LocalDate.now().toString();
        List<Query> activeFilters = buildTripleExpirationFilters(today);

        Map<String, Integer> bm25RankByParent = new LinkedHashMap<>();
        Map<String, Integer> knnRankByParent = new LinkedHashMap<>();

        try {
            // BM25 路：结合 rewrittenQuery（主语义）与高权重 keywords（精准法言法语要件词 boost=2.0）双管齐下
            bm25RankByParent = recallBm25(rewrittenQuery, keywords, activeFilters);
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

        // 应用层 RRF 融合（K=60）
        Map<String, Double> rrfScores = new HashMap<>();
        for (Map.Entry<String, Integer> e : bm25RankByParent.entrySet()) {
            rrfScores.merge(e.getKey(), 1.0 / (RRF_K + e.getValue()), Double::sum);
        }
        for (Map.Entry<String, Integer> e : knnRankByParent.entrySet()) {
            rrfScores.merge(e.getKey(), 1.0 / (RRF_K + e.getValue()), Double::sum);
        }

        List<String> topParentIds = rrfScores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(RRF_TOP_N)
                .map(Map.Entry::getKey)
                .toList();

        if (topParentIds.isEmpty()) {
            return LawSearchTrace.builder()
                    .rawQuery(rawQuery)
                    .rewrittenQuery(rewrittenQuery)
                    .keywords(keywords)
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

        // qwen3-rerank 精排（用原始问题 rawQuery + 完整父块原文）
        boolean rerankUsed = false;
        List<LawSearchHit> finalHits;
        try {
            List<String> docs = candidates.stream()
                    .map(h -> "《" + h.getLawName() + "》" + h.getArticleNo() + " " + h.getFullText())
                    .toList();
            List<BailianRerankerClient.RerankItem> reranked = rerankerClient.rerank(rawQuery, docs, k);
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
                .rawQuery(rawQuery)
                .rewrittenQuery(rewrittenQuery)
                .keywords(keywords)
                .bm25HitCount(bm25RankByParent.size())
                .knnHitCount(knnRankByParent.size())
                .rrfCandidateCount(candidates.size())
                .rerankUsed(rerankUsed)
                .costMs(System.currentTimeMillis() - start)
                .results(finalHits)
                .build();
    }

    private List<Query> buildTripleExpirationFilters(String today) {
        return List.of(
                Query.of(q -> q.term(t -> t.field("status").value("ACTIVE"))),
                Query.of(q -> q.range(r -> r.untyped(u -> u.field("effective_date").lte(JsonData.of(today))))),
                Query.of(q -> q.range(r -> r.untyped(u -> u.field("expire_date").gte(JsonData.of(today)))))
        );
    }

    private Map<String, Integer> recallBm25(String queryText,
                                            List<String> keywords,
                                            List<Query> filters) throws IOException {
        String keywordText = (keywords == null || keywords.isEmpty())
                ? ""
                : String.join(" ", keywords).trim();

        SearchResponse<LawChildChunk> resp = esClient.search(s -> s
                        .index(LexGuardConstants.ES_IDX_LAW_CHILD)
                        .size(RECALL_TOP_N)
                        .source(src -> src.filter(f -> f.excludes("embedding")))
                        .query(q -> q.bool(b -> {
                            b.filter(filters);
                            if (keywordText.isEmpty()) {
                                b.must(m -> m.match(mt -> mt.field("text").query(queryText)));
                            } else {
                                b.must(m -> m.bool(sb -> sb
                                        .should(sh -> sh.match(mt -> mt.field("text").query(queryText).boost(1.0f)))
                                        .should(sh -> sh.match(mt -> mt.field("text").query(keywordText).boost(2.0f)))
                                        .minimumShouldMatch("1")
                                ));
                            }
                            return b;
                        })),
                LawChildChunk.class);

        return extractDedupedParentRanks(resp.hits().hits());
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
                if (p == null || !"ACTIVE".equals(p.getStatus())) {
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

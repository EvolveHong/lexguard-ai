package com.lexguard.rag.service;

import com.lexguard.common.util.TextNormalizeUtil;
import com.lexguard.rag.model.LawCitationVerifyResult;
import com.lexguard.rag.model.LawSearchHit;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 服务端法条引用原文反查校验器（防大模型编造不存在法条或胡写 law_id）：
 * 模型只输出 legalSource 文本片段，服务端在本次 RAG 召回的 Top-5 权威父块中反查并回填真实 parentId / version / fullText；
 * 若完全未命中，返回 verified=false，业务层直接剥离法律依据并告警。
 */
@Component
public class LawCitationVerifier {

    private static final Pattern ARTICLE_NO_PATTERN = Pattern.compile("第[一二三四五六七八九十百千零〇0-9]+条(?:之[一二三四五六七八九十]+)?");

    public LawCitationVerifyResult verify(String legalSource, List<LawSearchHit> ragHits) {
        if (legalSource == null || legalSource.isBlank() || ragHits == null || ragHits.isEmpty()) {
            return unverified();
        }
        String normSource = TextNormalizeUtil.normalizeCompact(legalSource);
        if (normSource.length() < 4) {
            return unverified();
        }

        // Level 1: 归一化子串精确反查
        for (LawSearchHit hit : ragHits) {
            String normFull = TextNormalizeUtil.normalizeCompact(hit.getFullText());
            String normFullWithTitle = TextNormalizeUtil.normalizeCompact(hit.getLawName() + hit.getFullText());
            if (normFull.contains(normSource) || normFullWithTitle.contains(normSource)
                    || (normFull.length() >= 10 && normSource.contains(normFull))) {
                return verified(hit, "EXACT_SUBSTRING");
            }
        }

        // Level 2: 条号锚定 + 滑窗编辑距离相似度（容忍模型轻微省略标点/词序微调）
        String mentionedArticle = extractArticleNo(legalSource);
        LawSearchHit bestHit = null;
        double bestSim = 0.0;
        for (LawSearchHit hit : ragHits) {
            String normFull = TextNormalizeUtil.normalizeCompact(hit.getFullText());
            double sim = maxWindowSimilarity(normSource, normFull);
            boolean sameArticle = mentionedArticle != null && mentionedArticle.equals(hit.getArticleNo());
            double effectiveSim = sameArticle ? sim + 0.12 : sim;
            if (effectiveSim > bestSim) {
                bestSim = effectiveSim;
                bestHit = hit;
            }
        }
        if (bestHit != null && bestSim >= 0.72) {
            return verified(bestHit, "FUZZY_ANCHOR");
        }
        return unverified();
    }

    private String extractArticleNo(String text) {
        Matcher m = ARTICLE_NO_PATTERN.matcher(text);
        return m.find() ? m.group() : null;
    }

    private double maxWindowSimilarity(String query, String target) {
        if (query.isEmpty() || target.isEmpty()) {
            return 0.0;
        }
        if (query.length() >= target.length()) {
            return TextNormalizeUtil.levenshteinSimilarity(query, target);
        }
        int qLen = query.length();
        double best = 0.0;
        int step = Math.max(1, qLen / 8);
        for (int start = 0; start <= target.length() - qLen; start += step) {
            String sub = target.substring(start, start + qLen);
            double sim = TextNormalizeUtil.levenshteinSimilarity(query, sub);
            if (sim > best) {
                best = sim;
            }
        }
        return best;
    }

    private LawCitationVerifyResult verified(LawSearchHit hit, String level) {
        return LawCitationVerifyResult.builder()
                .verified(true)
                .parentId(hit.getParentId())
                .lawCode(hit.getLawCode())
                .lawName(hit.getLawName())
                .version(hit.getVersion())
                .articleNo(hit.getArticleNo())
                .fullText(hit.getFullText())
                .matchLevel(level)
                .build();
    }

    private LawCitationVerifyResult unverified() {
        return LawCitationVerifyResult.builder().verified(false).matchLevel("NONE").build();
    }
}

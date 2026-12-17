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

    /** 中文/数字法条号提取正则（兼容“第X条”与“第X条之Y”），用于 Level 2 模糊校验的条号锚定加权 */
    private static final Pattern ARTICLE_NO_PATTERN = Pattern.compile("第[一二三四五六七八九十百千零〇0-9]+条(?:之[一二三四五六七八九十]+)?");

    /**
     * 在本次 RAG 召回的权威父条文列表中反查校验大模型输出的法条引用片段 {@code legalSource}。
     * <p>两级匹配策略：
     * <ol>
     *   <li>Level 1（{@code EXACT_SUBSTRING}）：去空白标点归一化后做精确子串包含比对；</li>
     *   <li>Level 2（{@code FUZZY_ANCHOR}）：按滑窗计算编辑距离相似度，若提取的条号与候选父条文一致则叠加 {@code +0.12} 锚定分，
     *       综合得分 ≥ 0.72 视为通过，容忍模型轻微省略标点或局部措辞微调。</li>
     * </ol>
     *
     * @param legalSource 大模型输出的法条原文/摘要引用
     * @param ragHits     本次检索召回的现行有效权威父条文列表
     * @return 反查校验结果（通过时回填权威 parentId、version 与 fullText）
     */
    public LawCitationVerifyResult verify(String legalSource, List<LawSearchHit> ragHits) {
        if (legalSource == null || legalSource.isBlank() || ragHits == null || ragHits.isEmpty()) {
            return unverified();
        }
        String normSource = TextNormalizeUtil.normalizeCompact(legalSource);
        // 过短片段（< 4 有效字）信息量不足，容易与任意法条发生偶然子串碰撞，直接判定不通过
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

    /** 从引用片段中提取首个出现的“第X条(之Y)”条号，未出现时返回 {@code null} */
    private String extractArticleNo(String text) {
        Matcher m = ARTICLE_NO_PATTERN.matcher(text);
        return m.find() ? m.group() : null;
    }

    /**
     * 计算短引用片段 {@code query} 在长条文原文 {@code target} 中的最大局部滑窗编辑距离相似度。
     * <p>窗口大小固定等于 {@code query.length()}，步长取 {@code max(1, qLen / 8)}，在精度与耗时之间取得平衡。
     */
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

    /** 构造校验通过结果并回填权威父条文的完整溯源元数据 */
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

    /** 构造未通过（疑似幻觉引用）校验结果 */
    private LawCitationVerifyResult unverified() {
        return LawCitationVerifyResult.builder().verified(false).matchLevel("NONE").build();
    }
}

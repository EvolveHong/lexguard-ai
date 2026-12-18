package com.lexguard.rag.service;

import com.lexguard.common.util.TextNormalizeUtil;
import com.lexguard.rag.model.LawCitationVerifyResult;
import com.lexguard.rag.model.LawSearchHit;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 服务端法条引用原文反查校验器（防大模型编造不存在法条或胡写 law_id）：
 * 模型只输出 legalSource 文本片段，服务端在本次 RAG 召回的 Top-5 权威父块中反查并回填真实 parentId / version / fullText；
 * 若完全未命中或显式引用的条号与候选条文冲突，返回 verified=false，业务层直接剥离法律依据并告警。
 *
 * <p>三级通用核验策略（既杜绝格式差异导致的“误杀真法条”，又严守“条号冲突必拒”的防幻觉底线）：
 * <ol>
 *   <li><b>元信息归一化与条号一致性守门</b>：剥离 {@code （2026_v3，生效日期：...）} 等版本日期括号噪声，
 *       提取全部显式条号（统一归一化中文与阿拉伯数字，如 {@code 第82条 == 第八十二条}）；若模型显式写了条号，
 *       严禁把条号冲突的候选法条误配通过（例如库内为第82条，模型误写旧法第70条必须拦截）；</li>
 *   <li><b>Level 1（{@code EXACT_SUBSTRING}）</b>：全文或分句（兼容 {@code ……} 省略号与多法条拼接）归一化精确包含校验；</li>
 *   <li><b>Level 2（{@code ARTICLE_ANCHOR}）</b>：法名 + 归一化条号精准锚定校验（支持《治安管理处罚法》简称与《中华人民共和国治安管理处罚法》全称互认）；</li>
 *   <li><b>Level 3（{@code FUZZY_ANCHOR}）</b>：双向局部滑窗编辑距离（始终以短串滑长串，避免长引用头部噪声压垮相似度），综合分 ≥ 0.72 通过。</li>
 * </ol>
 */
@Component
public class LawCitationVerifier {

    /** 中文/数字法条号提取正则（兼容“第八十二条”“第82条”“第一百三十三条之一”） */
    private static final Pattern ARTICLE_NO_PATTERN = Pattern.compile("第([一二三四五六七八九十百千零〇0-9]+)条(?:之([一二三四五六七八九十0-9]+))?");
    /** 剥离模型直接复制 Prompt 法源头部时带入的版本号/生效日期/修订年份括号注释 */
    private static final Pattern META_PAREN_PATTERN = Pattern.compile("[（(][^）)]*(?:生效|版本|修订|修正|_v\\d|\\d{4}-\\d{2}-\\d{2})[^）)]*[）)]");
    /** 提取书名号《...》中的法典名称 */
    private static final Pattern BOOK_TITLE_PATTERN = Pattern.compile("《([^《》]{2,40})》");
    /** 按换行、省略号或分号切分多段/多条引用 */
    private static final Pattern SEGMENT_SPLIT_PATTERN = Pattern.compile("[\\r\\n]+|……|\\.\\.\\.|[;；]");

    /**
     * 在本次 RAG 召回的权威父条文列表中反查校验大模型输出的法条引用片段 {@code legalSource}。
     *
     * @param legalSource 大模型输出的法条原文/摘要引用
     * @param ragHits     本次检索召回的现行有效权威父条文列表
     * @return 反查校验结果（通过时回填权威 parentId、version 与 fullText）
     */
    public LawCitationVerifyResult verify(String legalSource, List<LawSearchHit> ragHits) {
        if (legalSource == null || legalSource.isBlank() || ragHits == null || ragHits.isEmpty()) {
            return unverified();
        }
        String cleaned = stripMetaAnnotations(legalSource);
        String normSource = TextNormalizeUtil.normalizeCompact(cleaned);
        // 过短片段（< 4 有效字）信息量不足，容易与任意法条发生偶然子串碰撞，直接判定不通过
        if (normSource.length() < 4) {
            return unverified();
        }

        // 提取显式提及的归一化条号集合（如 第82条 -> 82.0）与书名号法典名
        Set<Double> mentionedArticleSeqs = extractArticleSeqs(cleaned);
        List<String> mentionedLawNames = extractBookTitles(cleaned);
        List<String> segments = splitSubstantialSegments(cleaned);

        // 仅允许在“条号 + 法典名均不冲突”的候选集合内匹配（严防旧条号或张冠李戴的法典名借正文子串蒙混过关）
        List<LawSearchHit> eligibleHits = filterConsistentHits(ragHits, mentionedArticleSeqs, mentionedLawNames);
        if (eligibleHits.isEmpty()) {
            return unverified();
        }

        // Level 1: 全文或有效分句归一化子串精确反查
        for (LawSearchHit hit : eligibleHits) {
            if (matchesExactSubstring(normSource, segments, hit)) {
                return verified(hit, "EXACT_SUBSTRING");
            }
        }

        // Level 2: 法典名 + 归一化条号显式锚定（兼容“《治安管理处罚法》第82条”或“带省略号节选”等规范引用写法）
        if (!mentionedArticleSeqs.isEmpty()) {
            for (LawSearchHit hit : eligibleHits) {
                if (isLawNameCompatible(mentionedLawNames, hit.getLawName())
                        && (!mentionedLawNames.isEmpty() || hasClauseSupport(normSource, segments, hit))) {
                    return verified(hit, "ARTICLE_ANCHOR");
                }
            }
        }

        // Level 3: 双向滑窗编辑距离相似度 + 条号锚定加权（容忍局部措辞微调，且短串滑长串免疫头部前缀或双条拼接长度差）
        LawSearchHit bestHit = null;
        double bestSim = 0.0;
        for (LawSearchHit hit : eligibleHits) {
            String normFull = TextNormalizeUtil.normalizeCompact(hit.getFullText());
            double sim = maxBidirectionalWindowSimilarity(normSource, normFull);
            for (String seg : segments) {
                double segSim = maxBidirectionalWindowSimilarity(seg, normFull);
                if (segSim > sim) {
                    sim = segSim;
                }
            }
            boolean sameArticle = !mentionedArticleSeqs.isEmpty();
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

    /** 剥离模型从 Prompt 法源列表复制来的版本/生效日期括号说明与列表序号前缀 */
    private String stripMetaAnnotations(String raw) {
        String s = META_PAREN_PATTERN.matcher(raw).replaceAll("");
        return s.replaceFirst("^\\s*\\d+[.、]\\s*", "").trim();
    }

    /** 切分多条/带省略号引用的有效子句（归一化后长度 >= 8 字） */
    private List<String> splitSubstantialSegments(String cleaned) {
        List<String> out = new ArrayList<>();
        for (String part : SEGMENT_SPLIT_PATTERN.split(cleaned)) {
            String norm = TextNormalizeUtil.normalizeCompact(part);
            if (norm.length() >= 8) {
                out.add(norm);
            }
        }
        return out;
    }

    /** 条号 + 法典名双重一致性守门：显式出现条号或书名号法典名时，只保留与之兼容的候选，严防新旧条号混用或跨法典张冠李戴 */
    private List<LawSearchHit> filterConsistentHits(List<LawSearchHit> ragHits,
                                                    Set<Double> mentionedSeqs,
                                                    List<String> mentionedLawNames) {
        List<LawSearchHit> matched = new ArrayList<>();
        for (LawSearchHit hit : ragHits) {
            if (!mentionedSeqs.isEmpty()) {
                double hitSeq = parseArticleSeq(hit.getArticleNo());
                if (hitSeq <= 0 || !mentionedSeqs.contains(hitSeq)) {
                    continue;
                }
            }
            if (!isLawNameCompatible(mentionedLawNames, hit.getLawName())) {
                continue;
            }
            matched.add(hit);
        }
        return matched;
    }

    /** Level 1 精确子串校验（支持带法名全称/简称、去前缀与分句精确包含） */
    private boolean matchesExactSubstring(String normSource, List<String> segments, LawSearchHit hit) {
        String normFull = TextNormalizeUtil.normalizeCompact(hit.getFullText());
        String fullLawName = hit.getLawName() == null ? "" : hit.getLawName();
        String shortLawName = stripLawPrefix(fullLawName);
        String artNo = hit.getArticleNo() == null ? "" : hit.getArticleNo();

        String normWithFullTitle = TextNormalizeUtil.normalizeCompact(fullLawName + hit.getFullText());
        String normWithTitleAndArt = TextNormalizeUtil.normalizeCompact(fullLawName + artNo + hit.getFullText());
        String normWithShortTitle = TextNormalizeUtil.normalizeCompact(shortLawName + hit.getFullText());

        if (containsEither(normSource, normFull)
                || normWithFullTitle.contains(normSource)
                || normWithTitleAndArt.contains(normSource)
                || normWithShortTitle.contains(normSource)) {
            return true;
        }
        for (String seg : segments) {
            if (normFull.contains(seg) || normWithFullTitle.contains(seg) || normWithShortTitle.contains(seg)) {
                return true;
            }
        }
        return false;
    }

    private boolean containsEither(String a, String b) {
        return b.contains(a) || (b.length() >= 10 && a.contains(b));
    }

    /** 判断引用的书名号法典名是否与候选法典兼容（未提及法名视为兼容；提及法名则按去“中华人民共和国”前缀双向包含比对） */
    private boolean isLawNameCompatible(List<String> mentionedTitles, String hitLawName) {
        if (mentionedTitles.isEmpty()) {
            return true;
        }
        String normHit = TextNormalizeUtil.normalizeCompact(stripLawPrefix(hitLawName));
        if (normHit.isEmpty()) {
            return false;
        }
        for (String t : mentionedTitles) {
            String normT = TextNormalizeUtil.normalizeCompact(stripLawPrefix(t));
            if (!normT.isEmpty() && (normHit.contains(normT) || normT.contains(normHit))) {
                return true;
            }
        }
        return false;
    }

    /** 无书名号时要求正文子句至少具备一定文本支撑（防孤立“第八十二条”误配无关法典） */
    private boolean hasClauseSupport(String normSource, List<String> segments, LawSearchHit hit) {
        String normFull = TextNormalizeUtil.normalizeCompact(hit.getFullText());
        if (maxBidirectionalWindowSimilarity(normSource, normFull) >= 0.60) {
            return true;
        }
        for (String seg : segments) {
            if (maxBidirectionalWindowSimilarity(seg, normFull) >= 0.60) {
                return true;
            }
        }
        return false;
    }

    /** 提取文本中全部显式出现的归一化条号序数（如“第八十二条”与“第82条”均归一化为 82.0） */
    private Set<Double> extractArticleSeqs(String text) {
        Set<Double> seqs = new LinkedHashSet<>();
        Matcher m = ARTICLE_NO_PATTERN.matcher(text);
        while (m.find()) {
            double seq = LawParentChildSplitter.parseChineseArticleSeq(m.group(1), m.group(2));
            if (seq > 0) {
                seqs.add(seq);
            }
        }
        return seqs;
    }

    /** 解析候选条文的规范条号序数 */
    private double parseArticleSeq(String articleNo) {
        if (articleNo == null || articleNo.isBlank()) {
            return -1;
        }
        Matcher m = ARTICLE_NO_PATTERN.matcher(articleNo);
        if (m.find()) {
            return LawParentChildSplitter.parseChineseArticleSeq(m.group(1), m.group(2));
        }
        return -1;
    }

    /** 提取全部书名号《...》中的法典名 */
    private List<String> extractBookTitles(String text) {
        List<String> titles = new ArrayList<>();
        Matcher m = BOOK_TITLE_PATTERN.matcher(text);
        while (m.find()) {
            titles.add(m.group(1).trim());
        }
        return titles;
    }

    /** 剥离法典全称前导“中华人民共和国”，统一全称与简称口径 */
    private String stripLawPrefix(String lawName) {
        if (lawName == null) {
            return "";
        }
        String s = lawName.replace("《", "").replace("》", "").trim();
        return s.startsWith("中华人民共和国") ? s.substring("中华人民共和国".length()) : s;
    }

    /**
     * 双向局部滑窗编辑距离相似度：始终以较短串作为滑动窗口在较长串上滑动，
     * 既支持“摘录片段 ⊂ 长法条原文”，也支持“带法名头部的长引用 ⊃ 短法条原文”。
     */
    private double maxBidirectionalWindowSimilarity(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        String shorter = a.length() <= b.length() ? a : b;
        String longer = a.length() <= b.length() ? b : a;
        if (shorter.length() == longer.length()) {
            return TextNormalizeUtil.levenshteinSimilarity(shorter, longer);
        }
        int qLen = shorter.length();
        double best = 0.0;
        int step = Math.max(1, qLen / 8);
        for (int start = 0; start <= longer.length() - qLen; start += step) {
            String sub = longer.substring(start, start + qLen);
            double sim = TextNormalizeUtil.levenshteinSimilarity(shorter, sub);
            if (sim > best) {
                best = sim;
            }
        }
        // 补测最末端对齐窗口，防止步长跳过尾句
        String tail = longer.substring(longer.length() - qLen);
        return Math.max(best, TextNormalizeUtil.levenshteinSimilarity(shorter, tail));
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

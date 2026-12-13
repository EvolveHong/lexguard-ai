package com.lexguard.rag.service;

import com.lexguard.common.util.PiiMaskUtil;
import com.lexguard.rag.model.LawChildChunk;
import com.lexguard.rag.model.LawParentChunk;
import com.lexguard.rag.model.LawSplitReport;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 法律垂直 RAG 4 步高精度父子切片器：
 * 1) 条号单调递增状态机 + 跨行正文引用防误切（REF_HINT）；
 * 2) 非成文法（司法解释/红头通知）自动降级为中文标题树或 500 字 + 80 字重叠滑窗；
 * 3) 长条按自然段拆子块 + 冒号引导句自动注入（一）（二）列举项 + 《法名》章节条号前缀注入；
 * 4) 条号连续性审计（missingArticleNos）+ 字符守恒误差审计（charLossRate）。
 */
@Component
public class LawParentChildSplitter {

    private static final int CHILD_SPLIT_THRESHOLD = 350;
    private static final int WINDOW_SIZE = 500;
    private static final int WINDOW_OVERLAP = 80;

    private static final Pattern PART_PATTERN = Pattern.compile("^第[一二三四五六七八九十百零〇]+编\\s*.*$");
    private static final Pattern CHAPTER_PATTERN = Pattern.compile("^第[一二三四五六七八九十百零〇]+[章节]\\s*.*$");
    private static final Pattern ARTICLE_PATTERN = Pattern.compile(
            "^第([一二三四五六七八九十百千零〇0-9]+)条(?:之([一二三四五六七八九十0-9]+))?(\\s+.*|\\s*)$"
    );
    private static final Pattern REF_HINT = Pattern.compile(
            "^(的规定|之规定|规定|处罚|所列|执行|办理|处理|追究|、|，|和|及|或者|至)"
    );
    private static final Pattern ENUM_ITEM_PATTERN = Pattern.compile(
            "^(（[一二三四五六七八九十百]+）|\\([一二三四五六七八九十百]+\\)|\\d+[.、])"
    );
    private static final Pattern SECTION_HEADING = Pattern.compile(
            "^([一二三四五六七八九十]+、|（[一二三四五六七八九十]+）)"
    );

    private static final Map<Character, Integer> CN_DIGIT = new HashMap<>();

    static {
        CN_DIGIT.put('零', 0);
        CN_DIGIT.put('〇', 0);
        CN_DIGIT.put('一', 1);
        CN_DIGIT.put('二', 2);
        CN_DIGIT.put('两', 2);
        CN_DIGIT.put('三', 3);
        CN_DIGIT.put('四', 4);
        CN_DIGIT.put('五', 5);
        CN_DIGIT.put('六', 6);
        CN_DIGIT.put('七', 7);
        CN_DIGIT.put('八', 8);
        CN_DIGIT.put('九', 9);
    }

    public LawSplitReport split(String lawCode,
                                String lawName,
                                String version,
                                String docType,
                                String effectiveDate,
                                String expireDate,
                                String cleanText) {
        String safeExpire = (expireDate == null || expireDate.isBlank()) ? "9999-12-31" : expireDate;
        List<LawParentChunk> parents = splitStatuteParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
        boolean statuteMode = !parents.isEmpty();

        if (!statuteMode) {
            parents = splitNonStatuteParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
        }

        List<LawChildChunk> children = new ArrayList<>();
        for (LawParentChunk parent : parents) {
            children.addAll(splitParentToChildren(parent));
        }

        List<String> missingNos = statuteMode ? auditMissingArticles(parents) : List.of();
        double charLossRate = computeCharLossRate(cleanText, parents);

        return LawSplitReport.builder()
                .lawCode(lawCode)
                .lawName(lawName)
                .version(version)
                .docType(statuteMode ? "STATUTE" : (docType == null || docType.isBlank() ? "INTERPRETATION" : docType))
                .articleCount(parents.size())
                .childCount(children.size())
                .missingArticleNos(missingNos)
                .charLossRate(charLossRate)
                .parents(parents)
                .children(children)
                .build();
    }

    private List<LawParentChunk> splitStatuteParents(String lawCode,
                                                     String lawName,
                                                     String version,
                                                     String effectiveDate,
                                                     String expireDate,
                                                     String cleanText) {
        List<LawParentChunk> parents = new ArrayList<>();
        if (cleanText == null || cleanText.isBlank()) {
            return parents;
        }
        String[] lines = cleanText.split("\n");
        String currentPart = "";
        String currentChapter = "";

        String activeArticleNo = null;
        double activeSeq = 0.0;
        String activePart = "";
        String activeChapter = "";
        StringBuilder activeBody = new StringBuilder();
        double lastSeq = 0.0;

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (PART_PATTERN.matcher(line).matches()) {
                currentPart = line;
                continue;
            }
            if (CHAPTER_PATTERN.matcher(line).matches()) {
                currentChapter = line;
                continue;
            }

            Matcher m = ARTICLE_PATTERN.matcher(line);
            if (m.matches()) {
                String mainCn = m.group(1);
                String subCn = m.group(2);
                String tail = m.group(3) == null ? "" : m.group(3).trim();
                double candidateSeq = parseChineseArticleSeq(mainCn, subCn);

                boolean refFalseSplit = REF_HINT.matcher(tail).find();
                boolean monotonicOk = (lastSeq == 0.0 && candidateSeq > 0.0)
                        || (candidateSeq > lastSeq);

                if (candidateSeq > 0.0 && monotonicOk && !refFalseSplit) {
                    if (activeArticleNo != null) {
                        parents.add(buildParent(lawCode, lawName, version, activePart, activeChapter,
                                activeArticleNo, activeSeq, effectiveDate, expireDate, activeBody.toString().trim()));
                    }
                    activeArticleNo = "第" + mainCn + "条" + (subCn != null ? "之" + subCn : "");
                    activeSeq = candidateSeq;
                    activePart = currentPart;
                    activeChapter = currentChapter;
                    activeBody = new StringBuilder(line);
                    lastSeq = candidateSeq;
                    continue;
                }
            }

            if (activeArticleNo != null) {
                activeBody.append('\n').append(line);
            }
        }

        if (activeArticleNo != null) {
            parents.add(buildParent(lawCode, lawName, version, activePart, activeChapter,
                    activeArticleNo, activeSeq, effectiveDate, expireDate, activeBody.toString().trim()));
        }
        return parents;
    }

    private List<LawParentChunk> splitNonStatuteParents(String lawCode,
                                                        String lawName,
                                                        String version,
                                                        String effectiveDate,
                                                        String expireDate,
                                                        String cleanText) {
        List<LawParentChunk> parents = new ArrayList<>();
        if (cleanText == null || cleanText.isBlank()) {
            return parents;
        }
        String[] lines = cleanText.split("\n");
        List<String> sections = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        boolean sawHeading = false;

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (SECTION_HEADING.matcher(line).find()) {
                sawHeading = true;
                if (!buf.isEmpty()) {
                    sections.add(buf.toString().trim());
                    buf = new StringBuilder();
                }
            }
            if (!buf.isEmpty()) {
                buf.append('\n');
            }
            buf.append(line);
        }
        if (!buf.isEmpty()) {
            sections.add(buf.toString().trim());
        }

        if (!sawHeading || (sections.size() == 1 && sections.getFirst().length() > WINDOW_SIZE)) {
            // 滑窗兜底：500 字 + 80 字重叠
            sections = slidingWindowSplit(cleanText);
        }

        int idx = 1;
        for (String sec : sections) {
            String secNo = "第" + idx + "节";
            parents.add(buildParent(lawCode, lawName, version, "", "", secNo, idx, effectiveDate, expireDate, sec));
            idx++;
        }
        return parents;
    }

    private List<String> slidingWindowSplit(String text) {
        List<String> chunks = new ArrayList<>();
        String compact = text.trim();
        int step = Math.max(1, WINDOW_SIZE - WINDOW_OVERLAP);
        for (int start = 0; start < compact.length(); start += step) {
            int end = Math.min(compact.length(), start + WINDOW_SIZE);
            chunks.add(compact.substring(start, end));
            if (end == compact.length()) {
                break;
            }
        }
        return chunks;
    }

    private LawParentChunk buildParent(String lawCode,
                                       String lawName,
                                       String version,
                                       String partTitle,
                                       String chapterTitle,
                                       String articleNo,
                                       double articleSeq,
                                       String effectiveDate,
                                       String expireDate,
                                       String fullText) {
        String seqKey = (articleSeq == Math.floor(articleSeq))
                ? String.valueOf((int) articleSeq)
                : String.valueOf(articleSeq).replace('.', '_');
        String parentId = lawCode + "_" + version + "_ART" + seqKey;
        return LawParentChunk.builder()
                .parentId(parentId)
                .lawCode(lawCode)
                .lawName(lawName)
                .version(version)
                .partTitle(partTitle == null ? "" : partTitle)
                .chapterTitle(chapterTitle == null ? "" : chapterTitle)
                .articleNo(articleNo)
                .articleSeq(articleSeq)
                .articleHash(PiiMaskUtil.md5Hex(fullText))
                .status("DRAFT")
                .effectiveDate(effectiveDate)
                .expireDate(expireDate)
                .fullText(fullText)
                .build();
    }

    private List<LawChildChunk> splitParentToChildren(LawParentChunk parent) {
        List<LawChildChunk> children = new ArrayList<>();
        String headerPrefix = buildHeaderPrefix(parent);
        String fullText = parent.getFullText();

        if (fullText.length() <= CHILD_SPLIT_THRESHOLD) {
            children.add(buildChild(parent, 1, headerPrefix + "第1款：" + fullText));
            return children;
        }

        String[] paragraphs = fullText.split("\n");
        String leadIn = "";
        int clauseNo = 1;
        for (String rawP : paragraphs) {
            String p = rawP.trim();
            if (p.isEmpty()) {
                continue;
            }
            if (p.endsWith("：") || p.endsWith(":")) {
                leadIn = p;
                children.add(buildChild(parent, clauseNo, headerPrefix + "第" + clauseNo + "款：" + p));
                clauseNo++;
                continue;
            }
            String body;
            if (!leadIn.isEmpty() && ENUM_ITEM_PATTERN.matcher(p).find()) {
                body = leadIn + "\n" + p;
            } else {
                leadIn = "";
                body = p;
            }
            children.add(buildChild(parent, clauseNo, headerPrefix + "第" + clauseNo + "款：" + body));
            clauseNo++;
        }
        return children;
    }

    private String buildHeaderPrefix(LawParentChunk parent) {
        StringBuilder sb = new StringBuilder();
        sb.append('《').append(parent.getLawName()).append('》');
        if (parent.getChapterTitle() != null && !parent.getChapterTitle().isBlank()) {
            sb.append(parent.getChapterTitle()).append(' ');
        }
        sb.append(parent.getArticleNo()).append(' ');
        return sb.toString();
    }

    private LawChildChunk buildChild(LawParentChunk parent, int clauseNo, String enrichedText) {
        return LawChildChunk.builder()
                .childId(parent.getParentId() + "_C" + clauseNo)
                .parentId(parent.getParentId())
                .lawCode(parent.getLawCode())
                .lawName(parent.getLawName())
                .version(parent.getVersion())
                .articleNo(parent.getArticleNo())
                .status("DRAFT")
                .effectiveDate(parent.getEffectiveDate())
                .expireDate(parent.getExpireDate())
                .text(enrichedText)
                .build();
    }

    public static List<String> auditMissingArticleSeqs(List<Double> seqs) {
        if (seqs == null || seqs.size() < 2) {
            return List.of();
        }
        Set<Integer> intSeqs = new HashSet<>();
        int minInt = Integer.MAX_VALUE;
        int maxInt = Integer.MIN_VALUE;
        for (Double seq : seqs) {
            if (seq == null || seq <= 0) {
                continue;
            }
            int val = (int) Math.floor(seq);
            intSeqs.add(val);
            minInt = Math.min(minInt, val);
            maxInt = Math.max(maxInt, val);
        }
        if (intSeqs.size() < 2) {
            return List.of();
        }
        List<String> missing = new ArrayList<>();
        for (int i = minInt; i <= maxInt; i++) {
            if (!intSeqs.contains(i)) {
                missing.add("第" + i + "条");
            }
        }
        return missing;
    }

    private List<String> auditMissingArticles(List<LawParentChunk> parents) {
        return auditMissingArticleSeqs(parents.stream().map(LawParentChunk::getArticleSeq).toList());
    }

    private double computeCharLossRate(String cleanText, List<LawParentChunk> parents) {
        if (cleanText == null || cleanText.isBlank()) {
            return 0.0;
        }
        // 只统计条文正文（排除开头法律标题/编章标题行）时的字符守恒率
        int totalBodyChars = 0;
        for (String line : cleanText.split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || PART_PATTERN.matcher(t).matches() || CHAPTER_PATTERN.matcher(t).matches()) {
                continue;
            }
            totalBodyChars += t.length();
        }
        if (totalBodyChars == 0) {
            return 0.0;
        }
        int coveredChars = 0;
        for (LawParentChunk p : parents) {
            for (String line : p.getFullText().split("\n")) {
                coveredChars += line.trim().length();
            }
        }
        double loss = Math.max(0.0, (double) (totalBodyChars - coveredChars) / totalBodyChars) * 100.0;
        return BigDecimal.valueOf(loss).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    /**
     * 解析完整条号标签（兼容中文“第七十条 / 第一百三十三条之一”与阿拉伯数字“第70条 / 第133条之1”）。
     */
    public static double parseArticleNoLabel(String articleNo) {
        if (articleNo == null || articleNo.isBlank()) {
            return -1.0;
        }
        Matcher m = ARTICLE_PATTERN.matcher(articleNo.trim());
        if (!m.matches()) {
            return -1.0;
        }
        return parseChineseArticleSeq(m.group(1), m.group(2));
    }

    /**
     * 条号数字解析为单调递增浮点序数（同时支持中文数字与阿拉伯数字）。
     */
    public static double parseChineseArticleSeq(String mainCn, String subCn) {
        int mainVal = parseChineseNumber(mainCn);
        if (mainVal <= 0) {
            return -1.0;
        }
        if (subCn == null || subCn.isBlank()) {
            return mainVal;
        }
        int subVal = parseChineseNumber(subCn);
        if (subVal <= 0) {
            return mainVal;
        }
        double frac = subVal < 10 ? subVal / 10.0 : subVal / 100.0;
        return mainVal + frac;
    }

    public static int parseChineseNumber(String token) {
        if (token == null || token.isBlank()) {
            return -1;
        }
        String trimmed = token.trim();
        if (trimmed.chars().allMatch(Character::isDigit)) {
            try {
                return Integer.parseInt(trimmed);
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        int total = 0;
        int current = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (CN_DIGIT.containsKey(c)) {
                current = CN_DIGIT.get(c);
            } else if (c == '十') {
                total += (current == 0 ? 1 : current) * 10;
                current = 0;
            } else if (c == '百') {
                total += (current == 0 ? 1 : current) * 100;
                current = 0;
            } else if (c == '千') {
                total += (current == 0 ? 1 : current) * 1000;
                current = 0;
            } else {
                return -1;
            }
        }
        total += current;
        return total;
    }
}

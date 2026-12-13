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
    private static final int ENUM_SPLIT_THRESHOLD = 220;
    private static final int MULTI_CLAUSE_SPLIT_THRESHOLD = 250;
    private static final int WINDOW_SIZE = 500;
    private static final int WINDOW_OVERLAP = 80;
    private static final Pattern EXPLICIT_CLAUSE_PREFIX = Pattern.compile("^第[一二三四五六七八九十0-9]+款");

    private static final Pattern PART_PATTERN = Pattern.compile("^第[一二三四五六七八九十百零〇0-9]+编(\\s+.*|\\s*)$");
    private static final Pattern CHAPTER_PATTERN = Pattern.compile("^第[一二三四五六七八九十百零〇0-9]+章(\\s+.*|\\s*)$");
    private static final Pattern SECTION_PATTERN = Pattern.compile("^第[一二三四五六七八九十百零〇0-9]+节(\\s+.*|\\s*)$");
    private static final Pattern ARTICLE_PATTERN = Pattern.compile(
            "^第([一二三四五六七八九十百千零〇0-9]+)条(?:之([一二三四五六七八九十0-9]+))?(\\s+.*|\\s*)$"
    );
    // 仅拦截绝不可能作为独立法条开头的语法引用续接词（紧贴条号的“第十一条办理/规定”已由 ARTICLE_PATTERN 的空白约束拦掉）
    private static final Pattern REF_HINT = Pattern.compile(
            "^(的规定|之规定|所列|、|，|；|和|及|或者|至|以及)"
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
        String currentSection = "";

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
            if (isHeadingLine(PART_PATTERN, line)) {
                currentPart = normalizeHeadingTitle(line);
                currentChapter = "";
                currentSection = "";
                continue;
            }
            if (isHeadingLine(CHAPTER_PATTERN, line)) {
                currentChapter = normalizeHeadingTitle(line);
                currentSection = "";
                continue;
            }
            if (isHeadingLine(SECTION_PATTERN, line)) {
                currentSection = normalizeHeadingTitle(line);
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
                    activeChapter = formatChapterTitle(currentChapter, currentSection);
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

    public List<LawChildChunk> splitParentToChildren(LawParentChunk parent) {
        List<LawChildChunk> children = new ArrayList<>();
        String headerPrefix = buildHeaderPrefix(parent);
        String fullText = parent.getFullText() == null ? "" : parent.getFullText().trim();
        String bodyWithoutArticleNo = stripLeadingArticleNo(fullText, parent.getArticleNo());

        String[] rawParagraphs = bodyWithoutArticleNo.split("\n");
        List<String> paragraphs = new ArrayList<>();
        for (String rp : rawParagraphs) {
            String p = rp.trim();
            if (!p.isEmpty()) {
                paragraphs.add(p);
            }
        }
        if (paragraphs.isEmpty()) {
            return children;
        }

        boolean hasEnumItems = paragraphs.stream().anyMatch(p -> ENUM_ITEM_PATTERN.matcher(p).find());
        boolean shouldSplit = fullText.length() > CHILD_SPLIT_THRESHOLD
                || (hasEnumItems && fullText.length() > ENUM_SPLIT_THRESHOLD)
                || (paragraphs.size() >= 3 && fullText.length() > MULTI_CLAUSE_SPLIT_THRESHOLD);

        if (!shouldSplit || paragraphs.size() == 1) {
            children.add(buildChild(parent, 1, headerPrefix + bodyWithoutArticleNo));
            return children;
        }

        // 严格按《立法技术规范》区分「款」与「项」：
        // 1) 仅非列举自然段递增款号（第1款、第2款...）；
        // 2) 冒号引导句若紧跟（一）（二）列举项，只注入到后续各项（不单独生成空壳子块），且各项共享同一款号；
        // 3) 若正文自身已显式以“第X款”开头，不重复追加款号标签。
        int childSeq = 1;
        int clauseNo = 0;
        String activeLeadIn = "";
        int leadInClauseNo = 0;

        for (int i = 0; i < paragraphs.size(); i++) {
            String p = paragraphs.get(i);
            boolean isEnum = ENUM_ITEM_PATTERN.matcher(p).find();

            if (isEnum) {
                int targetClause = leadInClauseNo > 0 ? leadInClauseNo : Math.max(1, clauseNo);
                String content = activeLeadIn.isEmpty() ? p : (activeLeadIn + "\n" + p);
                String label = buildClauseLabel(targetClause, content);
                children.add(buildChild(parent, childSeq++, headerPrefix + label + content));
                continue;
            }

            clauseNo++;
            boolean nextIsEnum = (i + 1 < paragraphs.size())
                    && ENUM_ITEM_PATTERN.matcher(paragraphs.get(i + 1)).find();
            if ((p.endsWith("：") || p.endsWith(":")) && nextIsEnum) {
                activeLeadIn = p;
                leadInClauseNo = clauseNo;
                continue;
            }

            activeLeadIn = "";
            leadInClauseNo = 0;
            String label = buildClauseLabel(clauseNo, p);
            children.add(buildChild(parent, childSeq++, headerPrefix + label + p));
        }
        return children;
    }

    private String stripLeadingArticleNo(String fullText, String articleNo) {
        if (fullText == null || fullText.isEmpty() || articleNo == null || articleNo.isBlank()) {
            return fullText == null ? "" : fullText;
        }
        if (fullText.startsWith(articleNo)) {
            String rest = fullText.substring(articleNo.length());
            if (rest.isEmpty() || Character.isWhitespace(rest.charAt(0))) {
                return rest.stripLeading();
            }
        }
        return fullText;
    }

    private String buildClauseLabel(int clauseNo, String content) {
        if (content != null && EXPLICIT_CLAUSE_PREFIX.matcher(content).find()) {
            return "";
        }
        return "第" + clauseNo + "款：";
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

    private boolean isHeadingLine(Pattern pattern, String line) {
        if (line == null || line.isEmpty() || !pattern.matcher(line).matches()) {
            return false;
        }
        char last = line.charAt(line.length() - 1);
        return last != '。' && last != '；' && last != '：' && last != '？' && last != '！'
                && last != ';' && last != ':' && last != '.';
    }

    /**
     * 清洗编/章/节标题内部的公文拉宽空格：保留“第一章 ”与标题名之间的单空格，
     * 消除标题名内部汉字之间的排版空格（如“第一章 总  则”→“第一章 总则”、“第一节 调  查”→“第一节 调查”），
     * 避免 IK 分词器与 Embedding Tokenizer 把“总则/调查/决定/执行/附则”拆碎成单字。
     */
    private String normalizeHeadingTitle(String line) {
        if (line == null || line.isBlank()) {
            return "";
        }
        String trimmed = line.trim();
        int splitIdx = -1;
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i))) {
                splitIdx = i;
                break;
            }
        }
        if (splitIdx < 0) {
            return trimmed;
        }
        String prefix = trimmed.substring(0, splitIdx);
        String title = trimmed.substring(splitIdx).trim().replaceAll("(?<=[\\u4e00-\\u9fa5])\\s+(?=[\\u4e00-\\u9fa5])", "");
        return title.isEmpty() ? prefix : (prefix + " " + title);
    }

    private String formatChapterTitle(String chapter, String section) {
        String c = chapter == null ? "" : chapter.trim();
        String s = section == null ? "" : section.trim();
        String combined;
        if (!c.isEmpty() && !s.isEmpty()) {
            combined = c + " / " + s;
        } else {
            combined = !c.isEmpty() ? c : s;
        }
        return combined.length() > 250 ? combined.substring(0, 250) : combined;
    }

    private double computeCharLossRate(String cleanText, List<LawParentChunk> parents) {
        if (cleanText == null || cleanText.isBlank()) {
            return 0.0;
        }
        // 只统计条文正文（排除开头法律标题/编章节标题行）时的字符守恒率
        int totalBodyChars = 0;
        for (String line : cleanText.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()
                    || isHeadingLine(PART_PATTERN, t)
                    || isHeadingLine(CHAPTER_PATTERN, t)
                    || isHeadingLine(SECTION_PATTERN, t)) {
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

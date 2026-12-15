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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 法律垂直 RAG 多策略路由父子切片器（按 docType 显式路由，防止非成文法被文内引用条号劫持）：
 * - STATUTE（成文法）：编/章/节/条/款/项状态机 + 第一条之前前置内容（序言/前言/题注与说明）完整保留（seq=0）+ 条号连续性与字符守恒审计；
 * - INTERPRETATION（司法解释）：仅当正式条文 ≥ 2 条且占正文 ≥ 50% 才走条款切片，否则自动路由公文标题树；
 * - GUIDELINE（执法指引/红头通知/裁量基准/纪要）：强制走中文公文标题树 + 500+80 重叠滑窗，绝不被文内引用条号误切；
 * - CASE（判决书/指导案例/案件记录）：强制走裁判文书/案例语义结构锚点 + 500+80 重叠滑窗，绝不被文内引用法条误切。
 */
@Component
public class LawParentChildSplitter {

    public static final String TYPE_STATUTE = "STATUTE";
    public static final String TYPE_INTERPRETATION = "INTERPRETATION";
    public static final String TYPE_GUIDELINE = "GUIDELINE";
    public static final String TYPE_CASE = "CASE";

    private static final int CHILD_SPLIT_THRESHOLD = 350;
    private static final int ENUM_SPLIT_THRESHOLD = 220;
    private static final int MULTI_CLAUSE_SPLIT_THRESHOLD = 250;
    private static final int WINDOW_SIZE = 500;
    private static final int WINDOW_OVERLAP = 80;

    private static final Pattern EXPLICIT_CLAUSE_PREFIX = Pattern.compile("^第[一二三四五六七八九十0-9]+款");
    private static final Pattern TOC_ONLY_LINE = Pattern.compile("^目\\s*录$");
    private static final Pattern PREAMBLE_TITLE_LINE = Pattern.compile("^序\\s*言$");
    private static final Pattern FOREWORD_TITLE_LINE = Pattern.compile("^前\\s*言$");

    private static final Pattern PART_PATTERN = Pattern.compile("^第[一二三四五六七八九十百零〇0-9]+编(\\s+.*|\\s*)$");
    private static final Pattern CHAPTER_PATTERN = Pattern.compile("^第[一二三四五六七八九十百零〇0-9]+章(\\s+.*|\\s*)$");
    private static final Pattern SECTION_PATTERN = Pattern.compile("^第[一二三四五六七八九十百零〇0-9]+节(\\s+.*|\\s*)$");
    private static final Pattern ARTICLE_PATTERN = Pattern.compile(
            "^第([一二三四五六七八九十百千零〇0-9]+)条(?:之([一二三四五六七八九十0-9]+))?(\\s+.*|\\s*)$"
    );
    // 仅拦截绝不可能作为独立法条开头的语法引用续接词
    private static final Pattern REF_HINT = Pattern.compile(
            "^(的规定|之规定|所列|、|，|；|和|及|或者|至|以及)"
    );
    private static final Pattern ENUM_ITEM_PATTERN = Pattern.compile(
            "^(（[一二三四五六七八九十百]+）|\\([一二三四五六七八九十百]+\\)|\\d+[.、])"
    );
    private static final Pattern GUIDELINE_HEADING = Pattern.compile(
            "^([一二三四五六七八九十]+、|（[一二三四五六七八九十]+）|\\([一二三四五六七八九十]+\\)|\\d+\\.(?!\\d))"
    );
    private static final Pattern CASE_ANCHOR_PATTERN = Pattern.compile(
            "^(【(关键词|裁判要点|相关法条|基本案情|裁判结果|裁判理由|典型意义|案件经过|争议焦点)】|"
                    + "(公诉机关|原告|被告人|上诉人|被上诉人|申请人|被申请人|第三人|当事人信息|审理经过|"
                    + "经审理查明|本院查明|经审查查明|经依法审查查明|基本案情|案件事实|争议焦点|"
                    + "本院认为|裁判理由|裁判要旨|判决如下|裁定如下|决定如下|处理结果)[：:，,\\s]?)"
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
        String requestedType = normalizeDocType(docType);

        List<LawParentChunk> parents;
        boolean runArticleAudit;
        String resolvedDocType = requestedType;

        switch (requestedType) {
            case TYPE_GUIDELINE -> {
                parents = splitGuidelineParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
                runArticleAudit = false;
            }
            case TYPE_CASE -> {
                parents = splitCaseParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
                runArticleAudit = false;
            }
            case TYPE_INTERPRETATION -> {
                StatuteParseOutcome probe = splitStatuteParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
                int totalBodyChars = countBodyChars(cleanText);
                double articleCoverage = totalBodyChars == 0 ? 0.0 : (double) probe.formalArticleChars() / totalBodyChars;
                if (probe.formalArticleCount() >= 2 && articleCoverage >= 0.50) {
                    parents = probe.parents();
                    runArticleAudit = true;
                } else {
                    parents = splitGuidelineParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
                    runArticleAudit = false;
                }
            }
            default -> {
                // STATUTE 成文法模式（仅当全文 0 条第X条时兜底降级为公文/滑窗模式）
                StatuteParseOutcome outcome = splitStatuteParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
                if (outcome.formalArticleCount() > 0) {
                    parents = outcome.parents();
                    runArticleAudit = true;
                    resolvedDocType = TYPE_STATUTE;
                } else {
                    parents = splitGuidelineParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
                    runArticleAudit = false;
                    resolvedDocType = TYPE_GUIDELINE;
                }
            }
        }

        List<LawChildChunk> children = new ArrayList<>();
        for (LawParentChunk parent : parents) {
            children.addAll(splitParentToChildren(parent));
        }

        List<String> missingNos = runArticleAudit ? auditMissingArticles(parents) : List.of();
        double charLossRate = computeCharLossRate(cleanText, parents, runArticleAudit);

        return LawSplitReport.builder()
                .lawCode(lawCode)
                .lawName(lawName)
                .version(version)
                .docType(resolvedDocType)
                .articleCount(parents.size())
                .childCount(children.size())
                .missingArticleNos(missingNos)
                .charLossRate(charLossRate)
                .parents(parents)
                .children(children)
                .build();
    }

    private String normalizeDocType(String raw) {
        if (raw == null || raw.isBlank()) {
            return TYPE_STATUTE;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case TYPE_INTERPRETATION -> TYPE_INTERPRETATION;
            case TYPE_GUIDELINE, "NOTICE", "BENCHMARK" -> TYPE_GUIDELINE;
            case TYPE_CASE, "JUDGMENT" -> TYPE_CASE;
            default -> TYPE_STATUTE;
        };
    }

    private record StatuteParseOutcome(List<LawParentChunk> parents, int formalArticleCount, int formalArticleChars) {
    }

    /**
     * 策略 1：成文法状态机（保留第一条之前全部实质前置内容为 seq=0 的“序言/前言/题注与说明”父块）。
     */
    private StatuteParseOutcome splitStatuteParents(String lawCode,
                                                    String lawName,
                                                    String version,
                                                    String effectiveDate,
                                                    String expireDate,
                                                    String cleanText) {
        List<LawParentChunk> parents = new ArrayList<>();
        if (cleanText == null || cleanText.isBlank()) {
            return new StatuteParseOutcome(parents, 0, 0);
        }
        String[] lines = cleanText.split("\n");
        String currentPart = "";
        String currentChapter = "";
        String currentSection = "";

        List<String> preambleLines = new ArrayList<>();
        String activeArticleNo = null;
        double activeSeq = 0.0;
        String activePart = "";
        String activeChapter = "";
        StringBuilder activeBody = new StringBuilder();
        double lastSeq = 0.0;

        int formalCount = 0;
        int formalChars = 0;

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || TOC_ONLY_LINE.matcher(line).matches()) {
                continue;
            }
            // 1) 三层章节状态机：遇到上级标题时自动清空下级（如进入新“章”清空旧“节”）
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

            // 2) 正式条号状态机：要求条号单调递增且不命中语法引用续接词（如“第七十一条的规定”）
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
                    if (activeArticleNo == null && !preambleLines.isEmpty()) {
                        // 首次遇到正式条文前，把前面收集的序言/前言/题注打包为 seq=0 父块，防止如《宪法》序言丢字
                        LawParentChunk preamble = buildPreambleParent(
                                lawCode, lawName, version, effectiveDate, expireDate, preambleLines
                        );
                        if (preamble != null) {
                            parents.add(preamble);
                        }
                    } else if (activeArticleNo != null) {
                        // 收尾上一条正式法条
                        String body = activeBody.toString().trim();
                        parents.add(buildParent(lawCode, lawName, version, activePart, activeChapter,
                                activeArticleNo, activeSeq, effectiveDate, expireDate, body));
                        formalCount++;
                        formalChars += countNonWhitespaceLinesChars(body);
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

            // 3) 普通正文行：已进入正式法条则追加到当前条文，否则暂存进前置序言/题注缓冲区
            if (activeArticleNo != null) {
                activeBody.append('\n').append(line);
            } else {
                preambleLines.add(line);
            }
        }

        if (activeArticleNo != null) {
            String body = activeBody.toString().trim();
            parents.add(buildParent(lawCode, lawName, version, activePart, activeChapter,
                    activeArticleNo, activeSeq, effectiveDate, expireDate, body));
            formalCount++;
            formalChars += countNonWhitespaceLinesChars(body);
        }
        return new StatuteParseOutcome(parents, formalCount, formalChars);
    }

    private LawParentChunk buildPreambleParent(String lawCode,
                                               String lawName,
                                               String version,
                                               String effectiveDate,
                                               String expireDate,
                                               List<String> preambleLines) {
        String label = "题注与说明";
        List<String> cleaned = new ArrayList<>();
        for (String line : preambleLines) {
            if (PREAMBLE_TITLE_LINE.matcher(line).matches()) {
                label = "序言";
                continue;
            }
            if (FOREWORD_TITLE_LINE.matcher(line).matches()) {
                label = "前言";
                continue;
            }
            cleaned.add(line);
        }
        String text = String.join("\n", cleaned).trim();
        if (text.isEmpty()) {
            return null;
        }
        return buildParent(lawCode, lawName, version, "", label, label, 0.0, effectiveDate, expireDate, text);
    }

    /**
     * 策略 2：公文/执法指引/裁量基准/会议纪要切片（按中文公文标题树或 500+80 重叠滑窗，绝不被文内引用条号劫持）。
     */
    private List<LawParentChunk> splitGuidelineParents(String lawCode,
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
        List<String> sectionTitles = new ArrayList<>();
        List<String> sectionBodies = new ArrayList<>();
        String currentTitle = "导语与说明";
        StringBuilder buf = new StringBuilder();
        boolean sawHeading = false;

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || TOC_ONLY_LINE.matcher(line).matches()) {
                continue;
            }
            if (isGuidelineHeading(line)) {
                sawHeading = true;
                if (!buf.isEmpty()) {
                    sectionTitles.add(currentTitle);
                    sectionBodies.add(buf.toString().trim());
                    buf = new StringBuilder();
                }
                currentTitle = line.length() > 40 ? line.substring(0, 40) : line;
            }
            if (!buf.isEmpty()) {
                buf.append('\n');
            }
            buf.append(line);
        }
        if (!buf.isEmpty()) {
            sectionTitles.add(currentTitle);
            sectionBodies.add(buf.toString().trim());
        }

        if (!sawHeading || (sectionBodies.size() == 1 && sectionBodies.getFirst().length() > WINDOW_SIZE)) {
            List<String> windows = slidingWindowSplit(cleanText);
            for (int i = 0; i < windows.size(); i++) {
                String label = "第" + (i + 1) + "段";
                parents.add(buildParent(lawCode, lawName, version, "", "公文正文", label, i + 1, effectiveDate, expireDate, windows.get(i)));
            }
            return parents;
        }

        int seq = 1;
        for (int i = 0; i < sectionBodies.size(); i++) {
            String body = sectionBodies.get(i);
            String title = sectionTitles.get(i);
            if (body.length() > WINDOW_SIZE * 2) {
                List<String> subWindows = slidingWindowSplit(body);
                for (String subWindow : subWindows) {
                    String secNo = "第" + seq + "节";
                    parents.add(buildParent(lawCode, lawName, version, "", title, secNo, seq, effectiveDate, expireDate, subWindow));
                    seq++;
                }
            } else {
                String secNo = "第" + seq + "节";
                parents.add(buildParent(lawCode, lawName, version, "", title, secNo, seq, effectiveDate, expireDate, body));
                seq++;
            }
        }
        return parents;
    }

    /**
     * 策略 3：裁判文书/指导案例/案件记录切片（按当事人/查明事实/本院认为/裁判结果等法律文书锚点切分，绝不被文内引用法条劫持）。
     */
    private List<LawParentChunk> splitCaseParents(String lawCode,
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
        List<String> labels = new ArrayList<>();
        List<String> bodies = new ArrayList<>();
        String activeLabel = "文书首部与案由";
        StringBuilder buf = new StringBuilder();
        boolean sawAnchor = false;

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher m = CASE_ANCHOR_PATTERN.matcher(line);
            if (m.find()) {
                sawAnchor = true;
                if (!buf.isEmpty()) {
                    labels.add(activeLabel);
                    bodies.add(buf.toString().trim());
                    buf = new StringBuilder();
                }
                String matched = m.group(1).replaceAll("[：:，,\\s【】]+$", "").replaceFirst("^【", "");
                activeLabel = matched.isEmpty() ? "案件段落" : matched;
            }
            if (!buf.isEmpty()) {
                buf.append('\n');
            }
            buf.append(line);
        }
        if (!buf.isEmpty()) {
            labels.add(activeLabel);
            bodies.add(buf.toString().trim());
        }

        if (!sawAnchor) {
            List<String> windows = slidingWindowSplit(cleanText);
            for (int i = 0; i < windows.size(); i++) {
                String label = "案例第" + (i + 1) + "段";
                parents.add(buildParent(lawCode, lawName, version, "", "案情与裁判", label, i + 1, effectiveDate, expireDate, windows.get(i)));
            }
            return parents;
        }

        int seq = 1;
        Map<String, Integer> labelDupCounter = new HashMap<>();
        for (int i = 0; i < bodies.size(); i++) {
            String baseLabel = labels.get(i);
            String body = bodies.get(i);
            int dup = labelDupCounter.merge(baseLabel, 1, Integer::sum);
            String uniqueLabel = dup == 1 ? baseLabel : (baseLabel + "(" + dup + ")");
            parents.add(buildParent(lawCode, lawName, version, "", uniqueLabel, uniqueLabel, seq, effectiveDate, expireDate, body));
            seq++;
        }
        return parents;
    }

    private boolean isGuidelineHeading(String line) {
        if (line == null || line.isEmpty() || !GUIDELINE_HEADING.matcher(line).find()) {
            return false;
        }
        // 标题行一般较短，或不以句末标点结尾
        char last = line.charAt(line.length() - 1);
        if (line.length() <= 45) {
            return last != '。' && last != '；';
        }
        return false;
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

        // 前置序言（seq==0）或非成文法父块（GUIDELINE / CASE）：不套用立法“第X款”，按自然段 + 超长滑窗拆分
        if (!isStatuteArticleParent(parent)) {
            if (fullText.length() <= CHILD_SPLIT_THRESHOLD) {
                children.add(buildChild(parent, 1, headerPrefix + bodyWithoutArticleNo));
                return children;
            }
            int childSeq = 1;
            for (String p : paragraphs) {
                if (p.length() > WINDOW_SIZE) {
                    for (String win : slidingWindowSplit(p)) {
                        children.add(buildChild(parent, childSeq++, headerPrefix + win));
                    }
                } else {
                    children.add(buildChild(parent, childSeq++, headerPrefix + p));
                }
            }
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

        // 严格按《立法技术规范》区分「款」与「项」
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

    private boolean isStatuteArticleParent(LawParentChunk parent) {
        if (parent == null || parent.getArticleSeq() <= 0.0 || parent.getArticleNo() == null) {
            return false;
        }
        return ARTICLE_PATTERN.matcher(parent.getArticleNo().trim()).matches();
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
        String ch = parent.getChapterTitle() == null ? "" : parent.getChapterTitle().trim();
        String art = parent.getArticleNo() == null ? "" : parent.getArticleNo().trim();
        if (!ch.isEmpty() && !ch.equals(art)) {
            sb.append(ch).append(' ');
        }
        if (!art.isEmpty()) {
            sb.append(art).append(' ');
        }
        return sb.toString();
    }

    private LawChildChunk buildChild(LawParentChunk parent, int childSeq, String enrichedText) {
        return LawChildChunk.builder()
                .childId(parent.getParentId() + "_C" + childSeq)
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

    private int countBodyChars(String cleanText) {
        if (cleanText == null || cleanText.isBlank()) {
            return 0;
        }
        int total = 0;
        for (String line : cleanText.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()
                    || TOC_ONLY_LINE.matcher(t).matches()
                    || PREAMBLE_TITLE_LINE.matcher(t).matches()
                    || FOREWORD_TITLE_LINE.matcher(t).matches()
                    || isHeadingLine(PART_PATTERN, t)
                    || isHeadingLine(CHAPTER_PATTERN, t)
                    || isHeadingLine(SECTION_PATTERN, t)) {
                continue;
            }
            total += t.length();
        }
        return total;
    }

    private int countNonWhitespaceLinesChars(String text) {
        int total = 0;
        for (String line : text.split("\n")) {
            total += line.trim().length();
        }
        return total;
    }

    private double computeCharLossRate(String cleanText, List<LawParentChunk> parents, boolean statuteStyle) {
        if (cleanText == null || cleanText.isBlank()) {
            return 0.0;
        }
        int totalBodyChars = statuteStyle ? countBodyChars(cleanText) : countNonWhitespaceLinesChars(cleanText);
        if (totalBodyChars == 0) {
            return 0.0;
        }
        int coveredChars = 0;
        for (LawParentChunk p : parents) {
            coveredChars += countNonWhitespaceLinesChars(p.getFullText());
        }
        double loss = Math.max(0.0, (double) (totalBodyChars - coveredChars) / totalBodyChars) * 100.0;
        return BigDecimal.valueOf(loss).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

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
            return -1.0;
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

package com.lexguard.rag.service;

import com.lexguard.common.util.PiiMaskUtil;
import com.lexguard.rag.model.LawChildChunk;
import com.lexguard.rag.model.LawParentChunk;
import com.lexguard.rag.model.LawSplitReport;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 法律垂直 RAG 标准父子切片器（严格对齐 LangChain ParentDocumentRetriever / LlamaIndex HierarchicalNodeParser / RAGFlow Chunk Packing）：
 *
 * <p><b>全系统唯二通用尺度（4:1 ~ 5:1 父子配比，零单文档特调魔数）</b>：
 * <ul>
 *   <li><b>父块 Parent（{@value #PARENT_CHUNK_SIZE} / {@value #PARENT_CHUNK_OVERLAP}）</b>：
 *       所有非正式法条段落（题注与文首、附件、公文节、裁判文书节）统一上限 2000 字、重叠 200 字；
 *       正式法条 {@code 第X条} 作为法律引据与 {@code articleHash} 增量 Diff 的业务主键保持单条完整。</li>
 *   <li><b>子块 Child（{@value #CHILD_CHUNK_SIZE} / {@value #CHILD_CHUNK_OVERLAP}）</b>：
 *       所有检索子块统一目标窗 450 字、边界重叠 80 字（中文 Embedding 黄金甜点，保证正文占比 ≥80%，防前缀淹没与刷屏 ES Top-30）。</li>
 * </ul>
 *
 * <p><b>4 类文档树建父块策略</b>：
 * <ul>
 *   <li><b>STATUTE（成文法）</b>：第一条前所有非章标题正文原样保留为统一「题注与文首」（不猜名、不删字）；
 *       正式条文维护 编/分编/章/节 4 级栈 + 独立附则 + 单调条号；最后一条后独立切出附件/附录/附表；</li>
 *   <li><b>INTERPRETATION（司法解释）</b>：正式条文 ≥2 且正文覆盖率 ≥50% 走成文法，否则走公文标题栈；</li>
 *   <li><b>GUIDELINE（公文/裁量基准）</b>：GB/T 9704 2 级容器标题栈（{@code 一、 / （一）}）拼上位路径防空壳父块；</li>
 *   <li><b>CASE（裁判文书/指导案例）</b>：仅主结构锚点切节，首部与当事人自动收敛，进入正文后不被“被告人辩称”或引用法条误切。</li>
 * </ul>
 */
@Component
public class LawParentChildSplitter {

    public static final String TYPE_STATUTE = "STATUTE";
    public static final String TYPE_INTERPRETATION = "INTERPRETATION";
    public static final String TYPE_GUIDELINE = "GUIDELINE";
    public static final String TYPE_CASE = "CASE";

    /** 非正式法条父块通用目标窗口与重叠（对标 LlamaIndex 2048/512 与 LangChain 2000/400 工业标准） */
    public static final int PARENT_CHUNK_SIZE = 2000;
    public static final int PARENT_CHUNK_OVERLAP = 200;

    /** 全部检索子块通用目标窗口与重叠（中文 Embedding 250~500 字黄金甜点） */
    public static final int CHILD_CHUNK_SIZE = 450;
    public static final int CHILD_CHUNK_OVERLAP = 80;

    private static final String FRONTMATTER_LABEL = "题注与文首";
    /** 中英双语标准递归分隔层级（句末标点 → 逗号 → 顿号 → 空格 → 字符硬切；不放裸 '.' 防劈断小数/版本号/日期） */
    private static final String[] SENTENCE_SEPARATORS = {
            "。", "；", "！", "？", ". ", "; ", "! ", "? ", ";", "!", "?", "，", ",", "、", " "
    };

    private static final Pattern EXPLICIT_CLAUSE_PREFIX = Pattern.compile("^第[一二三四五六七八九十0-9]+款");
    private static final Pattern TOC_ONLY_LINE = Pattern.compile("^目\\s*录$");
    private static final Pattern SUPPLEMENTARY_CHAPTER_LINE = Pattern.compile("^附\\s*则$");
    private static final Pattern APPENDIX_HEADING_PATTERN = Pattern.compile(
            "^(附\\s*件|附\\s*录|附\\s*表)(?:[一二三四五六七八九十0-9]+)?(?:[：:\\s].*|$)"
    );

    private static final Pattern PART_PATTERN = Pattern.compile("^第[一二三四五六七八九十百零〇0-9]+编(\\s+.*|\\s*)$");
    private static final Pattern SUB_PART_PATTERN = Pattern.compile("^第[一二三四五六七八九十百零〇0-9]+分编(\\s+.*|\\s*)$");
    private static final Pattern CHAPTER_PATTERN = Pattern.compile("^第[一二三四五六七八九十百零〇0-9]+章(\\s+.*|\\s*)$");
    private static final Pattern SECTION_PATTERN = Pattern.compile("^第[一二三四五六七八九十百零〇0-9]+节(\\s+.*|\\s*)$");
    private static final Pattern ARTICLE_PATTERN = Pattern.compile(
            "^第([一二三四五六七八九十百千零〇0-9]+)条(?:之([一二三四五六七八九十0-9]+))?(\\s+.*|\\s*)$"
    );
    /** 仅拦截绝不可能作为独立法条开头的语法引用续接词（绝不误杀动词开头法条） */
    private static final Pattern REF_HINT = Pattern.compile(
            "^(的规定|之规定|所列|、|，|；|和|及|或者|至|以及)"
    );
    private static final Pattern ENUM_ITEM_PATTERN = Pattern.compile(
            "^(（[一二三四五六七八九十百]+）|\\([一二三四五六七八九十百]+\\)|\\d+[.、](?!\\d))"
    );

    /** 公文 2 级容器标题（一级“一、”，二级“（一）”） */
    private static final Pattern GUIDELINE_H1_PATTERN = Pattern.compile("^[一二三四五六七八九十百]+、.*");
    private static final Pattern GUIDELINE_H2_PATTERN = Pattern.compile("^(?:（[一二三四五六七八九十百]+）|\\([一二三四五六七八九十百]+\\)).*");

    /** 裁判文书与指导案例主结构锚点（不含正文高频“被告人/原告”，防“本院认为”中途误切） */
    private static final Pattern CASE_MAJOR_ANCHOR_PATTERN = Pattern.compile(
            "^(【(关键词|裁判要点|相关法条|基本案情|裁判结果|裁判理由|典型意义|案件经过|争议焦点|案情简介|处理结果)】|"
                    + "(审理经过|经审理查明|本院查明|经审查查明|经依法审查查明|基本案情|案件事实|争议焦点|"
                    + "本院认为|裁判理由|裁判要旨|判决如下|裁定如下|决定如下|处理结果)(?:[：:，,\\s]|$))"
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

    /**
     * 法律文档父子切片总入口：
     * 按 {@code docType} 路由到对应父块构建策略（成文法 / 司法解释覆盖率自适应 / 公文 2 级标题栈 / 裁判文书主锚点），
     * 随后将全部父块按统一 450/80 尺度拆解为带上下文前缀的检索子块，并输出漏条审计与字符损耗率报告。
     *
     * @param lawCode       法规业务编码
     * @param lawName       法规正式名称
     * @param version       版本号
     * @param docType       文档类型策略（STATUTE / INTERPRETATION / GUIDELINE / CASE）
     * @param effectiveDate 生效日期（yyyy-MM-dd）
     * @param expireDate    失效日期（为空默认 9999-12-31）
     * @param cleanText     清洗后的文档正文
     * @return 包含父块、子块、漏条列表与字符损耗率的完整切片报告
     */
    public LawSplitReport split(String lawCode,
                                String lawName,
                                String version,
                                String docType,
                                String effectiveDate,
                                String expireDate,
                                String cleanText) {
        String safeExpire = (expireDate == null || expireDate.isBlank()) ? "9999-12-31" : expireDate;
        String requestedType = normalizeDocType(docType);

        ParentBuildOutcome outcome;
        boolean runArticleAudit;
        String resolvedDocType = requestedType;

        switch (requestedType) {
            case TYPE_GUIDELINE -> {
                outcome = splitGuidelineParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
                runArticleAudit = false;
            }
            case TYPE_CASE -> {
                outcome = splitCaseParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
                runArticleAudit = false;
            }
            case TYPE_INTERPRETATION -> {
                ParentBuildOutcome probe = splitStatuteParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
                int totalBodyChars = Math.max(0, countNonWhitespaceLinesChars(cleanText) - probe.skippedHeadingChars());
                double articleCoverage = totalBodyChars == 0 ? 0.0 : (double) probe.formalArticleChars() / totalBodyChars;
                if (probe.formalArticleCount() >= 2 && articleCoverage >= 0.50) {
                    outcome = probe;
                    runArticleAudit = true;
                } else {
                    outcome = splitGuidelineParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
                    runArticleAudit = false;
                }
            }
            default -> {
                ParentBuildOutcome statuteOutcome = splitStatuteParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
                if (statuteOutcome.formalArticleCount() > 0) {
                    outcome = statuteOutcome;
                    runArticleAudit = true;
                    resolvedDocType = TYPE_STATUTE;
                } else {
                    outcome = splitGuidelineParents(lawCode, lawName, version, effectiveDate, safeExpire, cleanText);
                    runArticleAudit = false;
                    resolvedDocType = TYPE_GUIDELINE;
                }
            }
        }

        List<LawParentChunk> parents = outcome.parents();
        List<LawChildChunk> children = new ArrayList<>();
        for (LawParentChunk parent : parents) {
            children.addAll(splitParentToChildren(parent));
        }

        List<String> missingNos = runArticleAudit ? auditMissingArticles(parents) : List.of();
        double charLossRate = computeCharLossRate(cleanText, parents, outcome.skippedHeadingChars());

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

    /** 将外部传入的 docType 别名归一化为四大标准策略常量（缺省回退 {@link #TYPE_STATUTE}） */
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

    /** 父块构建阶段内部输出（含父块列表、正式条文统计与已吸收为元数据的结构标题字数，供损耗率与覆盖率计算） */
    private record ParentBuildOutcome(
            List<LawParentChunk> parents,
            int formalArticleCount,
            int formalArticleChars,
            int skippedHeadingChars
    ) {
    }

    // ==================== 策略 1：成文法状态机（题注与文首 / 正式条文 / 后置附件） ====================

    /**
     * 成文法父块切分状态机：
     * 维护 4 级标题栈（编/分编/章/节）与单调递增正式条号校验（防条文内引用误切），
     * 第一条之前完整保留为“题注与文首”，最后一条之后的附件/附录/附表独立切分不吞入末条。
     */
    private ParentBuildOutcome splitStatuteParents(String lawCode,
                                                   String lawName,
                                                   String version,
                                                   String effectiveDate,
                                                   String expireDate,
                                                   String cleanText) {
        List<LawParentChunk> parents = new ArrayList<>();
        if (cleanText == null || cleanText.isBlank()) {
            return new ParentBuildOutcome(parents, 0, 0, 0);
        }
        String[] lines = cleanText.split("\n");

        // 4 级成文法标题栈：编 / 分编 / 章 / 节
        String currentPart = "";
        String currentSubPart = "";
        String currentChapter = "";
        String currentSection = "";

        // 前导区：第一条之前所有非章标题正文原样收集，统一命名为“题注与文首”，不删字、不猜标题名
        boolean enteredArticles = false;
        List<String> frontmatterLines = new ArrayList<>();
        int[] frontmatterSeqCounter = {0};
        Map<String, Integer> nonArticleLabelDup = new HashMap<>();

        // 正式法条状态
        String activeArticleNo = null;
        double activeSeq = 0.0;
        String activePart = "";
        String activeChapter = "";
        StringBuilder activeBody = new StringBuilder();
        double lastArticleSeq = 0.0;

        // 后置附件区（最后一条之后独立切分，绝不吞进最后一条）
        boolean inAppendix = false;
        String appendixLabel = "";
        String appendixChapter = "";
        List<String> appendixLines = new ArrayList<>();
        int[] appendixSeqCounter = {0};

        int formalCount = 0;
        int formalChars = 0;
        int skippedHeadingChars = 0;

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (TOC_ONLY_LINE.matcher(line).matches()) {
                skippedHeadingChars += line.length();
                continue;
            }

            // 1) 后置附件/附录/附表标题（进入正式条文后遇到独立附件标题，立即收尾最后一条正式法条）
            if (enteredArticles && isHeadingLine(APPENDIX_HEADING_PATTERN, line)) {
                if (activeArticleNo != null) {
                    String body = activeBody.toString().trim();
                    parents.add(buildParent(lawCode, lawName, version, activePart, activeChapter,
                            activeArticleNo, activeSeq, effectiveDate, expireDate, body));
                    formalCount++;
                    formalChars += countNonWhitespaceLinesChars(body);
                    activeArticleNo = null;
                    activeBody = new StringBuilder();
                } else if (inAppendix) {
                    flushAppendixSection(parents, lawCode, lawName, version, effectiveDate, expireDate,
                            appendixLabel, appendixChapter, appendixLines, lastArticleSeq, appendixSeqCounter, nonArticleLabelDup);
                }
                inAppendix = true;
                String normalizedAppendix = normalizeAppendixHeading(line);
                appendixLabel = extractAppendixLabel(normalizedAppendix);
                appendixChapter = normalizedAppendix.equals(appendixLabel) ? "" : normalizedAppendix;
                appendixLines.clear();
                skippedHeadingChars += line.length();
                continue;
            }

            if (inAppendix) {
                appendixLines.add(line);
                continue;
            }

            // 2) 4 级成文法结构标题栈（编 / 分编 / 章 / 节 / 独立附则）：上级变更自动清空下级
            if (isHeadingLine(PART_PATTERN, line)) {
                if (!enteredArticles) {
                    flushFrontmatter(parents, lawCode, lawName, version, effectiveDate, expireDate,
                            frontmatterLines, frontmatterSeqCounter, nonArticleLabelDup);
                }
                currentPart = normalizeHeadingTitle(line);
                currentSubPart = "";
                currentChapter = "";
                currentSection = "";
                skippedHeadingChars += line.length();
                continue;
            }
            if (isHeadingLine(SUB_PART_PATTERN, line)) {
                if (!enteredArticles) {
                    flushFrontmatter(parents, lawCode, lawName, version, effectiveDate, expireDate,
                            frontmatterLines, frontmatterSeqCounter, nonArticleLabelDup);
                }
                currentSubPart = normalizeHeadingTitle(line);
                currentChapter = "";
                currentSection = "";
                skippedHeadingChars += line.length();
                continue;
            }
            if (isHeadingLine(CHAPTER_PATTERN, line)) {
                if (!enteredArticles) {
                    flushFrontmatter(parents, lawCode, lawName, version, effectiveDate, expireDate,
                            frontmatterLines, frontmatterSeqCounter, nonArticleLabelDup);
                }
                currentChapter = normalizeHeadingTitle(line);
                currentSection = "";
                skippedHeadingChars += line.length();
                continue;
            }
            if (isHeadingLine(SECTION_PATTERN, line)) {
                if (!enteredArticles) {
                    flushFrontmatter(parents, lawCode, lawName, version, effectiveDate, expireDate,
                            frontmatterLines, frontmatterSeqCounter, nonArticleLabelDup);
                }
                currentSection = normalizeHeadingTitle(line);
                skippedHeadingChars += line.length();
                continue;
            }
            if (enteredArticles && SUPPLEMENTARY_CHAPTER_LINE.matcher(line).matches()) {
                // 独立无章号的“附则”按《立法技术规范》位于法典顶层（与“编”平级），需清空前序编/分编；带章号的“第X章 附则”已由 CHAPTER_PATTERN 处理
                currentPart = "";
                currentSubPart = "";
                currentChapter = "附则";
                currentSection = "";
                skippedHeadingChars += line.length();
                continue;
            }

            // 3) 正式条号状态机：要求条号单调递增且不命中纯语法引用续接词
            Matcher m = ARTICLE_PATTERN.matcher(line);
            if (m.matches()) {
                String mainCn = m.group(1);
                String subCn = m.group(2);
                String tail = m.group(3) == null ? "" : m.group(3).trim();
                double candidateSeq = parseChineseArticleSeq(mainCn, subCn);

                boolean refFalseSplit = REF_HINT.matcher(tail).find();
                boolean monotonicOk = (lastArticleSeq == 0.0 && candidateSeq > 0.0)
                        || (candidateSeq > lastArticleSeq);

                if (candidateSeq > 0.0 && monotonicOk && !refFalseSplit) {
                    if (!enteredArticles) {
                        flushFrontmatter(parents, lawCode, lawName, version, effectiveDate, expireDate,
                                frontmatterLines, frontmatterSeqCounter, nonArticleLabelDup);
                        enteredArticles = true;
                    } else if (activeArticleNo != null) {
                        String body = activeBody.toString().trim();
                        parents.add(buildParent(lawCode, lawName, version, activePart, activeChapter,
                                activeArticleNo, activeSeq, effectiveDate, expireDate, body));
                        formalCount++;
                        formalChars += countNonWhitespaceLinesChars(body);
                    }
                    activeArticleNo = "第" + mainCn + "条" + (subCn != null ? "之" + subCn : "");
                    activeSeq = candidateSeq;
                    activePart = formatJoinedTitle(currentPart, currentSubPart);
                    activeChapter = formatJoinedTitle(currentChapter, currentSection);
                    activeBody = new StringBuilder(line);
                    lastArticleSeq = candidateSeq;
                    continue;
                }
            }

            // 4) 普通正文行：已进入正式法条追加至当前法条，否则原样保留至“题注与文首”
            if (activeArticleNo != null) {
                activeBody.append('\n').append(line);
            } else {
                frontmatterLines.add(line);
            }
        }

        if (activeArticleNo != null) {
            String body = activeBody.toString().trim();
            parents.add(buildParent(lawCode, lawName, version, activePart, activeChapter,
                    activeArticleNo, activeSeq, effectiveDate, expireDate, body));
            formalCount++;
            formalChars += countNonWhitespaceLinesChars(body);
        } else if (inAppendix) {
            flushAppendixSection(parents, lawCode, lawName, version, effectiveDate, expireDate,
                    appendixLabel, appendixChapter, appendixLines, lastArticleSeq, appendixSeqCounter, nonArticleLabelDup);
        }

        return new ParentBuildOutcome(parents, formalCount, formalChars, skippedHeadingChars);
    }

    /**
     * 封存第一条之前的前置内容为统一“题注与文首”（seq=0.0, 0.01...），遵循通用 2000/200 父块上限，不删原文、不猜标题名。
     */
    private void flushFrontmatter(List<LawParentChunk> parents,
                                  String lawCode,
                                  String lawName,
                                  String version,
                                  String effectiveDate,
                                  String expireDate,
                                  List<String> lines,
                                  int[] seqCounter,
                                  Map<String, Integer> labelDup) {
        if (lines.isEmpty()) {
            return;
        }
        String text = String.join("\n", lines).trim();
        lines.clear();
        if (text.isEmpty()) {
            return;
        }
        for (String part : capParentSize(text)) {
            // 始终严格 < 1.0，即便极端 20 万字前导报告（≥100 块）也绝不与第一条（seq=1.0）撞主键
            int idx = seqCounter[0]++;
            double seq = idx == 0 ? 0.0 : (idx < 100 ? idx / 100.0 : 0.99 + (idx - 99) / 10000.0);
            String uniqueLabel = uniqueLabel(FRONTMATTER_LABEL, labelDup);
            parents.add(buildParent(lawCode, lawName, version, "", "", uniqueLabel, seq, effectiveDate, expireDate, part));
        }
    }

    /** 封存最后一条之后的单个附件/附录/附表父块，按通用 2000/200 上限拆分并顺延排序序号 */
    private void flushAppendixSection(List<LawParentChunk> parents,
                                      String lawCode,
                                      String lawName,
                                      String version,
                                      String effectiveDate,
                                      String expireDate,
                                      String baseLabel,
                                      String chapterTitle,
                                      List<String> lines,
                                      double lastArticleSeq,
                                      int[] appendixSeqCounter,
                                      Map<String, Integer> labelDup) {
        String text = String.join("\n", lines).trim();
        lines.clear();
        if (text.isEmpty()) {
            // 极少数仅标题无正文的引用型附件（如“附件一：详见另册”），保留说明防静默丢失
            if (chapterTitle == null || chapterTitle.isBlank()) {
                return;
            }
            text = chapterTitle;
        }
        double baseSeq = Math.floor(lastArticleSeq) + 1.0;
        for (String part : capParentSize(text)) {
            double seq = baseSeq + appendixSeqCounter[0];
            appendixSeqCounter[0]++;
            String uniqueLabel = uniqueLabel(baseLabel, labelDup);
            parents.add(buildParent(lawCode, lawName, version, "", chapterTitle, uniqueLabel, seq, effectiveDate, expireDate, part));
        }
    }

    /** 规范化附件标题（压缩“附 件 1”等拉宽空格为“附件1”） */
    private String normalizeAppendixHeading(String line) {
        String compactPrefix = line.trim()
                .replaceFirst("^附\\s+([件录表])", "附$1")
                .replaceFirst("^(附[件录表])\\s+([一二三四五六七八九十0-9]+)", "$1$2");
        return normalizeHeadingTitle(compactPrefix);
    }

    /** 从规范化附件标题中提取紧凑短标签（如由“附件1：行政处罚裁量标准表”提取“附件1”）作为 articleNo */
    private String extractAppendixLabel(String normalizedHeading) {
        int colonIdx = normalizedHeading.indexOf('：');
        if (colonIdx < 0) {
            colonIdx = normalizedHeading.indexOf(':');
        }
        String candidate = colonIdx > 0 ? normalizedHeading.substring(0, colonIdx).trim() : normalizedHeading;
        int spaceIdx = candidate.indexOf(' ');
        if (spaceIdx > 0 && spaceIdx <= 12) {
            candidate = candidate.substring(0, spaceIdx).trim();
        }
        if (candidate.length() > 30) {
            candidate = candidate.substring(0, 30);
        }
        return candidate.isEmpty() ? "附件" : candidate;
    }

    // ==================== 策略 2：公文/执法指引 2 级层级标题栈（对标 MarkdownHeaderTextSplitter） ====================

    /**
     * 公文/执法指引/裁量基准父块切分器：
     * 按 GB/T 9704 2 级标题栈（{@code 一、} 与 {@code （一）}）维护上位路径，跳过空壳纯容器父块并在无标题时自动退化为 2000/200 滑窗分段。
     */
    private ParentBuildOutcome splitGuidelineParents(String lawCode,
                                                     String lawName,
                                                     String version,
                                                     String effectiveDate,
                                                     String expireDate,
                                                     String cleanText) {
        List<LawParentChunk> parents = new ArrayList<>();
        if (cleanText == null || cleanText.isBlank()) {
            return new ParentBuildOutcome(parents, 0, 0, 0);
        }

        String[] lines = cleanText.split("\n");
        String currentH1 = "";
        String currentH2 = "";
        String pendingPureHeading = null;
        int pendingPureLevel = 0;

        List<String> bodyLines = new ArrayList<>();
        int[] seqCounter = {1};
        boolean sawHeading = false;
        int skippedHeadingChars = 0;

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (TOC_ONLY_LINE.matcher(line).matches()) {
                skippedHeadingChars += line.length();
                continue;
            }

            int headingLevel = detectGuidelineHeadingLevel(line);
            if (headingLevel > 0) {
                sawHeading = true;
                boolean pureHeading = isPureContainerHeading(line);

                if (!bodyLines.isEmpty()) {
                    emitGuidelineSection(parents, lawCode, lawName, version, effectiveDate, expireDate,
                            formatJoinedTitle(currentH1, currentH2), bodyLines, seqCounter);
                } else if (pendingPureHeading != null && headingLevel <= pendingPureLevel) {
                    // 同级或更高级紧邻出现且无正文（无句号短清单），保留前一条不丢字
                    bodyLines.add(pendingPureHeading);
                    emitGuidelineSection(parents, lawCode, lawName, version, effectiveDate, expireDate,
                            formatJoinedTitle(currentH1, currentH2), bodyLines, seqCounter);
                    skippedHeadingChars -= pendingPureHeading.length();
                }
                pendingPureHeading = null;
                pendingPureLevel = 0;

                String headingTitle = line.length() > 40 ? line.substring(0, 40) : line;
                if (headingLevel == 1) {
                    currentH1 = headingTitle;
                    currentH2 = "";
                } else {
                    currentH2 = headingTitle;
                }

                if (pureHeading) {
                    pendingPureHeading = line;
                    pendingPureLevel = headingLevel;
                    skippedHeadingChars += line.length();
                } else {
                    bodyLines.add(line);
                }
                continue;
            }

            pendingPureHeading = null;
            pendingPureLevel = 0;
            bodyLines.add(line);
        }

        if (!bodyLines.isEmpty()) {
            emitGuidelineSection(parents, lawCode, lawName, version, effectiveDate, expireDate,
                    formatJoinedTitle(currentH1, currentH2), bodyLines, seqCounter);
        } else if (pendingPureHeading != null) {
            bodyLines.add(pendingPureHeading);
            skippedHeadingChars -= pendingPureHeading.length();
            emitGuidelineSection(parents, lawCode, lawName, version, effectiveDate, expireDate,
                    formatJoinedTitle(currentH1, currentH2), bodyLines, seqCounter);
        }

        if (!sawHeading) {
            parents.clear();
            List<String> windows = capParentSize(cleanText.trim());
            for (int i = 0; i < windows.size(); i++) {
                String label = "第" + (i + 1) + "段";
                parents.add(buildParent(lawCode, lawName, version, "", "公文正文", label, i + 1, effectiveDate, expireDate, windows.get(i)));
            }
            return new ParentBuildOutcome(parents, 0, 0, Math.max(0, skippedHeadingChars));
        }

        return new ParentBuildOutcome(parents, 0, 0, Math.max(0, skippedHeadingChars));
    }

    /** 输出单个公文逻辑节父块（超 2000 字自动按通用上限拆分，并挂接当前上位章节路径） */
    private void emitGuidelineSection(List<LawParentChunk> parents,
                                      String lawCode,
                                      String lawName,
                                      String version,
                                      String effectiveDate,
                                      String expireDate,
                                      String chapterPath,
                                      List<String> bodyLines,
                                      int[] seqCounter) {
        String body = String.join("\n", bodyLines).trim();
        bodyLines.clear();
        if (body.isEmpty()) {
            return;
        }
        String safeChapter = chapterPath.isEmpty() ? "导语与说明" : chapterPath;
        for (String part : capParentSize(body)) {
            int seq = seqCounter[0]++;
            String secNo = "第" + seq + "节";
            parents.add(buildParent(lawCode, lawName, version, "", safeChapter, secNo, seq, effectiveDate, expireDate, part));
        }
    }

    /** 识别公文标题层级（1=一级“一、”，2=二级“（一）”，0=普通正文行） */
    private int detectGuidelineHeadingLevel(String line) {
        if (GUIDELINE_H1_PATTERN.matcher(line).matches()) {
            return 1;
        }
        if (GUIDELINE_H2_PATTERN.matcher(line).matches()) {
            return 2;
        }
        return 0;
    }

    /** 判断某公文标题行是否为不含正文的纯容器短标题（长度 ≤45 且无句末标点或句内句号） */
    private boolean isPureContainerHeading(String line) {
        if (line.length() > 45) {
            return false;
        }
        char last = line.charAt(line.length() - 1);
        if (last == '。' || last == '；' || last == '？' || last == '！' || last == '.' || last == ';' || last == '?' || last == '!') {
            return false;
        }
        return !line.contains("。");
    }

    // ==================== 策略 3：裁判文书/案例阶段感知主锚点 + 统一 2000/200 上限 ====================

    /**
     * 裁判文书与指导案例父块切分器：
     * 仅按“经审理查明 / 本院认为 / 判决如下 / 【裁判要点】”等主结构锚点分段，
     * 避免被文书正文引用的法条或高频“被告人辩称”误切，每节受 2000/200 上限保护防撑爆上下文。
     */
    private ParentBuildOutcome splitCaseParents(String lawCode,
                                                String lawName,
                                                String version,
                                                String effectiveDate,
                                                String expireDate,
                                                String cleanText) {
        List<LawParentChunk> parents = new ArrayList<>();
        if (cleanText == null || cleanText.isBlank()) {
            return new ParentBuildOutcome(parents, 0, 0, 0);
        }

        String[] lines = cleanText.split("\n");
        List<String> labels = new ArrayList<>();
        List<String> bodies = new ArrayList<>();
        String activeLabel = "文书首部与当事人";
        StringBuilder buf = new StringBuilder();
        boolean sawAnchor = false;

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher m = CASE_MAJOR_ANCHOR_PATTERN.matcher(line);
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
            List<String> windows = capParentSize(cleanText.trim());
            for (int i = 0; i < windows.size(); i++) {
                String label = "案例第" + (i + 1) + "段";
                parents.add(buildParent(lawCode, lawName, version, "", "案情与裁判", label, i + 1, effectiveDate, expireDate, windows.get(i)));
            }
            return new ParentBuildOutcome(parents, 0, 0, 0);
        }

        int seq = 1;
        Map<String, Integer> labelDupCounter = new HashMap<>();
        for (int i = 0; i < bodies.size(); i++) {
            String baseLabel = labels.get(i);
            String body = bodies.get(i);
            for (String part : capParentSize(body)) {
                String uniqueLabel = uniqueLabel(baseLabel, labelDupCounter);
                parents.add(buildParent(lawCode, lawName, version, "", "", uniqueLabel, seq, effectiveDate, expireDate, part));
                seq++;
            }
        }
        return new ParentBuildOutcome(parents, 0, 0, 0);
    }

    /**
     * 非正式法条父块统一上限控制：复用核心递归字符切分算法（2000 字目标窗 / 200 字自然重叠）。
     */
    private List<String> capParentSize(String text) {
        return recursiveCharacterSplit(text, PARENT_CHUNK_SIZE, PARENT_CHUNK_OVERLAP);
    }

    /** 为因超长拆分而重名的非正式法条标签自动追加序号后缀（如“题注与文首(2)”、“经审理查明(2)”） */
    private String uniqueLabel(String baseLabel, Map<String, Integer> counter) {
        int dup = counter.merge(baseLabel, 1, Integer::sum);
        return dup == 1 ? baseLabel : (baseLabel + "(" + dup + ")");
    }

    // ==================== 通用中文递归字符分块与贪心合并算法（父块 2000/200 与子块 450/80 共用底座） ====================

    /**
     * 业内通用递归字符分块与贪心合并算法（对标 LangChain RecursiveCharacterTextSplitter / RAGFlow Chunk Packing）：
     * 1) 优先按自然段（\n）切分；单段超限时依次按中英双语标点与空格（{@link #SENTENCE_SEPARATORS}）递归细拆，极端无分隔长串再按字符硬切；
     * 2) 顺序贪心合并连续短段/短句至目标窗口（chunkSize），窗口满后按 chunkOverlap 保留自然边界重叠上下文；
     * 3) 首/尾对称极短残余保护：开头或末尾极短片段（&lt; chunkOverlap）在不超过 chunkSize + chunkOverlap 时自动合并（尾段先剥离 overlap 防重复），杜绝孤立碎片。
     */
    public static List<String> recursiveCharacterSplit(String text, int chunkSize, int chunkOverlap) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        int safeChunkSize = Math.max(1, chunkSize);
        int safeOverlap = Math.clamp(chunkOverlap, 0, Math.max(0, safeChunkSize / 2));
        String trimmed = text.trim();
        if (trimmed.length() <= safeChunkSize) {
            return List.of(trimmed);
        }

        List<TextPiece> atomicPieces = new ArrayList<>();
        for (String rawPara : trimmed.split("\n+")) {
            String para = rawPara.trim();
            if (para.isEmpty()) {
                continue;
            }
            if (para.length() <= safeChunkSize) {
                atomicPieces.add(new TextPiece(para, "\n"));
            } else {
                List<TextPiece> subPieces = splitLongParagraphRecursively(para, safeChunkSize, 0);
                for (int i = 0; i < subPieces.size(); i++) {
                    TextPiece sp = subPieces.get(i);
                    // 段末最后一个原子片段改用 "\n" 衔接下一自然段；段内保留原分隔连接符（如中文标点 ""、空格 " "）
                    String joinAfter = (i == subPieces.size() - 1) ? "\n" : sp.joinAfter();
                    atomicPieces.add(new TextPiece(sp.text(), joinAfter));
                }
            }
        }
        if (atomicPieces.isEmpty()) {
            return List.of();
        }

        List<String> chunks = new ArrayList<>();
        Deque<TextPiece> window = new ArrayDeque<>();
        int carriedOverlapPieces = 0;
        String lastEmittedJoinAfter = "\n";

        for (TextPiece piece : atomicPieces) {
            if (!window.isEmpty()) {
                String currentText = renderWindow(window);
                String joiner = window.getLast().joinAfter();
                int candidateLen = currentText.length() + joiner.length() + piece.text().length();
                // 首块对称保护：如“9字短标题 + 448字单段”，若合并后在 chunkSize + chunkOverlap 内直接吸纳，避免吐出孤立短首块
                boolean tinyLeadingFits = chunks.isEmpty()
                        && currentText.length() < safeOverlap
                        && candidateLen <= safeChunkSize + safeOverlap;
                if (candidateLen > safeChunkSize && !tinyLeadingFits) {
                    chunks.add(currentText);
                    lastEmittedJoinAfter = joiner;
                    while (!window.isEmpty()) {
                        String overlapCandidate = renderWindow(window);
                        String tailJoiner = window.getLast().joinAfter();
                        boolean exceedsOverlap = overlapCandidate.length() > safeOverlap;
                        boolean blocksNextPiece = overlapCandidate.length() + tailJoiner.length() + piece.text().length() > safeChunkSize;
                        if (exceedsOverlap || blocksNextPiece) {
                            window.removeFirst();
                        } else {
                            break;
                        }
                    }
                    carriedOverlapPieces = window.size();
                }
            }
            window.addLast(piece);
        }

        if (!window.isEmpty()) {
            if (!chunks.isEmpty() && window.size() <= carriedOverlapPieces) {
                return chunks;
            }
            Deque<TextPiece> newTailWindow = new ArrayDeque<>();
            int skip = carriedOverlapPieces;
            for (TextPiece tp : window) {
                if (skip > 0) {
                    skip--;
                } else {
                    newTailWindow.addLast(tp);
                }
            }
            String newTailText = renderWindow(newTailWindow);
            if (!chunks.isEmpty()
                    && newTailText.length() < safeOverlap
                    && chunks.getLast().length() + lastEmittedJoinAfter.length() + newTailText.length() <= safeChunkSize + safeOverlap) {
                chunks.set(chunks.size() - 1, chunks.getLast() + lastEmittedJoinAfter + newTailText);
            } else {
                chunks.add(renderWindow(window));
            }
        }
        return chunks;
    }

    /** 递归按 {@link #SENTENCE_SEPARATORS} 优先级逐层细拆超长单段，全部标点耗尽仍超限时按字符硬切 */
    private static List<TextPiece> splitLongParagraphRecursively(String text, int chunkSize, int sepIndex) {
        if (text.length() <= chunkSize) {
            return List.of(new TextPiece(text, ""));
        }
        if (sepIndex >= SENTENCE_SEPARATORS.length) {
            List<TextPiece> hard = new ArrayList<>();
            for (int start = 0; start < text.length(); start += chunkSize) {
                hard.add(new TextPiece(text.substring(start, Math.min(text.length(), start + chunkSize)), ""));
            }
            return hard;
        }
        String sep = SENTENCE_SEPARATORS[sepIndex];
        List<TextPiece> splitParts = splitKeepingDelimiter(text, sep);
        if (splitParts.size() <= 1) {
            return splitLongParagraphRecursively(text, chunkSize, sepIndex + 1);
        }
        List<TextPiece> result = new ArrayList<>();
        for (TextPiece part : splitParts) {
            if (part.text().length() <= chunkSize) {
                result.add(part);
            } else {
                List<TextPiece> nested = splitLongParagraphRecursively(part.text(), chunkSize, sepIndex + 1);
                for (int i = 0; i < nested.size(); i++) {
                    TextPiece np = nested.get(i);
                    String joinAfter = (i == nested.size() - 1) ? part.joinAfter() : np.joinAfter();
                    result.add(new TextPiece(np.text(), joinAfter));
                }
            }
        }
        return result;
    }

    /**
     * 按分隔符拆分为原子片段：非空白分隔符（如“。”“、”）贴附在片段末尾且 joinAfter=""；
     * 含尾随空白的分隔符（如" "". "）将空格存入 joinAfter=" "，既避免 .trim() 吞掉英文/日期空格，又避免块尾多出尾空格。
     */
    private static List<TextPiece> splitKeepingDelimiter(String text, String delimiter) {
        List<TextPiece> parts = new ArrayList<>();
        boolean trailingSpace = delimiter.endsWith(" ");
        String joiner = trailingSpace ? " " : "";
        int start = 0;
        int idx;
        while ((idx = text.indexOf(delimiter, start)) >= 0) {
            String piece = text.substring(start, idx + delimiter.length()).trim();
            if (!piece.isEmpty()) {
                parts.add(new TextPiece(piece, joiner));
            }
            start = idx + delimiter.length();
        }
        if (start < text.length()) {
            String tail = text.substring(start).trim();
            if (!tail.isEmpty()) {
                parts.add(new TextPiece(tail, ""));
            }
        }
        return parts;
    }

    /** 按各原子片段携带的 {@code joinAfter} 还原拼接滑动窗口文本（末片段不追加尾连接符） */
    private static String renderWindow(Deque<TextPiece> window) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        int lastIdx = window.size() - 1;
        for (TextPiece piece : window) {
            sb.append(piece.text());
            if (i < lastIdx) {
                sb.append(piece.joinAfter());
            }
            i++;
        }
        return sb.toString();
    }

    /** 递归切分产出的原子文本片段（携带紧随其后的语义连接符如换行、空格或空串） */
    private record TextPiece(String text, String joinAfter) {
    }

    // ==================== 统一 450/80 子块拆解（正式法条结构化贪心攒批，零碎片特例） ====================

    /** 正式法条单“款”的结构化解析单元（普通款仅有 {@code leadIn}，列举款同时包含冒号导语与 {@code enumItems}） */
    private record StatuteClause(int clauseNo, String leadIn, List<String> enumItems) {
        boolean isEnumerated() {
            return !enumItems.isEmpty();
        }
    }

    /**
     * 将单条父块按统一 450/80 尺度拆解为带完整上下文前缀（《法名》编/章/节 条号 [第X款：]）的检索子块：
     * <ul>
     *   <li>非正式法条父块（题注与文首、附件、公文、案例）：直接走 450/80 递归字符贪心合并；</li>
     *   <li>≤450 字的正式法条：强制保持 1 父 = 1 子，防止拆散条件与结果；</li>
     *   <li>&gt;450 字的多款/多列举长法条：先解析款项结构，普通款按 450 字贪心合并、列举款按 450 字攒批并每批注入冒号引导句。</li>
     * </ul>
     *
     * @param parent 待拆分的父块
     * @return 顺序编号的检索子块列表（初始状态为 DRAFT）
     */
    public List<LawChildChunk> splitParentToChildren(LawParentChunk parent) {
        List<LawChildChunk> children = new ArrayList<>();
        String headerPrefix = buildHeaderPrefix(parent);
        String fullText = parent.getFullText() == null ? "" : parent.getFullText().trim();
        String bodyWithoutArticleNo = stripLeadingArticleNo(fullText, parent.getArticleNo());

        List<String> paragraphs = new ArrayList<>();
        for (String rp : bodyWithoutArticleNo.split("\n")) {
            String p = rp.trim();
            if (!p.isEmpty()) {
                paragraphs.add(p);
            }
        }
        if (paragraphs.isEmpty()) {
            return children;
        }

        // 1) 所有非正式法条父块（题注与文首、附件、公文、案例、表格记录）：统一走 450/80 递归字符贪心合并
        if (!isStatuteArticleParent(parent)) {
            int childSeq = 1;
            for (String chunk : recursiveCharacterSplit(bodyWithoutArticleNo, CHILD_CHUNK_SIZE, CHILD_CHUNK_OVERLAP)) {
                children.add(buildChild(parent, childSeq++, headerPrefix + chunk));
            }
            return children;
        }

        // 2) 正式法条唯一长度准则：≤450 字一律保持 1 父 = 1 子（条件、结果、前款、短列举 100% 不分离）
        if (bodyWithoutArticleNo.length() <= CHILD_CHUNK_SIZE) {
            children.add(buildChild(parent, 1, headerPrefix + bodyWithoutArticleNo));
            return children;
        }
        if (paragraphs.size() == 1) {
            int childSeq = 1;
            for (String sub : recursiveCharacterSplit(bodyWithoutArticleNo, CHILD_CHUNK_SIZE, CHILD_CHUNK_OVERLAP)) {
                children.add(buildChild(parent, childSeq++, headerPrefix + sub));
            }
            return children;
        }

        // 3) >450 字长法条：先解析为结构化款列表（普通款 / 列举款），仅存在 ≥2 个不同款号才按《立法技术规范》标“第X款：”
        List<StatuteClause> clauses = parseStatuteClauses(paragraphs);
        boolean showClauseLabel = clauses.stream().mapToInt(StatuteClause::clauseNo).distinct().count() >= 2;
        int childSeq = 1;
        StringBuilder pendingPlainClauses = new StringBuilder();

        for (StatuteClause clause : clauses) {
            if (clause.isEnumerated()) {
                childSeq = flushPendingPlainClauses(children, parent, headerPrefix, pendingPlainClauses, childSeq);
                childSeq = emitEnumeratedClause(children, parent, headerPrefix, clause, showClauseLabel, childSeq);
                continue;
            }

            String p = clause.leadIn();
            String label = showClauseLabel ? buildClauseLabel(clause.clauseNo(), p) : "";
            String labeledClause = label + p;

            if (labeledClause.length() > CHILD_CHUNK_SIZE + CHILD_CHUNK_OVERLAP) {
                childSeq = flushPendingPlainClauses(children, parent, headerPrefix, pendingPlainClauses, childSeq);
                for (String sub : recursiveCharacterSplit(p, CHILD_CHUNK_SIZE, CHILD_CHUNK_OVERLAP)) {
                    children.add(buildChild(parent, childSeq++, headerPrefix + label + sub));
                }
                continue;
            }

            // 相邻普通款按 450 字贪心合并（极短 <80 字的“前款从重处罚”自动随前款共生，绝不跨列举款错并）
            if (pendingPlainClauses.isEmpty()) {
                pendingPlainClauses.append(labeledClause);
            } else {
                int mergedLen = pendingPlainClauses.length() + 1 + labeledClause.length();
                boolean fitsTarget = mergedLen <= CHILD_CHUNK_SIZE;
                boolean shortFollowUpFits = p.length() < CHILD_CHUNK_OVERLAP && mergedLen <= CHILD_CHUNK_SIZE + CHILD_CHUNK_OVERLAP;
                if (fitsTarget || shortFollowUpFits) {
                    pendingPlainClauses.append('\n').append(labeledClause);
                } else {
                    childSeq = flushPendingPlainClauses(children, parent, headerPrefix, pendingPlainClauses, childSeq);
                    pendingPlainClauses.append(labeledClause);
                }
            }
        }

        flushPendingPlainClauses(children, parent, headerPrefix, pendingPlainClauses, childSeq);
        return children;
    }

    /**
     * 将长正式法条的各自然段解析为结构化“款”序列：
     * 识别“冒号结尾引导句 + 后续（一）（二）/1.2.列举项”绑定为列举款，其余归为普通款，同时兼容无引导句的孤立列举项。
     */
    private List<StatuteClause> parseStatuteClauses(List<String> paragraphs) {
        List<StatuteClause> clauses = new ArrayList<>();
        int clauseNo = 0;
        int i = 0;
        while (i < paragraphs.size()) {
            String p = paragraphs.get(i);
            boolean isEnum = ENUM_ITEM_PATTERN.matcher(p).find();
            if (isEnum) {
                List<String> orphanItems = new ArrayList<>();
                while (i < paragraphs.size() && ENUM_ITEM_PATTERN.matcher(paragraphs.get(i)).find()) {
                    orphanItems.add(paragraphs.get(i));
                    i++;
                }
                int targetClause = Math.max(1, clauseNo);
                clauses.add(new StatuteClause(targetClause, "", orphanItems));
                continue;
            }

            clauseNo++;
            boolean nextIsEnum = (i + 1 < paragraphs.size()) && ENUM_ITEM_PATTERN.matcher(paragraphs.get(i + 1)).find();
            if ((p.endsWith("：") || p.endsWith(":")) && nextIsEnum) {
                List<String> items = new ArrayList<>();
                int j = i + 1;
                while (j < paragraphs.size() && ENUM_ITEM_PATTERN.matcher(paragraphs.get(j)).find()) {
                    items.add(paragraphs.get(j));
                    j++;
                }
                clauses.add(new StatuteClause(clauseNo, p, items));
                i = j;
            } else {
                clauses.add(new StatuteClause(clauseNo, p, List.of()));
                i++;
            }
        }
        return clauses;
    }

    /**
     * 列举款贪心攒批：同导语下的连续短项按 450 字攒批（每批仅拼 1 次导语），末尾极短项（<80 字）自动回并；
     * 若单一项本身较长（如 250~300 字）放不下第二项时自然退化为 1 项 1 块，彻底消除 70 字碎片与前缀淹没。
     */
    private int emitEnumeratedClause(List<LawChildChunk> children,
                                     LawParentChunk parent,
                                     String headerPrefix,
                                     StatuteClause clause,
                                     boolean showClauseLabel,
                                     int childSeq) {
        String leadIn = clause.leadIn();
        String labelSample = showClauseLabel ? buildClauseLabel(clause.clauseNo(), leadIn) : "";
        int fixedOverhead = labelSample.length() + (leadIn.isEmpty() ? 0 : leadIn.length() + 1);
        int itemBudget = Math.max(150, CHILD_CHUNK_SIZE - fixedOverhead);

        List<String> packedItemBatches = new ArrayList<>();
        StringBuilder batch = new StringBuilder();

        for (String item : clause.enumItems()) {
            if (item.length() > itemBudget + CHILD_CHUNK_OVERLAP) {
                if (!batch.isEmpty()) {
                    packedItemBatches.add(batch.toString());
                    batch.setLength(0);
                }
                packedItemBatches.addAll(recursiveCharacterSplit(item, itemBudget, CHILD_CHUNK_OVERLAP));
                continue;
            }
            if (batch.isEmpty()) {
                batch.append(item);
            } else if (batch.length() + 1 + item.length() <= itemBudget) {
                batch.append('\n').append(item);
            } else {
                packedItemBatches.add(batch.toString());
                batch.setLength(0);
                batch.append(item);
            }
        }
        if (!batch.isEmpty()) {
            String tail = batch.toString();
            if (!packedItemBatches.isEmpty()
                    && tail.length() < CHILD_CHUNK_OVERLAP
                    && packedItemBatches.getLast().length() + 1 + tail.length() <= itemBudget + CHILD_CHUNK_OVERLAP) {
                packedItemBatches.set(packedItemBatches.size() - 1, packedItemBatches.getLast() + "\n" + tail);
            } else {
                packedItemBatches.add(tail);
            }
        }

        for (String itemGroup : packedItemBatches) {
            String content = leadIn.isEmpty() ? itemGroup : (leadIn + "\n" + itemGroup);
            String label = showClauseLabel ? buildClauseLabel(clause.clauseNo(), content) : "";
            children.add(buildChild(parent, childSeq++, headerPrefix + label + content));
        }
        return childSeq;
    }

    /** 将缓冲区内已攒批的连续普通款冲刷输出为一个子块并清空缓冲 */
    private int flushPendingPlainClauses(List<LawChildChunk> children,
                                         LawParentChunk parent,
                                         String headerPrefix,
                                         StringBuilder buffer,
                                         int childSeq) {
        if (!buffer.isEmpty()) {
            children.add(buildChild(parent, childSeq++, headerPrefix + buffer));
            buffer.setLength(0);
        }
        return childSeq;
    }

    // ==================== 父子块构建、审计与中文条号工具 ====================

    /** 构造标准 {@link LawParentChunk}：生成唯一 {@code {lawCode}_{version}_ART{seq}} 主键并计算正文 MD5 哈希 */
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
                ? String.valueOf((long) articleSeq)
                : BigDecimal.valueOf(articleSeq).stripTrailingZeros().toPlainString().replace('.', '_');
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

    /** 判断父块是否属于正式法条（序号 &gt; 0 且 articleNo 匹配“第X条(之Y)”），用于区分正式条文与题注/附件/公文 */
    private boolean isStatuteArticleParent(LawParentChunk parent) {
        if (parent == null || parent.getArticleSeq() <= 0.0 || parent.getArticleNo() == null) {
            return false;
        }
        return ARTICLE_PATTERN.matcher(parent.getArticleNo().trim()).matches();
    }

    /** 剥离父条文正文开头重复的条号前缀（因 {@link #buildHeaderPrefix} 已在子块头部统一注入条号，防双写） */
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

    /** 为多款长条文生成“第X款：”显式款号标签（若原文已自带“第X款”字样则不再重复拼接） */
    private String buildClauseLabel(int clauseNo, String content) {
        if (content != null && EXPLICIT_CLAUSE_PREFIX.matcher(content).find()) {
            return "";
        }
        return "第" + clauseNo + "款：";
    }

    /**
     * 拼装注入到每个检索子块头部的完整上位语义路径前缀（如 {@code 《治安管理处罚法》第三章 违反治安管理的行为和处罚 第七十二条 }），
     * 自动避免编/章/条号同名时的重复拼接。
     */
    private String buildHeaderPrefix(LawParentChunk parent) {
        StringBuilder sb = new StringBuilder();
        sb.append('《').append(parent.getLawName()).append('》');
        String part = parent.getPartTitle() == null ? "" : parent.getPartTitle().trim();
        String ch = parent.getChapterTitle() == null ? "" : parent.getChapterTitle().trim();
        String art = parent.getArticleNo() == null ? "" : parent.getArticleNo().trim();
        if (!part.isEmpty() && !part.equals(ch) && !part.equals(art)) {
            sb.append(part).append(' ');
        }
        boolean chapterAppended = false;
        if (!ch.isEmpty() && !ch.equals(art)) {
            sb.append(ch).append(' ');
            chapterAppended = true;
        }
        // 若 chapterTitle 已以 articleNo 开头（如 "附件1：行政处罚裁量标准表" 覆盖了 "附件1"），不重复拼接
        if (!art.isEmpty() && !(chapterAppended && ch.startsWith(art))) {
            sb.append(art).append(' ');
        }
        return sb.toString();
    }

    /** 构造继承父块版本与时效元数据的单个子块（ID 格式 {@code {parentId}_C{seq}}，初始态为 DRAFT） */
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

    /**
     * 连续整数条号漏条审计：在最小到最大整数条号区间内扫描空缺，输出如 {@code ["第71条"]} 的疑似漏切清单。
     */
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

    /** 仅对正式“第X条”做连续性跳号审计，天然排除题注与文首及后置附件 */
    private List<String> auditMissingArticles(List<LawParentChunk> parents) {
        return auditMissingArticleSeqs(parents.stream()
                .filter(this::isStatuteArticleParent)
                .map(LawParentChunk::getArticleSeq)
                .toList());
    }

    /** 判定单行是否属于独立结构标题行（正则匹配、长度 ≤55 且不以句末标点结尾，防把正文中提及章名的句子误判为标题） */
    private boolean isHeadingLine(Pattern pattern, String line) {
        if (line == null || line.isEmpty() || line.length() > 55 || !pattern.matcher(line).matches()) {
            return false;
        }
        char last = line.charAt(line.length() - 1);
        return last != '。' && last != '；' && last != '：' && last != '？' && last != '！'
                && last != ';' && last != ':' && last != '.';
    }

    /** 规范化标题文字：消除公文排版的汉字间拉宽空格（如“第一章 总  纲” → “第一章 总纲”），保留序号与标题名间的单空格 */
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
            return trimmed.replaceAll("(?<=[\\u4e00-\\u9fa5])\\s+(?=[\\u4e00-\\u9fa5])", "");
        }
        String prefix = trimmed.substring(0, splitIdx).replaceAll("(?<=[\\u4e00-\\u9fa5])\\s+(?=[\\u4e00-\\u9fa5])", "");
        String title = trimmed.substring(splitIdx).trim().replaceAll("(?<=[\\u4e00-\\u9fa5])\\s+(?=[\\u4e00-\\u9fa5])", "");
        return title.isEmpty() ? prefix : (prefix + " " + title);
    }

    /** 用 {@code " / "} 拼接上下两级标题路径（如“第三章 违法行为和处罚 / 第一节 调查”），并做 250 字符安全截断 */
    private String formatJoinedTitle(String upper, String lower) {
        String u = upper == null ? "" : upper.trim();
        String l = lower == null ? "" : lower.trim();
        String combined;
        if (!u.isEmpty() && !l.isEmpty()) {
            combined = u + " / " + l;
        } else {
            combined = !u.isEmpty() ? u : l;
        }
        return combined.length() > 250 ? combined.substring(0, 250) : combined;
    }

    /** 统计文本按行 trim 后的总有效字符数，用于正文覆盖率与字符损耗率计算 */
    private int countNonWhitespaceLinesChars(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        int total = 0;
        for (String line : text.split("\n")) {
            total += line.trim().length();
        }
        return total;
    }

    /**
     * 计算切片字符损耗率（百分比，保留 2 位小数）：
     * 扣除已吸收为父块元数据字段的纯结构标题字数后，对比父块汇总正文覆盖率，用于校验切片零失真。
     */
    private double computeCharLossRate(String cleanText, List<LawParentChunk> parents, int skippedHeadingChars) {
        if (cleanText == null || cleanText.isBlank()) {
            return 0.0;
        }
        int expectedBodyChars = Math.max(0, countNonWhitespaceLinesChars(cleanText) - Math.max(0, skippedHeadingChars));
        if (expectedBodyChars == 0) {
            return 0.0;
        }
        int coveredChars = 0;
        for (LawParentChunk p : parents) {
            coveredChars += countNonWhitespaceLinesChars(p.getFullText());
        }
        double loss = Math.max(0.0, (double) (expectedBodyChars - coveredChars) / expectedBodyChars) * 100.0;
        return BigDecimal.valueOf(loss).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    /**
     * 从完整条号标签（如“第一百三十三条之一”“第71条”）解析数值排序序号；非正式条号返回 {@code -1.0}。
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
     * 将中文或阿拉伯数字主条号与“之X”附条号转换为严格单调递增的浮点序号（如 133 + 一 → 133.1；十及以上映射至 0.901+ 防碰撞）。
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
            return -1.0;
        }
        // 之一~之九保持 0.1~0.9 兼容已有序数；之十及以上映射至 0.901+，避免“之十(0.10)”与“之一(0.1)”碰撞且严格单调
        double frac = subVal < 10 ? subVal / 10.0 : 0.9 + (subVal - 9) / 1000.0;
        return mainVal + frac;
    }

    /**
     * 将中文数字（支持零~九千九百九十九，如“一百零五”“十”“两百”）或纯阿拉伯数字字符串解析为正整数，非法字符返回 {@code -1}。
     */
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

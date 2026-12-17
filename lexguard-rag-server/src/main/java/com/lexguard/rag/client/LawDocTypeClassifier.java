package com.lexguard.rag.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.prompt.PromptTemplateProvider;
import com.lexguard.rag.config.LexGuardLlmProperties;
import com.lexguard.rag.service.LawParentChildSplitter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 法律知识库文档类型智能路由器（AUTO 模式）：
 * - 策略：全文轻量结构统计指纹（0ms Java 全局扫描）+ 首/中/尾行边界对齐分层采样（约 800 + 900 + 600 字）-> Spring AI ChatClient (qwen-flash 关思考) 判定策略 ID；
 * - 零幻觉原则：AI 只输出四选一路由标签（STATUTE / INTERPRETATION / GUIDELINE / CASE）与简短理由，绝不触碰或改写原文正文；
 * - 高可用兜底：无 API Key、模板缺失或 4.5s 超时/异常时，自动基于全文结构统计指纹做确定性规则降级，绝不阻塞上传流程。
 */
@Slf4j
@Component
public class LawDocTypeClassifier {

    /** 上传参数指定自动路由模式 */
    public static final String MODE_AUTO = "AUTO";
    /** 分类来源：用户上传时人工显式指定 docType */
    public static final String SOURCE_MANUAL = "MANUAL";
    /** 分类来源：由轻量 LLM 结合结构指纹与首中尾采样自动判定 */
    public static final String SOURCE_AI_AUTO = "AI_AUTO";
    /** 分类来源：AI 不可用、超时或输出非法时降级由确定性结构指纹规则判定 */
    public static final String SOURCE_RULE_FALLBACK = "RULE_FALLBACK";

    /** Nacos 托管的文档分类路由 Prompt 模板键 */
    private static final String PROMPT_KEY = "RAG_DOC_TYPE_CLASSIFY";
    /** AI 分类单次调用硬超时阈值（4.5 秒） */
    private static final long CLASSIFY_TIMEOUT_MS = 4500L;

    /** 短文档直出上限（≤ 2500 字直接全文送检，不触发首中尾截断采样） */
    static final int FULL_TEXT_LIMIT = 2500;
    /** 长文档首段目标采样字数 */
    static final int HEAD_CHARS = 800;
    /** 长文档中段目标采样字数（定位全文约 42% 处绕开序言与目录） */
    static final int MIDDLE_CHARS = 900;
    /** 长文档尾段目标采样字数（捕捉附则、施行日期或文书落款） */
    static final int TAIL_CHARS = 600;

    /** 允许模型输出的四选一合法切片策略枚举白名单 */
    private static final Set<String> VALID_TYPES = Set.of(
            LawParentChildSplitter.TYPE_STATUTE,
            LawParentChildSplitter.TYPE_INTERPRETATION,
            LawParentChildSplitter.TYPE_GUIDELINE,
            LawParentChildSplitter.TYPE_CASE
    );

    /** 行首正式法条正则（如“第一条”“第一百二十条之一”） */
    private static final Pattern FORMAL_ARTICLE_LINE = Pattern.compile(
            "^第([一二三四五六七八九十百千零〇0-9]+)条(?:之([一二三四五六七八九十0-9]+))?(\\s+.*|\\s*)$"
    );
    /** 法条引用后缀排除正则：避免把行首出现的“第X条的规定/所列”误统计为正式法条定义 */
    private static final Pattern REF_HINT = Pattern.compile(
            "^(的规定|之规定|所列|、|，|；|和|及|或者|至|以及)"
    );
    /** 编/章/节层级标题正则 */
    private static final Pattern HIERARCHY_LINE = Pattern.compile(
            "^第[一二三四五六七八九十百零〇0-9]+[编章节](\\s+.*|\\s*)$"
    );
    /** 公文/执法指引层级标题正则（一、 / （一） / 1.） */
    private static final Pattern GUIDELINE_HEADING_LINE = Pattern.compile(
            "^([一二三四五六七八九十]+、|（[一二三四五六七八九十]+）|\\([一二三四五六七八九十]+\\)|\\d+\\.(?!\\d))"
    );
    /** 裁判文书与指导案例结构锚点正则（如【裁判要点】、经审理查明、本院认为、判决如下等） */
    private static final Pattern CASE_ANCHOR_LINE = Pattern.compile(
            "^(【(关键词|裁判要点|相关法条|基本案情|裁判结果|裁判理由|典型意义|案件经过|争议焦点)】|"
                    + "(公诉机关|原告|被告人|上诉人|被上诉人|申请人|被申请人|第三人|当事人信息|审理经过|"
                    + "经审理查明|本院查明|经审查查明|经依法审查查明|基本案情|案件事实|争议焦点|"
                    + "本院认为|裁判理由|裁判要旨|判决如下|裁定如下|决定如下|处理结果|审判长|审判员|书记员)[：:，,\\s]?)"
    );
    /** 裁判文书标题或尾部救济告知特征正则 */
    private static final Pattern CASE_TITLE_OR_END_PATTERN = Pattern.compile(
            "(刑事判决书|民事判决书|行政判决书|刑事裁定书|行政处罚决定书|指导案例|典型案例|如不服本判决)"
    );
    /** 成文法附则与施行条款特征正则 */
    private static final Pattern STATUTE_END_PATTERN = Pattern.compile(
            "(附\\s*则|本法自|本条例自|本规定自|本办法自|自\\s*\\d{4}\\s*年.+起施行)"
    );
    /** 两高司法解释/批复/答复标题特征正则 */
    private static final Pattern INTERPRETATION_TITLE_PATTERN = Pattern.compile(
            "(司法解释|最高人民法院|最高人民检察院|关于.+解释|关于.+批复|关于.+答复)"
    );
    /** 执法指引/裁量基准/红头通知标题特征正则 */
    private static final Pattern GUIDELINE_TITLE_PATTERN = Pattern.compile(
            "(指引|裁量基准|通知|意见|纪要|方案|办法|通告|工作规范)"
    );

    private final ChatClient chatClient;
    private final PromptTemplateProvider promptProvider;
    private final LexGuardLlmProperties props;
    private final ObjectMapper objectMapper;

    public LawDocTypeClassifier(ChatClient.Builder chatClientBuilder,
                                PromptTemplateProvider promptProvider,
                                LexGuardLlmProperties props,
                                ObjectMapper objectMapper) {
        this.chatClient = chatClientBuilder.build();
        this.promptProvider = promptProvider;
        this.props = props;
        this.objectMapper = objectMapper;
    }

    /**
     * 文档类型自动分类结果。
     *
     * @param docType 最终选定的切片策略枚举（STATUTE / INTERPRETATION / GUIDELINE / CASE）
     * @param source  决策来源（AI_AUTO / RULE_FALLBACK）
     * @param reason  简明判定依据（限制在 60 字内，用于日志与审计展示）
     */
    public record ClassificationResult(String docType, String source, String reason) {
    }

    /**
     * 全文轻量结构统计指纹（0ms Java 单遍扫描产出），用于消除局部采样盲区并支撑确定性降级。
     */
    public record StructuralFingerprint(
            int totalChars,
            int nonEmptyLines,
            int articleLineCount,
            boolean hasFirstArticle,
            int hierarchyHeadingCount,
            int guidelineHeadingCount,
            int caseAnchorCount,
            boolean hasCaseSignature,
            boolean hasStatuteEndingClause
    ) {
        /** 将全文结构指纹格式化为紧凑中文摘要，直接注入分类 Prompt */
        public String toPromptSummary() {
            return String.format(
                    "总字数=%d | 有效行数=%d | 行首正式「第X条」=%d处（含第一条=%s） | 编/章/节标题=%d处 | 公文层级标题(一、/（一）/1.)=%d处 | 司法/案件结构锚点=%d处（含裁判文书特征=%s） | 含附则/施行条款=%s",
                    totalChars, nonEmptyLines, articleLineCount,
                    hasFirstArticle ? "是" : "否",
                    hierarchyHeadingCount, guidelineHeadingCount,
                    caseAnchorCount, hasCaseSignature ? "是" : "否",
                    hasStatuteEndingClause ? "是" : "否"
            );
        }
    }

    /**
     * 执行文档类型智能路由：先 0ms 提取全文结构指纹，再结合首/中/尾行边界对齐分层采样请求轻量模型四选一；
     * 若未配置 Key、模板缺失、返回非法枚举或超过 4.5s 超时，自动无缝降级至 {@link #heuristicFallback}。
     *
     * @param lawName   用户填写的法规/文档名称
     * @param filename  原始上传文件名
     * @param cleanText 清洗后的完整文档正文
     * @return 分类结果（确保返回合法策略类型）
     */
    public ClassificationResult classify(String lawName, String filename, String cleanText) {
        StructuralFingerprint fp = extractFingerprint(cleanText);
        if (props.getApiKey() == null || props.getApiKey().isBlank()) {
            return heuristicFallback(lawName, filename, fp, "未配置模型 Key，已按全文结构指纹规则判定");
        }

        String sampledExcerpts = buildStratifiedSample(cleanText);
        String prompt = promptProvider.render(PROMPT_KEY, Map.of(
                "lawName", lawName == null ? "" : lawName,
                "filename", filename == null ? "" : filename,
                "structuralFingerprint", fp.toPromptSummary(),
                "sampledExcerpts", sampledExcerpts
        ));
        if (prompt == null || prompt.isBlank()) {
            log.warn("Prompt template '{}' is empty, falling back to structural heuristic.", PROMPT_KEY);
            return heuristicFallback(lawName, filename, fp, "路由 Prompt 模板缺失，已按全文结构指纹规则判定");
        }

        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(props.getLightModel())
                .temperature(0.0)
                .maxTokens(120)
                .extraBody(Map.of("enable_thinking", false))
                .build();

        CompletableFuture<String> future = CompletableFuture.supplyAsync(() ->
                chatClient.prompt()
                        .options(options)
                        .user(prompt)
                        .call()
                        .content()
        );

        try {
            String raw = future.get(CLASSIFY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            JsonNode node = objectMapper.readTree(stripCodeFence(raw));
            String candidate = node.path("docType").asText("").trim().toUpperCase(Locale.ROOT);
            if (!VALID_TYPES.contains(candidate)) {
                log.warn("Invalid AI docType '{}' from classifier, falling back to heuristic.", candidate);
                return heuristicFallback(lawName, filename, fp, "模型返回类型不在枚举范围内，已降级为结构指纹判定");
            }
            String reason = node.path("reason").asText("").trim();
            if (reason.isEmpty()) {
                reason = "AI 结合首中尾抽样与全文结构指纹判定为 " + candidate;
            } else if (reason.length() > 60) {
                reason = reason.substring(0, 60);
            }
            return new ClassificationResult(candidate, SOURCE_AI_AUTO, reason);
        } catch (Exception e) {
            future.cancel(true);
            log.warn("AI docType classification failed/timeout ({}), falling back to structural heuristic.", e.getMessage());
            return heuristicFallback(lawName, filename, fp, "AI 识别超时或异常，已降级为全文结构指纹判定");
        }
    }

    /**
     * 0ms 全局扫描：提取整份文档的结构统计指纹，防止局部采样视野盲区。
     */
    public static StructuralFingerprint extractFingerprint(String cleanText) {
        if (cleanText == null || cleanText.isBlank()) {
            return new StructuralFingerprint(0, 0, 0, false, 0, 0, 0, false, false);
        }
        String normalized = cleanText.replace("\r\n", "\n").replace("\r", "\n");
        String[] lines = normalized.split("\n");

        int nonEmptyLines = 0;
        int articleCount = 0;
        boolean hasFirstArticle = false;
        int hierarchyCount = 0;
        int guidelineHeadingCount = 0;
        int caseAnchorCount = 0;

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            nonEmptyLines++;

            if (HIERARCHY_LINE.matcher(line).matches()) {
                hierarchyCount++;
            }
            // 匹配行首「第X条」，同时过滤“第X条的规定/所列”等条文内交叉引用
            Matcher am = FORMAL_ARTICLE_LINE.matcher(line);
            if (am.matches()) {
                String rest = am.group(3) == null ? "" : am.group(3).trim();
                if (!REF_HINT.matcher(rest).find()) {
                    articleCount++;
                    String numToken = am.group(1);
                    if ("一".equals(numToken) || "1".equals(numToken)) {
                        hasFirstArticle = true;
                    }
                }
            }
            if (GUIDELINE_HEADING_LINE.matcher(line).find()) {
                guidelineHeadingCount++;
            }
            if (CASE_ANCHOR_LINE.matcher(line).find()) {
                caseAnchorCount++;
            }
        }

        boolean hasCaseSignature = CASE_TITLE_OR_END_PATTERN.matcher(normalized).find();
        boolean hasStatuteEnding = STATUTE_END_PATTERN.matcher(normalized).find();

        return new StructuralFingerprint(
                normalized.length(),
                nonEmptyLines,
                articleCount,
                hasFirstArticle,
                hierarchyCount,
                guidelineHeadingCount,
                caseAnchorCount,
                hasCaseSignature,
                hasStatuteEnding
        );
    }

    /**
     * 首/中/尾行边界对齐分层采样：
     * - 短文档（≤ 2500 字）直接全文保留；
     * - 长文档分别抽取首段约 800 字、中段约 900 字（绕开序言/目录/当事人清单）、尾段约 600 字，对齐换行不截断句子。
     */
    public static String buildStratifiedSample(String cleanText) {
        if (cleanText == null || cleanText.isBlank()) {
            return "";
        }
        String text = cleanText.replace("\r\n", "\n").replace("\r", "\n").trim();
        int len = text.length();
        if (len <= FULL_TEXT_LIMIT) {
            return "【全文（短文档完整保留，共" + len + "字）】\n" + text;
        }

        // 1) 首段与尾段均对齐到最近换行边界，尽量保持完整自然段不被腰斩
        int headEnd = alignEndToNewline(text, HEAD_CHARS, Math.max(0, HEAD_CHARS - 250), HEAD_CHARS + 120);
        int tailStart = alignStartToNewline(text, len - TAIL_CHARS, Math.max(headEnd, len - TAIL_CHARS - 120), Math.min(len, len - TAIL_CHARS + 180));

        String head = text.substring(0, headEnd).trim();
        String tail = text.substring(tailStart).trim();

        // 2) 中段取全文约 42% 位置（专门绕开《宪法》2100 字长序言、红头目录页与多人判决书被告人清单）
        int availableMid = tailStart - headEnd;
        String middle;
        if (availableMid <= MIDDLE_CHARS + 120) {
            // 中间剩余跨度本身不长，直接完整保留避免与首尾重叠
            middle = text.substring(headEnd, tailStart).trim();
        } else {
            int idealMidStart = Math.clamp((int) (len * 0.42), headEnd, tailStart - MIDDLE_CHARS);
            int midStart = alignStartToNewline(text, idealMidStart, Math.max(headEnd, idealMidStart - 120), Math.min(tailStart, idealMidStart + 120));
            int idealMidEnd = Math.min(tailStart, midStart + MIDDLE_CHARS);
            int midEnd = alignEndToNewline(text, idealMidEnd, Math.max(midStart + 500, idealMidEnd - 150), Math.min(tailStart, idealMidEnd + 120));
            middle = text.substring(midStart, midEnd).trim();
        }

        return "【首段（前约800字）】\n" + head
                + "\n\n【中段（全文中前部约900字）】\n" + middle
                + "\n\n【尾段（末尾约600字）】\n" + tail;
    }

    /**
     * 确定性结构指纹降级分类器（AI 不可用或超时时的安全兜底）。
     */
    public static ClassificationResult heuristicFallback(String lawName,
                                                         String filename,
                                                         StructuralFingerprint fp,
                                                         String prefixNote) {
        String title = ((lawName == null ? "" : lawName) + " " + (filename == null ? "" : filename)).trim();

        // 1. 强司法文书/个案特征优先拦截（防止裁判文书引用法条被误判成成文法）
        if (fp.caseAnchorCount() >= 2 || (fp.hasCaseSignature() && fp.caseAnchorCount() >= 1)) {
            return new ClassificationResult(
                    LawParentChildSplitter.TYPE_CASE,
                    SOURCE_RULE_FALLBACK,
                    prefixNote + "：命中 " + fp.caseAnchorCount() + " 处裁判/案件结构锚点"
            );
        }

        // 2. 司法解释特征
        if (INTERPRETATION_TITLE_PATTERN.matcher(title).find()) {
            return new ClassificationResult(
                    LawParentChildSplitter.TYPE_INTERPRETATION,
                    SOURCE_RULE_FALLBACK,
                    prefixNote + "：标题命中两高司法解释/批复特征"
            );
        }

        // 3. 强成文法特征（多条正式条文且含第一条，或无案件锚点且条文数量充足）
        if ((fp.articleLineCount() >= 3 && fp.hasFirstArticle())
                || (fp.articleLineCount() >= 5 && fp.caseAnchorCount() == 0 && !fp.hasCaseSignature())) {
            return new ClassificationResult(
                    LawParentChildSplitter.TYPE_STATUTE,
                    SOURCE_RULE_FALLBACK,
                    prefixNote + "：检测到 " + fp.articleLineCount() + " 条行首正式法条"
            );
        }

        // 4. 执法指引 / 红头通知 / 裁量基准特征
        if (fp.guidelineHeadingCount() >= 2 || GUIDELINE_TITLE_PATTERN.matcher(title).find()) {
            return new ClassificationResult(
                    LawParentChildSplitter.TYPE_GUIDELINE,
                    SOURCE_RULE_FALLBACK,
                    prefixNote + "：检测到公文层级标题或执法指引特征"
            );
        }

        // 5. 弱成文法特征（如法规节选）
        if (fp.articleLineCount() >= 2 && fp.caseAnchorCount() == 0) {
            return new ClassificationResult(
                    LawParentChildSplitter.TYPE_STATUTE,
                    SOURCE_RULE_FALLBACK,
                    prefixNote + "：检测到 " + fp.articleLineCount() + " 条正式法条（疑似节选成文法）"
            );
        }

        // 6. 单一案件锚点
        if (fp.caseAnchorCount() >= 1 || fp.hasCaseSignature()) {
            return new ClassificationResult(
                    LawParentChildSplitter.TYPE_CASE,
                    SOURCE_RULE_FALLBACK,
                    prefixNote + "：命中裁判/案例文书特征"
            );
        }

        // 7. 最安全默认兜底：GUIDELINE（100% 保留全文且不触发误报漏条告警）
        return new ClassificationResult(
                LawParentChildSplitter.TYPE_GUIDELINE,
                SOURCE_RULE_FALLBACK,
                prefixNote + "：未命中典型法条或裁判结构，默认采用公文滑窗切分"
        );
    }

    /**
     * 将采样区间的结束位置对齐到最近换行符，避免在句子或条文中间硬截断。
     */
    private static int alignEndToNewline(String text, int target, int minPos, int maxPos) {
        int len = text.length();
        int safeTarget = Math.clamp(target, 0, len);
        int safeMin = Math.clamp(minPos, 0, safeTarget);
        int safeMax = Math.clamp(maxPos, safeTarget, len);

        // 优先向后小幅延伸至换行符，保留完整行；否则向前找最近换行符
        int fwd = text.indexOf('\n', safeTarget);
        if (fwd >= 0 && fwd <= safeMax) {
            return fwd;
        }
        int bwd = text.lastIndexOf('\n', safeTarget);
        if (bwd >= safeMin) {
            return bwd;
        }
        return safeTarget;
    }

    /**
     * 将采样区间的起始位置对齐到最近换行符之后（行首），确保抽样片段从完整自然行开始。
     */
    private static int alignStartToNewline(String text, int target, int minPos, int maxPos) {
        int len = text.length();
        int safeTarget = Math.clamp(target, 0, len);
        int safeMin = Math.clamp(minPos, 0, safeTarget);
        int safeMax = Math.clamp(maxPos, safeTarget, len);

        int bwd = text.lastIndexOf('\n', safeTarget);
        if (bwd >= safeMin) {
            return Math.min(text.length(), bwd + 1);
        }
        int fwd = text.indexOf('\n', safeTarget);
        if (fwd >= 0 && fwd < safeMax) {
            return Math.min(text.length(), fwd + 1);
        }
        return safeTarget;
    }

    /** 剥离模型输出 JSON 外层偶发附带的 Markdown 代码围栏 */
    private static String stripCodeFence(String s) {
        if (s == null) {
            return "";
        }
        String trimmed = s.trim();
        if (trimmed.startsWith("```")) {
            int nl = trimmed.indexOf('\n');
            if (nl > 0) {
                trimmed = trimmed.substring(nl + 1);
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3);
            }
        }
        return trimmed.trim();
    }
}

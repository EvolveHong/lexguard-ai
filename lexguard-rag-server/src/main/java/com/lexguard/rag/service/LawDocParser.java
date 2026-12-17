package com.lexguard.rag.service;

import com.lexguard.rag.client.VisualLayoutParser;
import com.lexguard.rag.config.LexGuardLlmProperties;
import com.lexguard.rag.config.RagAsyncConfig;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFPicture;
import org.apache.poi.xwpf.usermodel.XWPFPictureData;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.geom.Point2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;

/**
 * 法律多格式文档三级漏斗解析引擎（支持 .docx / .pdf / .txt / .md）。
 *
 * <p>核心处理流水线：
 * <ol>
 *   <li><b>DOCX（L1 确定性直取 + 嵌图按需 L3 视觉解析）</b>：按 {@link XWPFDocument#getBodyElements()} 原文阅读顺序穿插提取段落与原生表格，
 *       过滤 Word TOC 样式目录与纯文本目录块，原生表格经 {@link HtmlTableFlattener#flattenDocxTable} 还原合并单元格；</li>
 *   <li><b>PDF（L1 逐页本地预检 + 跨页动态去页眉页脚 + L2/L3 按需视觉版面解析）</b>：
 *       单页 &lt;2ms 检测大图与实际绘制的表格框线，纯电子文字页零成本走 PDFBox；
 *       页眉页脚不再写死比例盲砍，而是以“上下 12% 观察区 + 跨页数字归一化重复率 &ge;50%”动态识别，
 *       彻底避免紧凑排版误删正文或高页眉漏删；仅扫描页/含表格/图表页才渲染 PNG 交由 {@link VisualLayoutParser}，
 *       汇总后经 {@link HtmlTableFlattener#flattenMixedHtmlContent} 完成跨页断表拼接与展平；</li>
 *   <li><b>通用文本清洗</b>：统一剥离无样式纯文本目录块（如全国人大网《宪法》中的“目 录 + 章节列表”）、
 *       剔除孤立页码与点线目录行，并按语义边界缝合 PDF 硬换行。</li>
 * </ol>
 */
@Slf4j
@Component
public class LawDocParser {

    /** DOCX 嵌图最小字节门槛（过滤项目符号/分割线等小装饰图标，只解析有价值的流程图/截图） */
    private static final int MIN_DOCX_IMAGE_BYTES = 4096;
    /** PDF 有效图片最小像素尺寸（低于 120x120 视为徽标/页眉图标，不触发视觉解析） */
    private static final int MIN_PDF_IMAGE_DIM_PX = 120;
    /** 单页提取文字少于该值且存在大图时，判定为扫描件图片页 */
    private static final int SCANNED_PAGE_TEXT_THRESHOLD = 60;
    /** 纯文本目录单行最大字数（超出视为正文段落，立即结束目录态） */
    private static final int MAX_PLAIN_TOC_LINE_LENGTH = 50;
    /** 页眉/页脚动态识别的上下边缘观察区占比（仅观察统计，绝不按此比例直接盲砍） */
    private static final float TOP_MARGIN_OBSERVE_RATIO = 0.12f;
    private static final float BOTTOM_MARGIN_OBSERVE_RATIO = 0.88f;
    /** 至少达到该页数才启用跨页重复率判定（1~2 页短 PDF 仅剔除明确孤立页码行） */
    private static final int HEADER_FOOTER_MIN_PAGES = 3;
    /** 候选页眉/页脚单行最大长度（超长行属于正文段落，不参与页眉页脚统计） */
    private static final int MAX_HEADER_FOOTER_LINE_LENGTH = 80;
    /** 扩展孤立页码格式（覆盖 “— 12 —”“第 5 页”“第 5 页 共 30 页”“5 / 30”“- 5 -”） */
    private static final Pattern PAGE_FOOTER_PATTERN = Pattern.compile(
            "^([-—\\s]*第?\\s*\\d+\\s*页?(\\s*[/／]\\s*\\d+|\\s*共\\s*\\d+\\s*页)?[-—\\s]*|\\d+\\s*[/／]\\s*\\d+)$"
    );

    /** 独立“目 录”标题行（作为纯文本目录块状态机的入口信号） */
    private static final Pattern TOC_HEADER_LINE = Pattern.compile("^目\\s*录$");
    /** 带点线和页码的目录行（如“第一章 总则…………1”） */
    private static final Pattern TOC_DOT_LINE = Pattern.compile(".*(\\.{3,}|…{2,}|·{4,})\\s*\\d+\\s*$");
    /** 孤立页码行（如“— 12 —”“第 5 页”） */
    private static final Pattern PAGE_NUM_LINE = Pattern.compile("^[-—\\s]*第?\\s*\\d+\\s*页?[-—\\s]*$");

    /** 纯文本目录块中常见的各级结构标题（用于识别目录条目并按层级计数防误删） */
    private static final Pattern TOC_PREAMBLE_OR_APPENDIX = Pattern.compile("^(序\\s*言|前\\s*言|附\\s*则|附\\s*录.*)$");
    private static final Pattern TOC_PART_LINE = Pattern.compile("^第[一二三四五六七八九十百零〇0-9]+分?编(?:\\s+.*|\\s*)$");
    private static final Pattern TOC_CHAPTER_LINE = Pattern.compile("^第[一二三四五六七八九十百零〇0-9]+章(?:\\s+.*|\\s*)$");
    private static final Pattern TOC_SECTION_LINE = Pattern.compile("^第[一二三四五六七八九十百零〇0-9]+节(?:\\s+.*|\\s*)$");
    private static final Pattern TOC_GUIDELINE_LINE = Pattern.compile(
            "^([一二三四五六七八九十]+、|（[一二三四五六七八九十]+）|\\([一二三四五六七八九十]+\\)|\\d+\\.(?!\\d))\\s*\\S+"
    );

    /** 结构性行首特征（PDF 断行缝合时遇到这些行首绝不拼接到上一行末尾） */
    private static final Pattern STRUCT_HEADING_START = Pattern.compile(
            "^(第[一二三四五六七八九十百千零〇0-9]+(?:分?编|[章节条])|"
                    + "(?:序\\s*言|前\\s*言|总\\s*则|附\\s*则|目\\s*录)\\s*$|"
                    + "(?:附\\s*件|附\\s*录|附\\s*表)(?:[一二三四五六七八九十0-9]+)?(?:[：:\\s]|$)|"
                    + "（[一二三四五六七八九十百]+）|\\([一二三四五六七八九十百]+\\)|[一二三四五六七八九十百]+、|\\d+[.、](?!\\d)|"
                    + "【(?:表格记录|表格标题|表格内容|图表说明|基本案情|裁判要点|裁判理由|裁判结果|关键词|相关法条|典型意义|案件经过|争议焦点|案情简介|处理结果)】|"
                    + "\\[图表说明])"
    );
    /** 独立占行的结构标题特征（PDF 断行缝合时，prev 为独立标题行绝不与下一行正文粘连；注意不含“第X条”正文） */
    private static final Pattern STANDALONE_HEADING_LINE = Pattern.compile(
            "^(第[一二三四五六七八九十百零〇0-9]+(?:分?编|[章节])(?:\\s+.*|\\s*)$|"
                    + "(?:序\\s*言|前\\s*言|总\\s*则|附\\s*则|目\\s*录)$|"
                    + "(?:附\\s*件|附\\s*录|附\\s*表)(?:[一二三四五六七八九十0-9]+)?(?:[：:\\s].*|$)|"
                    + "【(?:表格标题|基本案情|裁判要点|裁判理由|裁判结果|关键词|相关法条|典型意义|案件经过|争议焦点|案情简介|处理结果)】$)"
    );
    /** 短公文标题行（如“一、赌博案件裁量标准”“（一）为赌博提供条件”）：短且无句内逗号/句末标点时独立占行 */
    private static final Pattern SHORT_GUIDELINE_HEADING_LINE = Pattern.compile(
            "^(?:[一二三四五六七八九十百]+、|（[一二三四五六七八九十百]+）|\\([一二三四五六七八九十百]+\\))[^，,。；;？！?!]{1,36}$"
    );

    /**
     * 每批最多预渲染并并发提交的 PDF 视觉页数：
     * 1) 渲染在单线程内完成，彻底规避 PDFBox PDDocument/PDFRenderer 非线程安全问题；
     * 2) 分批释放 PNG 字节数组，即使面对 200 页纯图扫描 PDF 也能把堆内存稳控在 ~10MB 以内。
     */
    private static final int VISUAL_RENDER_BATCH_SIZE = 8;

    private final VisualLayoutParser visualLayoutParser;
    private final LexGuardLlmProperties llmProperties;
    private final Executor visualPageExecutor;

    @Autowired
    public LawDocParser(VisualLayoutParser visualLayoutParser,
                        LexGuardLlmProperties llmProperties,
                        @Qualifier(RagAsyncConfig.VISUAL_PAGE_EXECUTOR) Executor visualPageExecutor) {
        this.visualLayoutParser = visualLayoutParser;
        this.llmProperties = llmProperties;
        this.visualPageExecutor = visualPageExecutor;
    }

    /**
     * 便捷双参构造（供单元测试传入自定义 VisualLayoutParser，采用同步直连执行器）。
     */
    public LawDocParser(VisualLayoutParser visualLayoutParser, LexGuardLlmProperties llmProperties) {
        this(visualLayoutParser, llmProperties, Runnable::run);
    }

    /**
     * 无参构造（供离线单元测试调用纯本地解析逻辑，不依赖外部视觉模型）。
     */
    public LawDocParser() {
        this(new VisualLayoutParser() {
            @Override
            public String parseImage(byte[] imageBytes, String mimeType, String sceneHint) {
                return "";
            }

            @Override
            public boolean isAvailable() {
                return false;
            }
        }, new LexGuardLlmProperties(), Runnable::run);
    }

    /**
     * 解析结果与可观测诊断信息（绝不静默丢页：若存在重试后仍失败的视觉页，显式透出供草稿告警展示）。
     */
    public record ParseOutcome(String cleanText, int visualParsedCount, List<String> visualFailedLocations) {
    }

    /**
     * 按文件后缀路由多格式清洗解析，输出规范化纯文本（表格已展平为“【表格记录】”语义行）。
     */
    public String parseToCleanText(String filename, InputStream inputStream) throws IOException {
        return parseWithDiagnostics(filename, inputStream).cleanText();
    }

    /**
     * 全量多格式解析并返回视觉解析成功数与显式失败位置清单（全量不截断，绝不静默丢页）。
     */
    public ParseOutcome parseWithDiagnostics(String filename, InputStream inputStream) throws IOException {
        String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".docx")) {
            return parseDocx(inputStream);
        }
        if (lower.endsWith(".pdf")) {
            return parsePdf(inputStream);
        }
        String raw = new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        String cleanText = String.join("\n", stripPlainTocBlocks(cleanToLines(raw)));
        return new ParseOutcome(cleanText, 0, List.of());
    }

    // ==================== 1. DOCX 解析（段落 + 原生表格 + 内嵌图并发解析） ====================

    /** DOCX 内嵌图片待解析任务（记录其在有序内容槽位中的回填位置） */
    private record DocxImageTask(int slotIndex, byte[] imageBytes, String mimeType, String sceneHint) {
    }

    /**
     * 解析 DOCX 文档：按原始排版顺序抽取段落、展平原生表格并收集 ≥4KB 内嵌图，
     * 释放 XWPFDocument 内存后并发调用视觉模型回填图片槽位，最后统一剥离纯文本目录块。
     */
    private ParseOutcome parseDocx(InputStream in) throws IOException {
        // 每个槽位保存一段有序文本行；内嵌图片先占位并在关闭 XWPFDocument 后并发解析回填，缩短 DOM 内存占用时间
        List<List<String>> orderedSlots = new ArrayList<>();
        List<DocxImageTask> imageTasks = new ArrayList<>();
        int imageSeq = 0;

        try (XWPFDocument doc = new XWPFDocument(in)) {
            // 按文档真实排版顺序遍历 BodyElements，避免先读完所有段落再读表格导致上下文错位
            for (IBodyElement element : doc.getBodyElements()) {
                if (element instanceof XWPFParagraph paragraph) {
                    if (isWordTocStyle(paragraph)) {
                        continue;
                    }
                    // 拆分段落内的 Word 软换行（Shift+Enter / <w:br/>），确保每行都能正确经过目录剥离与结构状态机
                    List<String> paraLines = cleanToLines(paragraph.getText());
                    if (!paraLines.isEmpty()) {
                        orderedSlots.add(paraLines);
                    }
                    if (visualLayoutParser.isAvailable()) {
                        for (XWPFRun run : paragraph.getRuns()) {
                            for (XWPFPicture pic : run.getEmbeddedPictures()) {
                                XWPFPictureData data = pic.getPictureData();
                                if (data == null || data.getData() == null || data.getData().length < MIN_DOCX_IMAGE_BYTES) {
                                    continue;
                                }
                                String mime = resolveImageMime(data.suggestFileExtension());
                                if (mime == null) {
                                    continue;
                                }
                                imageSeq++;
                                int slotIdx = orderedSlots.size();
                                orderedSlots.add(new ArrayList<>());
                                imageTasks.add(new DocxImageTask(slotIdx, data.getData(), mime, "Word内嵌图#" + imageSeq));
                            }
                        }
                    }
                } else if (element instanceof XWPFTable table) {
                    // Word 原生表格：纯 Java POI 确定性还原 gridSpan / vMerge，零成本零幻觉
                    List<String> tableLines = HtmlTableFlattener.flattenDocxTable(table);
                    if (!tableLines.isEmpty()) {
                        orderedSlots.add(tableLines);
                    }
                }
            }
        }

        int visualSuccess = 0;
        List<String> failedLocations = new ArrayList<>();
        if (!imageTasks.isEmpty()) {
            List<CompletableFuture<String>> futures = imageTasks.stream()
                    .map(task -> CompletableFuture.supplyAsync(
                            () -> invokeVisualWithRetry(task.imageBytes(), task.mimeType(), task.sceneHint()),
                            visualPageExecutor))
                    .toList();
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
            for (int i = 0; i < imageTasks.size(); i++) {
                DocxImageTask task = imageTasks.get(i);
                String parsed = futures.get(i).join();
                if (!parsed.isBlank()) {
                    visualSuccess++;
                    String flattened = HtmlTableFlattener.flattenMixedHtmlContent(parsed);
                    orderedSlots.set(task.slotIndex(), cleanToLines(flattened));
                } else {
                    failedLocations.add(task.sceneHint());
                }
            }
        }

        List<String> extractedLines = new ArrayList<>();
        for (List<String> slot : orderedSlots) {
            extractedLines.addAll(slot);
        }
        // 统一剥离无 Word TOC 样式的纯文本目录块（如“目 录\n序 言\n第一章...\n第四章...\n序 言”）
        String cleanText = String.join("\n", stripPlainTocBlocks(extractedLines));
        return new ParseOutcome(cleanText, visualSuccess, failedLocations);
    }

    /** 判断 Word 段落是否带有原生目录样式（TOC1 / TOC2 等），是则直接过滤 */
    private boolean isWordTocStyle(XWPFParagraph paragraph) {
        String style = paragraph.getStyle();
        return style != null && style.toUpperCase(Locale.ROOT).startsWith("TOC");
    }

    // ==================== 2. PDF 三级漏斗解析（跨页去页眉页脚 + 分批并发全量视觉 + 跨页表缝合） ====================

    /** 待渲染的 PDF 视觉解析页描述 */
    private record PdfVisualJob(int pageIndex, String sceneHint) {
    }

    /** 已在主线程安全渲染为 PNG 的单页视觉解析任务 */
    private record RenderedPdfJob(int pageIndex, String sceneHint, byte[] pngBytes) {
    }

    /**
     * 执行 PDF 四阶段解析流水线：
     * Pass 1 全页提取带纵向坐标的文本行并动态识别跨页重复页眉/页脚；
     * Pass 2 过滤页眉/页脚并进行轻量矢量图元预检，定位全部扫描页/表格页/图表页；
     * Pass 3 分批（每批 8 页）单线程渲染 PNG 并在 {@code visualPageExecutor} 中并发视觉解析（含重试与失败显式记录）；
     * Pass 4 串联分页符完成跨页 HTML 表格缝合展平、纯文本目录剥离与硬换行语义缝合。
     */
    private ParseOutcome parsePdf(InputStream in) throws IOException {
        byte[] bytes = in.readAllBytes();
        int renderDpi = Math.clamp(llmProperties.getVisualRenderDpi(), 96, 300);

        try (PDDocument document = Loader.loadPDF(bytes)) {
            int totalPages = document.getNumberOfPages();
            if (totalPages == 0) {
                return new ParseOutcome("", 0, List.of());
            }

            // Pass 1：全页轻量提取带 Y 坐标占比的文本行，用于跨页统计动态页眉/页脚指纹（0 成本、<5ms）
            List<List<PositionedLine>> allPageLines = new ArrayList<>(totalPages);
            for (int pageIndex = 0; pageIndex < totalPages; pageIndex++) {
                allPageLines.add(extractPositionedPdfLines(document, pageIndex + 1));
            }
            MarginFilterResult marginFilter = detectRepeatedMarginKeys(allPageLines);

            // Pass 2：逐页过滤动态页眉/页脚 + 轻量矢量图元预检，收集全部需视觉解析页（绝不截断丢页）
            List<String> pageContents = new ArrayList<>(totalPages);
            List<PdfVisualJob> visualJobs = new ArrayList<>();

            for (int pageIndex = 0; pageIndex < totalPages; pageIndex++) {
                String localPageText = filterPageHeaderFooterLines(allPageLines.get(pageIndex), marginFilter);
                pageContents.add(localPageText);
                PageInspection inspection = inspectPdfPage(document.getPage(pageIndex), localPageText);
                if (inspection.needsVisual() && visualLayoutParser.isAvailable()) {
                    visualJobs.add(new PdfVisualJob(pageIndex, buildPdfSceneHint(pageIndex + 1, inspection)));
                }
            }

            // Pass 3：分批（每批 8 页）单线程安全渲染 PNG -> 独立 visualPageExecutor 并发调用视觉模型（含重试与显式失败追踪）
            int visualSuccess = 0;
            List<String> failedLocations = new ArrayList<>();
            if (!visualJobs.isEmpty()) {
                PDFRenderer renderer = new PDFRenderer(document);
                for (int batchStart = 0; batchStart < visualJobs.size(); batchStart += VISUAL_RENDER_BATCH_SIZE) {
                    int batchEnd = Math.min(visualJobs.size(), batchStart + VISUAL_RENDER_BATCH_SIZE);
                    List<RenderedPdfJob> renderedBatch = new ArrayList<>(batchEnd - batchStart);
                    for (int i = batchStart; i < batchEnd; i++) {
                        PdfVisualJob job = visualJobs.get(i);
                        byte[] pngBytes = renderPageToPng(renderer, job.pageIndex(), renderDpi);
                        renderedBatch.add(new RenderedPdfJob(job.pageIndex(), job.sceneHint(), pngBytes));
                    }

                    List<CompletableFuture<String>> futures = renderedBatch.stream()
                            .map(rj -> CompletableFuture.supplyAsync(() -> {
                                if (rj.pngBytes().length == 0) {
                                    return "";
                                }
                                return invokeVisualWithRetry(rj.pngBytes(), "image/png", rj.sceneHint());
                            }, visualPageExecutor))
                            .toList();
                    CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();

                    for (int i = 0; i < renderedBatch.size(); i++) {
                        RenderedPdfJob rj = renderedBatch.get(i);
                        String visualOut = futures.get(i).join();
                        if (!visualOut.isBlank()) {
                            pageContents.set(rj.pageIndex(), visualOut);
                            visualSuccess++;
                            log.info("PDF page {}/{} parsed via visual parser ({})", rj.pageIndex() + 1, totalPages, rj.sceneHint());
                        } else {
                            // 绝不静默丢页：保留 PDFBox 兜底文本，同时把明确失败页号写入告警清单
                            failedLocations.add("PDF第" + (rj.pageIndex() + 1) + "页");
                            log.warn("PDF page {}/{} visual parse failed after retries, recorded warning and kept PDFBox fallback",
                                    rj.pageIndex() + 1, totalPages);
                        }
                    }
                }
            }

            // Pass 4：用分页标记串联各页 -> Jsoup 自动缝合跨页 HTML 表格并展平 -> 剥离纯文本目录块 -> 缝合硬换行
            String joined = String.join("\n" + HtmlTableFlattener.PAGE_BREAK_MARKER + "\n", pageContents);
            String flattened = HtmlTableFlattener.flattenMixedHtmlContent(joined);
            List<String> withoutToc = stripPlainTocBlocks(cleanToLines(flattened));
            String cleanText = stitchBrokenLines(String.join("\n", withoutToc));
            return new ParseOutcome(cleanText, visualSuccess, failedLocations);
        }
    }

    /**
     * 带自动重试的视觉解析调用（默认 1 次重试，缓解瞬时网络抖动/限流）。
     */
    private String invokeVisualWithRetry(byte[] imageBytes, String mimeType, String sceneHint) {
        int maxAttempts = 1 + Math.max(0, llmProperties.getVisualPageMaxRetries());
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            String out = visualLayoutParser.parseImage(imageBytes, mimeType, sceneHint);
            if (out != null && !out.isBlank()) {
                return out;
            }
            if (attempt < maxAttempts) {
                log.warn("Visual parse attempt {}/{} returned empty for {}, retrying...", attempt, maxAttempts, sceneHint);
                try {
                    Thread.sleep(300L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return "";
                }
            }
        }
        return "";
    }

    /** 提取 PDF 指定页（1-based）按阅读顺序排列且附带纵向位置占比的文本行列表 */
    private List<PositionedLine> extractPositionedPdfLines(PDDocument document, int oneBasedPage) throws IOException {
        PositionedLineStripper stripper = new PositionedLineStripper();
        stripper.setSortByPosition(true);
        stripper.setStartPage(oneBasedPage);
        stripper.setEndPage(oneBasedPage);
        stripper.getText(document);
        return stripper.getCapturedLines();
    }

    /**
     * 动态跨页页眉/页脚识别（替代固定 8% 盲砍）：
     * 在顶部 0~12% 与底部 88~100% 观察区内，将候选行做“数字归一化”（页码变 #）并按页去重统计频次；
     * 多页文档（>=3页）中在 >=50% 页面边缘反复出现的指纹才判定为真实页眉/页脚，杜绝紧凑排版误删正文。
     */
    static MarginFilterResult detectRepeatedMarginKeys(List<List<PositionedLine>> allPageLines) {
        int totalPages = allPageLines.size();
        if (totalPages < HEADER_FOOTER_MIN_PAGES) {
            return new MarginFilterResult(Set.of(), Set.of());
        }
        Map<String, Integer> topPageFreq = new HashMap<>();
        Map<String, Integer> bottomPageFreq = new HashMap<>();

        for (List<PositionedLine> pageLines : allPageLines) {
            // 每页用 Set 去重，保证同页出现两次只计 1 页次
            Set<String> topKeysInPage = new HashSet<>();
            Set<String> bottomKeysInPage = new HashSet<>();
            for (PositionedLine pl : pageLines) {
                if (pl.text().isEmpty() || pl.text().length() > MAX_HEADER_FOOTER_LINE_LENGTH) {
                    continue;
                }
                String key = normalizeHeaderFooterKey(pl.text());
                if (key.isEmpty()) {
                    continue;
                }
                if (pl.yRatio() <= TOP_MARGIN_OBSERVE_RATIO) {
                    topKeysInPage.add(key);
                } else if (pl.yRatio() >= BOTTOM_MARGIN_OBSERVE_RATIO) {
                    bottomKeysInPage.add(key);
                }
            }
            for (String k : topKeysInPage) {
                topPageFreq.merge(k, 1, Integer::sum);
            }
            for (String k : bottomKeysInPage) {
                bottomPageFreq.merge(k, 1, Integer::sum);
            }
        }

        // 覆盖 >=50% 页面即实锤为重复页眉/页脚（例如 3 页中出现 >=2 页、4 页中出现 >=2 页、5 页中出现 >=3 页）
        Set<String> confirmedHeaders = new HashSet<>();
        topPageFreq.forEach((k, count) -> {
            if (count * 2 >= totalPages) {
                confirmedHeaders.add(k);
            }
        });
        Set<String> confirmedFooters = new HashSet<>();
        bottomPageFreq.forEach((k, count) -> {
            if (count * 2 >= totalPages) {
                confirmedFooters.add(k);
            }
        });
        return new MarginFilterResult(confirmedHeaders, confirmedFooters);
    }

    /**
     * 按动态识别出的页眉/页脚指纹过滤单页文本行；同时兜底清理底部观察区里的孤立页码行。
     */
    private String filterPageHeaderFooterLines(List<PositionedLine> pageLines, MarginFilterResult marginFilter) {
        List<String> kept = new ArrayList<>(pageLines.size());
        for (PositionedLine pl : pageLines) {
            String text = pl.text();
            if (text.isEmpty()) {
                continue;
            }
            String key = normalizeHeaderFooterKey(text);
            if (pl.yRatio() <= TOP_MARGIN_OBSERVE_RATIO && marginFilter.headerKeys().contains(key)) {
                continue;
            }
            if (pl.yRatio() >= BOTTOM_MARGIN_OBSERVE_RATIO
                    && (marginFilter.footerKeys().contains(key) || PAGE_FOOTER_PATTERN.matcher(text).matches())) {
                continue;
            }
            kept.add(text);
        }
        return String.join("\n", kept);
    }

    /**
     * 页眉/页脚数字归一化：把连续数字替换为 '#' 并去除空白，使“— 1 —”“— 2 —”或“第 3 页 共 20 页”折叠为同一指纹。
     */
    private static String normalizeHeaderFooterKey(String text) {
        return text.replaceAll("\\d+", "#").replaceAll("\\s+", "");
    }

    /**
     * 单页轻量级版面预检（&lt;2ms，不渲染位图），判断该页是否需要升级走视觉解析。
     */
    static PageInspection inspectPdfPage(PDPage page, String localPageText) {
        int cleanedChars = localPageText == null ? 0 : localPageText.replaceAll("\\s+", "").length();
        try {
            PageLayoutPrecheckEngine detector = new PageLayoutPrecheckEngine(page);
            detector.processPage(page);
            boolean hasImage = detector.meaningfulImages > 0;
            boolean hasDenseTable = (detector.horizontalLines >= 3 && detector.verticalLines >= 2)
                    || detector.tableRectangles >= 4;
            boolean isScanned = cleanedChars < SCANNED_PAGE_TEXT_THRESHOLD && hasImage;
            return new PageInspection(cleanedChars, detector.meaningfulImages,
                    detector.horizontalLines, detector.verticalLines, detector.tableRectangles,
                    isScanned, hasImage, hasDenseTable);
        } catch (Exception e) {
            return new PageInspection(cleanedChars, 0, 0, 0, 0, false, false, false);
        }
    }

    /** 将 PDF 单页按目标 DPI 渲染为 RGB PNG 字节数组（需在单线程中调用以保障 PDFBox 线程安全） */
    private byte[] renderPageToPng(PDFRenderer renderer, int pageIndex, int dpi) {
        try {
            BufferedImage img = renderer.renderImageWithDPI(pageIndex, dpi, ImageType.RGB);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ImageIO.write(img, "png", baos);
            return baos.toByteArray();
        } catch (Exception e) {
            log.warn("Failed to render PDF page {} to PNG: {}", pageIndex + 1, e.getMessage());
            return new byte[0];
        }
    }

    /** 根据单页预检特征拼装供 VLM/Sidecar 与审计日志使用的语义场景提示（如“PDF第3页（含扫描件与表格）”） */
    private String buildPdfSceneHint(int pageNo, PageInspection info) {
        List<String> tags = new ArrayList<>();
        if (info.isScanned()) {
            tags.add("扫描件");
        }
        if (info.hasDenseTable()) {
            tags.add("表格");
        }
        if (info.hasMeaningfulImage() && !info.isScanned()) {
            tags.add("图表/流程图");
        }
        String suffix = tags.isEmpty() ? "版面" : String.join("与", tags);
        return "PDF第" + pageNo + "页（含" + suffix + "）";
    }

    // ==================== 3. 通用文本清洗（纯文本目录块剥离 + 硬换行缝合） ====================

    /**
     * 剥离无 Word TOC 样式、无点线页码的“纯文本目录块”（全国人大网/公文常见格式）。
     *
     * <p>典型示例（《中华人民共和国宪法》）：
     * <pre>
     *   目 录               ← 触发进入目录暂存态（丢弃“目 录”本身）
     *   序 言               ← 暂存并记录归一化键 "序言"
     *   第一章 总 纲         ← 暂存并记录归一化键 "第一章总纲"
     *   ...
     *   第四章 国旗、国歌...  ← 暂存
     *   序 言               ← 命中“重复标题”信号！丢弃全部目录暂存行，退出目录态并保留本行作为正文起点
     *   中国是世界上历史...
     * </pre>
     *
     * <p>防误删保护：若“目 录”后未出现重复标题、且暂存行不足以证明是真正目录（既无同级多标题如第一章+第二章，也少于 3 条），
     * 则将暂存行原样回填，避免误吞正文真实标题。
     */
    public static List<String> stripPlainTocBlocks(List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(lines.size());
        boolean inToc = false;
        List<String> tocBuffer = new ArrayList<>();
        // 仅记录目录首条入口标题（如“序言”“第一编总则”“第一章总则”），防止《民法典》多编下同名“第一章 一般规定”在目录中途误退出
        String firstTocKey = null;
        Map<String, Integer> tierCounts = new HashMap<>();

        for (String line : lines) {
            if (!inToc) {
                if (TOC_HEADER_LINE.matcher(line).matches()) {
                    inToc = true;
                    continue;
                }
                result.add(line);
                continue;
            }

            String normalizedKey = normalizeForTocMatch(line);
            // 退出条件 1（最强信号）：再次遇到目录首条入口标题（如正文的第二个“序 言”或“第一编 总则”/“第一章 总则”）
            if (firstTocKey != null && firstTocKey.equals(normalizedKey)) {
                inToc = false;
                tocBuffer.clear();
                firstTocKey = null;
                tierCounts.clear();
                result.add(line);
                continue;
            }

            // 仍在目录块中：当前行是纯结构标题（不含句末标点、字数短、不是“第X条”正文）
            String tier = resolvePlainTocEntryTier(line);
            if (tier != null) {
                if (firstTocKey == null) {
                    firstTocKey = normalizedKey;
                }
                tocBuffer.add(line);
                tierCounts.merge(tier, 1, Integer::sum);
                continue;
            }

            // 退出条件 2：遇到真实正文（如“第一条 ...”或普通论述段落）
            inToc = false;
            if (shouldRestoreTocBuffer(tocBuffer, tierCounts)) {
                // 防误删：例如孤立“目 录”后紧跟唯一正文标题“序 言\n中国是...”，将暂存标题安全回填
                result.addAll(tocBuffer);
            }
            tocBuffer.clear();
            firstTocKey = null;
            tierCounts.clear();
            result.add(line);
        }

        // 文件末尾兜底：若到文末仍在目录态且未确认是真目录，回填避免丢内容
        if (inToc && shouldRestoreTocBuffer(tocBuffer, tierCounts)) {
            result.addAll(tocBuffer);
        }
        return result;
    }

    /**
     * 判断是否需要回填目录暂存行（防误删）：
     * 仅当同层级出现 >=2 个兄弟标题（如第一章+第二章）或连续空标题 >=3 条时才确认为真目录并丢弃；否则回填保真。
     */
    private static boolean shouldRestoreTocBuffer(List<String> tocBuffer, Map<String, Integer> tierCounts) {
        if (tocBuffer.size() >= 3) {
            return false;
        }
        for (int count : tierCounts.values()) {
            if (count >= 2) {
                return false;
            }
        }
        return true;
    }

    /**
     * 判断一行是否符合纯文本目录条目特征，并返回其标题层级（不匹配返回 null）。
     */
    private static String resolvePlainTocEntryTier(String line) {
        if (line.isEmpty() || line.length() > MAX_PLAIN_TOC_LINE_LENGTH) {
            return null;
        }
        char last = line.charAt(line.length() - 1);
        if (last == '。' || last == '；' || last == '？' || last == '！' || last == '.' || last == '?' || last == '!') {
            return null;
        }
        if (TOC_PREAMBLE_OR_APPENDIX.matcher(line).matches()) {
            return "PREAMBLE";
        }
        if (TOC_PART_LINE.matcher(line).matches()) {
            return "PART";
        }
        if (TOC_CHAPTER_LINE.matcher(line).matches()) {
            return "CHAPTER";
        }
        if (TOC_SECTION_LINE.matcher(line).matches()) {
            return "SECTION";
        }
        if (TOC_GUIDELINE_LINE.matcher(line).find()) {
            return "GUIDELINE";
        }
        return null;
    }

    /**
     * 去除所有空白字符用于目录重复标题比对（兼容“序 言”与“序言”、“第一章 总 纲”与“第一章总纲”）。
     */
    private static String normalizeForTocMatch(String line) {
        return line.replaceAll("\\s+", "");
    }

    /**
     * PDF 跨页/硬换行缝合：前一行未以终结标点收尾，且下一行不是结构标题或表格/图表语义行时自动拼接。
     */
    public String stitchBrokenLines(String raw) {
        List<String> cleaned = cleanToLines(raw);
        if (cleaned.isEmpty()) {
            return "";
        }
        List<String> stitched = new ArrayList<>(cleaned.size());
        for (String line : cleaned) {
            if (stitched.isEmpty()) {
                stitched.add(line);
                continue;
            }
            String prev = stitched.getLast();
            if (isStandaloneSemanticLine(prev)
                    || isStandaloneSemanticLine(line)
                    || endsWithTerminalPunctuation(prev)
                    || closesParentheticalBlock(prev)
                    || isStandaloneHeadingLine(prev)
                    || STRUCT_HEADING_START.matcher(line).find()
                    || isDocTitleBeforeParenthetical(prev, line)) {
                stitched.add(line);
            } else {
                stitched.set(stitched.size() - 1, prev + line);
            }
        }
        return String.join("\n", stitched);
    }

    /** 统一换行符、逐行清洗并过滤空行/点线目录行/孤立页码行 */
    private List<String> cleanToLines(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String[] arr = raw.replace("\r\n", "\n").replace("\r", "\n").split("\n");
        List<String> cleaned = new ArrayList<>(arr.length);
        for (String line : arr) {
            String s = cleanLine(line);
            if (shouldKeepTextLine(s)) {
                cleaned.add(s);
            }
        }
        return cleaned;
    }

    /** 将 Word 内嵌图片后缀映射为标准视觉模型可识别的 MIME 类型（忽略 EMF/WMF 等不支持格式） */
    private String resolveImageMime(String ext) {
        if (ext == null) {
            return null;
        }
        return switch (ext.toLowerCase(Locale.ROOT)) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            default -> null;
        };
    }

    /** 表格展平行与图表说明行必须独立成行，严禁被断行缝合逻辑粘连在一起 */
    private boolean isStandaloneSemanticLine(String line) {
        return line.startsWith("【表格") || line.startsWith("【图表") || line.startsWith("[图表");
    }

    /** 独立占行的结构标题（编/分编/章/节/序言/前言/附则/附件/短公文标题），绝不与下一行正文粘连 */
    private boolean isStandaloneHeadingLine(String line) {
        if (line.isEmpty() || line.length() > 55) {
            return false;
        }
        char last = line.charAt(line.length() - 1);
        if (last == '。' || last == '；' || last == '？' || last == '！' || last == '.' || last == '?' || last == '!') {
            return false;
        }
        return STANDALONE_HEADING_LINE.matcher(line).matches()
                || SHORT_GUIDELINE_HEADING_LINE.matcher(line).matches();
    }

    /**
     * 判断行尾是否闭合了一个整行或多行括号题注块（如“（1982年...修正）”），防止与后续正文粘连；
     * 同时不影响句中插注折行（句中“……（简称违法）”不以左括号开头且左右括号数平衡，仍允许正常续行）。
     */
    private boolean closesParentheticalBlock(String line) {
        if (line.isEmpty()) {
            return false;
        }
        char last = line.charAt(line.length() - 1);
        if (last != '）' && last != ')') {
            return false;
        }
        char first = line.charAt(0);
        if (first == '（' || first == '(') {
            return true;
        }
        int openCount = 0;
        int closeCount = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '（' || c == '(') {
                openCount++;
            } else if (c == '）' || c == ')') {
                closeCount++;
            }
        }
        return closeCount > openCount;
    }

    /** 居中短文档标题后紧跟整行括号题注（如“中华人民共和国宪法\n（1982年...）”）时保持独立换行 */
    private boolean isDocTitleBeforeParenthetical(String prev, String next) {
        if (prev.isEmpty() || prev.length() > 40 || next.isEmpty()) {
            return false;
        }
        char nextFirst = next.charAt(0);
        if (nextFirst != '（' && nextFirst != '(') {
            return false;
        }
        return !prev.contains("，") && !prev.contains(",") && !prev.contains("。") && !prev.contains("；");
    }

    /** 判断文本行是否以句末终结标点收尾（是则视为自然段结束，断行缝合时不与下一行拼接） */
    private boolean endsWithTerminalPunctuation(String line) {
        if (line.isEmpty()) {
            return true;
        }
        char last = line.charAt(line.length() - 1);
        return last == '。' || last == '；' || last == '：' || last == '？' || last == '！'
                || last == ':' || last == ';' || last == '.' || last == '?' || last == '!'
                || last == '”' || last == '」';
    }

    /** 清洗单行中的特殊空白符、零宽字符、BOM 并将多连空格压缩为单空格 */
    private String cleanLine(String s) {
        if (s == null) {
            return "";
        }
        return s.replace('\u00A0', ' ')
                .replace("\u3000", " ")
                .replace("\u200B", "")
                .replace("\uFEFF", "")
                .replaceAll(" {2,}", " ")
                .trim();
    }

    /** 判定清洗后的文本行是否为有效正文行（非空，且非带点线页码目录行与孤立页码行；纯“目 录”交由 stripPlainTocBlocks 整块剥离） */
    private boolean shouldKeepTextLine(String line) {
        return !line.isEmpty()
                && !TOC_DOT_LINE.matcher(line).matches()
                && !PAGE_NUM_LINE.matcher(line).matches();
    }

    /** 单页 PDF 轻量矢量预检结果（汇总有效字数、大图数、横竖线与矩形框数量及三类视觉触发标记） */
    record PageInspection(
            int textChars,
            int imageCount,
            int horizontalLines,
            int verticalLines,
            int tableRectangles,
            boolean isScanned,
            boolean hasMeaningfulImage,
            boolean hasDenseTable
    ) {
        /** 命中扫描件、有效大图或密集表格框线任一特征时即需交由视觉版面解析器处理 */
        boolean needsVisual() {
            return isScanned || hasMeaningfulImage || hasDenseTable;
        }
    }

    /**
     * 轻量级 PDFBox 矢量图元 + 图像预检引擎（单页耗时 &lt;2ms，不渲染位图）：
     * 仅统计真正绘制（stroke/fill）的横竖表格线、单元格矩形及有效大图，
     * 遇到 PDF 常见的不可见裁剪框（re W n -> endPath）直接丢弃，防止纯文字页误触发视觉模型。
     */
    private static final class PageLayoutPrecheckEngine extends PDFGraphicsStreamEngine {
        int meaningfulImages = 0;
        int horizontalLines = 0;
        int verticalLines = 0;
        int tableRectangles = 0;

        private final float pageWidth;
        private final float pageHeight;
        private int pendingHorizontal = 0;
        private int pendingVertical = 0;
        private int pendingRectangles = 0;
        private Point2D.Float currentPoint = new Point2D.Float(0, 0);

        PageLayoutPrecheckEngine(PDPage page) {
            super(page);
            this.pageWidth = page.getMediaBox() != null ? page.getMediaBox().getWidth() : 595f;
            this.pageHeight = page.getMediaBox() != null ? page.getMediaBox().getHeight() : 842f;
        }

        @Override
        public void appendRectangle(Point2D p0, Point2D p1, Point2D p2, Point2D p3) {
            double width = p0.distance(p1);
            double height = p1.distance(p2);
            // 忽略整页背景框/裁剪区
            if (width >= pageWidth * 0.92 && height >= pageHeight * 0.60) {
                return;
            }
            if (width >= 20 && height >= 10) {
                pendingRectangles++;
            } else if (width >= 30 && height <= 3) {
                pendingHorizontal++;
            } else if (height >= 12 && width <= 3) {
                pendingVertical++;
            }
        }

        @Override
        public void drawImage(PDImage pdImage) {
            if (pdImage != null && pdImage.getWidth() >= MIN_PDF_IMAGE_DIM_PX && pdImage.getHeight() >= MIN_PDF_IMAGE_DIM_PX) {
                meaningfulImages++;
            }
        }

        @Override
        public void moveTo(float x, float y) {
            currentPoint = new Point2D.Float(x, y);
        }

        @Override
        public void lineTo(float x, float y) {
            float dx = Math.abs(x - currentPoint.x);
            float dy = Math.abs(y - currentPoint.y);
            if (dx >= 30f && dy <= 2f) {
                pendingHorizontal++;
            } else if (dy >= 12f && dx <= 2f) {
                pendingVertical++;
            }
            currentPoint = new Point2D.Float(x, y);
        }

        @Override
        public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) {
            currentPoint = new Point2D.Float(x3, y3);
        }

        @Override
        public Point2D getCurrentPoint() {
            return currentPoint;
        }

        @Override
        public void clip(int windingRule) {
        }

        @Override
        public void closePath() {
        }

        @Override
        public void endPath() {
            // 非绘制路径（如纯裁剪框 re W n）直接清空待提交计数，避免纯文字页误判为表格页
            clearPending();
        }

        @Override
        public void strokePath() {
            commitPending();
        }

        @Override
        public void fillPath(int windingRule) {
            commitPending();
        }

        @Override
        public void fillAndStrokePath(int windingRule) {
            commitPending();
        }

        @Override
        public void shadingFill(COSName shadingName) {
        }

        private void commitPending() {
            horizontalLines += pendingHorizontal;
            verticalLines += pendingVertical;
            tableRectangles += pendingRectangles;
            clearPending();
        }

        private void clearPending() {
            pendingHorizontal = 0;
            pendingVertical = 0;
            pendingRectangles = 0;
        }
    }

    /** 附带页面纵向相对坐标（yRatio ∈ [0, 1]）的单行 PDF 文本 */
    record PositionedLine(String text, float yRatio) {
    }

    /** 动态跨页分析确认的重复页眉与页脚归一化指纹集合 */
    record MarginFilterResult(Set<String> headerKeys, Set<String> footerKeys) {
    }

    /**
     * 捕获 PDF 单页每一视觉行及其纵向相对位置（yRatio ∈ [0, 1]，0=页顶，1=页底）的文本抽取器。
     */
    private final class PositionedLineStripper extends PDFTextStripper {
        private final List<PositionedLine> capturedLines = new ArrayList<>();
        private final StringBuilder lineBuf = new StringBuilder();
        private float currentPageHeight = 842f;
        private float currentLineY = -1f;

        PositionedLineStripper() {
            super();
        }

        List<PositionedLine> getCapturedLines() {
            return capturedLines;
        }

        @Override
        protected void startPage(PDPage page) throws IOException {
            if (page.getMediaBox() != null && page.getMediaBox().getHeight() > 0) {
                this.currentPageHeight = page.getMediaBox().getHeight();
            }
            this.lineBuf.setLength(0);
            this.currentLineY = -1f;
            super.startPage(page);
        }

        @Override
        protected void writeString(String text, List<TextPosition> textPositions) throws IOException {
            if (textPositions != null && !textPositions.isEmpty() && currentLineY < 0f) {
                currentLineY = textPositions.getFirst().getYDirAdj();
            }
            if (text != null) {
                lineBuf.append(text);
            }
            super.writeString(text, textPositions);
        }

        @Override
        protected void writeWordSeparator() throws IOException {
            lineBuf.append(' ');
            super.writeWordSeparator();
        }

        @Override
        protected void writeLineSeparator() throws IOException {
            flushCurrentLine();
            super.writeLineSeparator();
        }

        @Override
        protected void endPage(PDPage page) throws IOException {
            flushCurrentLine();
            super.endPage(page);
        }

        private void flushCurrentLine() {
            String cleaned = cleanLine(lineBuf.toString());
            if (!cleaned.isEmpty()) {
                float ratio = currentLineY < 0f ? 0.5f : Math.clamp(currentLineY / currentPageHeight, 0f, 1f);
                capturedLines.add(new PositionedLine(cleaned, ratio));
            }
            lineBuf.setLength(0);
            currentLineY = -1f;
        }
    }
}

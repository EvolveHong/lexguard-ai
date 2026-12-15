package com.lexguard.rag.service;

import com.lexguard.rag.client.VisualLayoutParser;
import com.lexguard.rag.config.LexGuardLlmProperties;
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
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.geom.Point2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 法律多格式文档三级漏斗解析引擎（.docx / .pdf / .txt / .md）：
 * 1) DOCX（L1 确定性直取 + 嵌图按需 L3 VLM）：
 *    - 按 {@link XWPFDocument#getBodyElements()} 原文阅读顺序穿插解析段落与原生表格；
 *    - 段落自动过滤 TOC 目录样式与点线页码噪声；
 *    - 原生表格经 {@link HtmlTableFlattener#flattenDocxTable(XWPFTable)} 还原 gridSpan/vMerge 合并单元格并展平为「表头：值」语义行；
 *    - 文档内嵌流程图/截图图片（>= 4KB）在视觉解析器可用时按需提取图表文字说明。
 * 2) PDF（L1 逐页本地预检 + L2/L3 按需视觉版面解析 + Jsoup 跨页表拼接）：
 *    - 纯电子文字页：直接走 PDFBox（按 Y 坐标剔除上下 8% 页眉页脚），0 额外算力成本；
 *    - 命中扫描页 / 含大图图表页 / 含密集表格框线页：单页渲染 PNG 交由可插拔 {@link VisualLayoutParser}（默认百炼 VLM 免部署服务；内网切 Sidecar + 私有 VLM）；
 *    - 全页汇总后经 {@link HtmlTableFlattener#flattenMixedHtmlContent(String)} 完成跨页 HTML 断表缝合与二维展平，再做断行缝合。
 * 3) TXT/MD：统一换行符与空白字符清洗。
 */
@Slf4j
@Component
public class LawDocParser {

    private static final int MIN_DOCX_IMAGE_BYTES = 4096;
    private static final int MIN_PDF_IMAGE_DIM_PX = 120;
    private static final int SCANNED_PAGE_TEXT_THRESHOLD = 60;

    private static final Pattern TOC_DOT_LINE = Pattern.compile(".*(\\.{3,}|…{2,}|·{4,})\\s*\\d+\\s*$");
    private static final Pattern PAGE_NUM_LINE = Pattern.compile("^[-—\\s]*第?\\s*\\d+\\s*页?[-—\\s]*$");
    private static final Pattern STRUCT_HEADING = Pattern.compile(
            "^(第[一二三四五六七八九十百千零〇0-9]+[编章节条]|（[一二三四五六七八九十]+）|\\([一二三四五六七八九十]+\\)|[一二三四五六七八九十]+、|\\d+[.、]|【(表格记录|表格标题|表格内容|图表说明|基本案情|裁判要点|裁判理由|裁判结果|关键词|相关法条|典型意义)】|\\[图表说明])"
    );

    private final VisualLayoutParser visualLayoutParser;
    private final LexGuardLlmProperties llmProperties;

    @Autowired
    public LawDocParser(VisualLayoutParser visualLayoutParser, LexGuardLlmProperties llmProperties) {
        this.visualLayoutParser = visualLayoutParser;
        this.llmProperties = llmProperties;
    }

    /**
     * 便捷无参构造（供离线单元测试直接调用纯本地解析逻辑）。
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
        }, new LexGuardLlmProperties());
    }

    public String parseToCleanText(String filename, InputStream inputStream) throws IOException {
        String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".docx")) {
            return parseDocx(inputStream);
        }
        if (lower.endsWith(".pdf")) {
            return parsePdf(inputStream);
        }
        String raw = new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        return normalizeLines(raw);
    }

    private String parseDocx(InputStream in) throws IOException {
        List<String> lines = new ArrayList<>();
        int visualBudget = Math.max(0, llmProperties.getMaxVisualPagesPerDoc());
        int visualUsed = 0;
        int imageSeq = 0;

        try (XWPFDocument doc = new XWPFDocument(in)) {
            for (IBodyElement element : doc.getBodyElements()) {
                if (element instanceof XWPFParagraph p) {
                    String style = p.getStyle();
                    if (style != null && style.toUpperCase(Locale.ROOT).startsWith("TOC")) {
                        continue;
                    }
                    String text = cleanLine(p.getText());
                    if (isContentLine(text)) {
                        lines.add(text);
                    }
                    if (visualLayoutParser.isAvailable() && visualUsed < visualBudget) {
                        for (XWPFRun run : p.getRuns()) {
                            for (XWPFPicture pic : run.getEmbeddedPictures()) {
                                if (visualUsed >= visualBudget) {
                                    break;
                                }
                                XWPFPictureData data = pic.getPictureData();
                                if (data == null || data.getData() == null || data.getData().length < MIN_DOCX_IMAGE_BYTES) {
                                    continue;
                                }
                                String mime = resolveImageMime(data.suggestFileExtension());
                                if (mime == null) {
                                    continue;
                                }
                                imageSeq++;
                                String parsed = visualLayoutParser.parseImage(
                                        data.getData(), mime, "Word文档内嵌图表#" + imageSeq
                                );
                                if (parsed != null && !parsed.isBlank()) {
                                    visualUsed++;
                                    String flattened = HtmlTableFlattener.flattenMixedHtmlContent(parsed);
                                    appendCleanedLines(lines, flattened);
                                }
                            }
                        }
                    }
                } else if (element instanceof XWPFTable table) {
                    lines.addAll(HtmlTableFlattener.flattenDocxTable(table));
                }
            }
        }
        return String.join("\n", lines);
    }

    private String parsePdf(InputStream in) throws IOException {
        byte[] bytes = in.readAllBytes();
        int maxVisualPages = Math.max(0, llmProperties.getMaxVisualPagesPerDoc());
        int renderDpi = Math.clamp(llmProperties.getVisualRenderDpi(), 96, 300);

        try (PDDocument document = Loader.loadPDF(bytes)) {
            int totalPages = document.getNumberOfPages();
            if (totalPages == 0) {
                return "";
            }
            PDFRenderer renderer = new PDFRenderer(document);
            List<String> pageContents = new ArrayList<>(totalPages);
            int visualPagesUsed = 0;

            for (int pageIndex = 0; pageIndex < totalPages; pageIndex++) {
                String localPageText = extractSinglePdfPageText(document, pageIndex + 1);
                PDPage page = document.getPage(pageIndex);
                PageInspection inspection = inspectPdfPage(page, localPageText);

                String chosenContent = localPageText;
                if (inspection.needsVisual() && visualLayoutParser.isAvailable() && visualPagesUsed < maxVisualPages) {
                    byte[] pngBytes = renderPageToPng(renderer, pageIndex, renderDpi);
                    if (pngBytes.length > 0) {
                        String sceneHint = buildPdfSceneHint(pageIndex + 1, inspection);
                        String visualOut = visualLayoutParser.parseImage(pngBytes, "image/png", sceneHint);
                        if (visualOut != null && !visualOut.isBlank()) {
                            chosenContent = visualOut;
                            visualPagesUsed++;
                            log.info("PDF page {}/{} parsed via visual parser ({})", pageIndex + 1, totalPages, sceneHint);
                        } else {
                            log.warn("PDF page {}/{} visual parse returned empty, fallback to PDFBox text", pageIndex + 1, totalPages);
                        }
                    }
                }
                pageContents.add(chosenContent);
            }

            String joined = String.join("\n" + HtmlTableFlattener.PAGE_BREAK_MARKER + "\n", pageContents);
            String flattened = HtmlTableFlattener.flattenMixedHtmlContent(joined);
            return stitchBrokenLines(flattened);
        }
    }

    private String extractSinglePdfPageText(PDDocument document, int oneBasedPage) throws IOException {
        HeaderFooterFilterStripper stripper = new HeaderFooterFilterStripper();
        stripper.setSortByPosition(true);
        stripper.setStartPage(oneBasedPage);
        stripper.setEndPage(oneBasedPage);
        return stripper.getText(document);
    }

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

    private void appendCleanedLines(List<String> target, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        for (String raw : text.replace("\r\n", "\n").replace("\r", "\n").split("\n")) {
            String s = cleanLine(raw);
            if (isContentLine(s)) {
                target.add(s);
            }
        }
    }

    private String normalizeLines(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String[] arr = raw.replace("\r\n", "\n").replace("\r", "\n").split("\n");
        List<String> cleaned = new ArrayList<>();
        for (String line : arr) {
            String s = cleanLine(line);
            if (isContentLine(s)) {
                cleaned.add(s);
            }
        }
        return String.join("\n", cleaned);
    }

    /**
     * PDF 跨页/硬换行缝合：前一行非终结标点（。；：？！）结尾且下一行不是编/章/条/项号/表格语义行开头时自动拼合。
     */
    String stitchBrokenLines(String raw) {
        String normalized = normalizeLines(raw);
        if (normalized.isEmpty()) {
            return "";
        }
        String[] lines = normalized.split("\n");
        List<String> stitched = new ArrayList<>();
        for (String line : lines) {
            if (stitched.isEmpty()) {
                stitched.add(line);
                continue;
            }
            String prev = stitched.getLast();
            if (canStitchLine(prev)
                    && canStitchLine(line)
                    && !endsWithTerminalPunctuation(prev)
                    && !STRUCT_HEADING.matcher(line).find()
                    && !STRUCT_HEADING.matcher(prev).matches()) {
                stitched.set(stitched.size() - 1, prev + line);
            } else {
                stitched.add(line);
            }
        }
        return String.join("\n", stitched);
    }

    private boolean canStitchLine(String line) {
        return !line.startsWith("【表格") && !line.startsWith("【图表") && !line.startsWith("[图表");
    }

    private boolean endsWithTerminalPunctuation(String line) {
        if (line.isEmpty()) {
            return true;
        }
        char last = line.charAt(line.length() - 1);
        return last == '。' || last == '；' || last == '：' || last == '？' || last == '！'
                || last == ':' || last == ';' || last == '.' || last == '?' || last == '!'
                || last == '”' || last == '」';
    }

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

    private boolean isContentLine(String line) {
        return !line.isEmpty()
                && !TOC_DOT_LINE.matcher(line).matches()
                && !PAGE_NUM_LINE.matcher(line).matches()
                && !"目 录".equals(line)
                && !"目录".equals(line);
    }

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
        boolean needsVisual() {
            return isScanned || hasMeaningfulImage || hasDenseTable;
        }
    }

    /**
     * 轻量级 PDFBox 矢量图元 + 图像预检引擎（单页耗时 &lt; 2ms，不渲染位图）：
     * 一次扫描同时识别大图/扫描图与密集表格框线，精准分流纯电子页与复杂视觉页。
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
            // 忽略整页边框或整页裁剪区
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
            // 非绘制路径（如纯裁剪框 re W n）丢弃，避免纯文字页误判为表格页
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

    private static class HeaderFooterFilterStripper extends PDFTextStripper {
        private float currentPageHeight = 842f;

        HeaderFooterFilterStripper() {
            super();
        }

        @Override
        protected void startPage(PDPage page) throws IOException {
            if (page.getMediaBox() != null) {
                this.currentPageHeight = page.getMediaBox().getHeight();
            }
            super.startPage(page);
        }

        @Override
        protected void writeString(String text, List<TextPosition> textPositions) throws IOException {
            if (textPositions != null && !textPositions.isEmpty()) {
                float y = textPositions.getFirst().getYDirAdj();
                float topCut = currentPageHeight * 0.08f;
                float bottomCut = currentPageHeight * 0.92f;
                if (y < topCut || y > bottomCut) {
                    return;
                }
            }
            super.writeString(text, textPositions);
        }
    }
}

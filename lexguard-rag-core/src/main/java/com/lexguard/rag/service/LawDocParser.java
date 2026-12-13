package com.lexguard.rag.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 法律多格式文档清洗解析器（.docx / .pdf / .txt / .md）：
 * 1) DOCX：跳过目录样式（TOC）与目录点线页码行；
 * 2) PDF：按 TextPosition.getYDirAdj() 剔除页面顶部 8% 页眉与底部 8% 页脚，并对跨页/跨行非终结标点断行自动缝合；
 * 3) TXT/MD：统一换行符与空白字符清洗。
 */
@Component
public class LawDocParser {

    private static final Pattern TOC_DOT_LINE = Pattern.compile(".*(\\.{3,}|…{2,}|·{4,})\\s*\\d+\\s*$");
    private static final Pattern PAGE_NUM_LINE = Pattern.compile("^[-—\\s]*第?\\s*\\d+\\s*页?[-—\\s]*$");
    private static final Pattern STRUCT_HEADING = Pattern.compile(
            "^(第[一二三四五六七八九十百千零〇]+[编章节条]|（[一二三四五六七八九十]+）|\\([一二三四五六七八九十]+\\)|[一二三四五六七八九十]+、|\\d+[.、])"
    );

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
        try (XWPFDocument doc = new XWPFDocument(in)) {
            for (XWPFParagraph p : doc.getParagraphs()) {
                String style = p.getStyle();
                if (style != null && style.toUpperCase(Locale.ROOT).startsWith("TOC")) {
                    continue;
                }
                String text = cleanLine(p.getText());
                if (text.isEmpty() || isNoiseLine(text)) {
                    continue;
                }
                lines.add(text);
            }
        }
        return String.join("\n", lines);
    }

    private String parsePdf(InputStream in) throws IOException {
        byte[] bytes = in.readAllBytes();
        try (PDDocument document = Loader.loadPDF(bytes)) {
            HeaderFooterFilterStripper stripper = new HeaderFooterFilterStripper();
            stripper.setSortByPosition(true);
            String extracted = stripper.getText(document);
            return stitchBrokenLines(extracted);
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
            if (!s.isEmpty() && !isNoiseLine(s)) {
                cleaned.add(s);
            }
        }
        return String.join("\n", cleaned);
    }

    /**
     * PDF 跨页/硬换行缝合：前一行非终结标点（。；：？！）结尾且下一行不是编/章/条/项号开头时自动拼合。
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
            if (!endsWithTerminalPunctuation(prev)
                    && !STRUCT_HEADING.matcher(line).find()
                    && !STRUCT_HEADING.matcher(prev).matches()) {
                stitched.set(stitched.size() - 1, prev + line);
            } else {
                stitched.add(line);
            }
        }
        return String.join("\n", stitched);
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

    private boolean isNoiseLine(String line) {
        return TOC_DOT_LINE.matcher(line).matches()
                || PAGE_NUM_LINE.matcher(line).matches()
                || "目 录".equals(line)
                || "目录".equals(line);
    }

    private static class HeaderFooterFilterStripper extends PDFTextStripper {
        private float currentPageHeight = 842f;

        HeaderFooterFilterStripper() {
            super();
        }

        @Override
        protected void startPage(org.apache.pdfbox.pdmodel.PDPage page) throws IOException {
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

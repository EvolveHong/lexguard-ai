package com.lexguard.rag.service;

import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.Elements;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 确定性表格工程化展平引擎（零 LLM 幻觉）：
 * 1. Word 原生 {@link XWPFTable}：解析 OOXML {@code gridSpan}（横向合并）与 {@code vMerge}（纵向合并，自动向下填充），展开为「表头字段 + 单行记录」自然语言语义块；
 * 2. HTML {@code <table>}（来自 VLM 或内网 MinerU/PP-StructureV3 Sidecar）：基于 Jsoup 自动完成跨页断表拼接（同列数自动缝合并去重重复表头）、
 *    二维网格 {@code rowspan}/{@code colspan} 还原、多级表头合并与自然语言展平，供下游 BM25 + 1024 维向量精准召回。
 */
public final class HtmlTableFlattener {

    /** PDF 逐页拼接时注入的隐藏分页标记，供跨页断表缝合器识别相邻表格跨越的页边界 */
    public static final String PAGE_BREAK_MARKER = "<!--LEXGUARD_PAGE_BREAK-->";
    /** 夹在跨页表格之间的孤立页码噪声行（如“第 2 页”“— 5 —”） */
    private static final Pattern PAGE_NUM_NOISE = Pattern.compile("^[-—\\s]*第?\\s*\\d+\\s*页?[-—\\s]*$");
    /** 快速检测文本中是否包含 HTML 表格标签的预判正则 */
    private static final Pattern TABLE_TAG_PATTERN = Pattern.compile("(?is)<table\\b");

    private HtmlTableFlattener() {
    }

    /**
     * 将 Word 原生 {@link XWPFTable} 解析为二维网格（完整还原 gridSpan 与 vMerge 合并单元格），再展平为语义行。
     */
    public static List<String> flattenDocxTable(XWPFTable table) {
        if (table == null || table.getRows().isEmpty()) {
            return List.of();
        }
        List<List<String>> grid = new ArrayList<>();
        for (XWPFTableRow row : table.getRows()) {
            List<String> rowCells = new ArrayList<>();
            int colCursor = 0; // 当前展开后的真实逻辑列号（受左侧 gridSpan 影响，可能大于物理 cell 下标）
            for (XWPFTableCell cell : row.getTableCells()) {
                CTTcPr tcPr = cell.getCTTc() == null ? null : cell.getCTTc().getTcPr();

                // 1) 解析横向合并列数（gridSpan，默认占 1 列）
                int colSpan = 1;
                if (tcPr != null && tcPr.isSetGridSpan() && tcPr.getGridSpan().getVal() != null) {
                    colSpan = Math.max(1, tcPr.getGridSpan().getVal().intValue());
                }

                // 2) 解析纵向合并延续标记（OOXML 规范：<w:vMerge/> 无 val 或 val="continue" 均表示延续上一行同列内容）
                boolean isVMergeContinue = false;
                if (tcPr != null && tcPr.isSetVMerge()) {
                    STMerge.Enum val = tcPr.getVMerge().getVal();
                    isVMergeContinue = (val == null || val == STMerge.CONTINUE);
                }

                // 3) 展开当前单元格到二维网格：纵向延续格自动向下复制上一行同列文本
                String cellText = extractDocxCellText(cell);
                for (int s = 0; s < colSpan; s++) {
                    String resolved = cellText;
                    if (isVMergeContinue && resolved.isEmpty() && !grid.isEmpty()) {
                        List<String> prevRow = grid.getLast();
                        if (colCursor < prevRow.size()) {
                            resolved = prevRow.get(colCursor);
                        }
                    }
                    rowCells.add(resolved);
                    colCursor++;
                }
            }
            grid.add(rowCells);
        }
        int explicitHeaderRows = 0;
        for (XWPFTableRow row : table.getRows()) {
            if (row.isRepeatHeader()) {
                explicitHeaderRows++;
            } else {
                break;
            }
        }
        return gridToNaturalLanguageLines(grid, explicitHeaderRows > 0 ? explicitHeaderRows : 1);
    }

    /**
     * 将混合了正文、HTML {@code <table>} 与 {@link #PAGE_BREAK_MARKER} 的视觉/Sidecar 解析结果，
     * 先执行跨页表格拼接，再把所有 HTML 表格确定性展平为自然语言语义行。
     */
    public static String flattenMixedHtmlContent(String rawContent) {
        if (rawContent == null || rawContent.isBlank()) {
            return "";
        }
        if (!TABLE_TAG_PATTERN.matcher(rawContent).find()) {
            return rawContent.replace(PAGE_BREAK_MARKER, "\n").trim();
        }

        Document doc = Jsoup.parseBodyFragment(rawContent);
        List<Block> blocks = new ArrayList<>();
        collectTopLevelBlocks(doc.body(), blocks);

        // 跨页表格拼接：相邻两张同列数表格（中间仅隔空白/页码/PAGE_BREAK）自动缝合
        List<Block> stitched = new ArrayList<>();
        for (Block block : blocks) {
            if (block instanceof TableBlock curr && !stitched.isEmpty() && stitched.getLast() instanceof TableBlock prev) {
                if (canMergeTables(prev, curr)) {
                    mergeInto(prev, curr);
                    continue;
                }
            }
            if (block instanceof TextBlock(String text) && isIgnorableBetweenTables(text)) {
                // 仅夹在两表之间的空白/页码忽略，不中断跨页表缝合；普通文本保留
                continue;
            }
            stitched.add(block);
        }

        List<String> outputLines = new ArrayList<>();
        for (Block block : stitched) {
            switch (block) {
                case TextBlock(String text) -> {
                    for (String line : text.replace("\r\n", "\n").replace("\r", "\n").split("\n")) {
                        String cleaned = cleanCell(line);
                        if (!cleaned.isEmpty()) {
                            outputLines.add(cleaned);
                        }
                    }
                }
                case TableBlock tb -> outputLines.addAll(gridToNaturalLanguageLines(tb.grid(), tb.headerRowCount()));
            }
        }
        return String.join("\n", outputLines);
    }

    /**
     * 将单张 HTML {@code <table>} 解析为二维网格，自动向下与向右填充 {@code rowspan}/{@code colspan}。
     */
    static ParsedTable parseHtmlTable(Element tableEl) {
        Elements trList = tableEl.select("tr");
        if (trList.isEmpty()) {
            return new ParsedTable(List.of(), 0, false);
        }

        List<List<String>> grid = new ArrayList<>();
        // activeRowSpans 记录尚未消费完的纵向合并格：key = 逻辑列号，value = (要延续的文本, 剩余向下跨行数)
        Map<Integer, SpanCarry> activeRowSpans = new HashMap<>();
        int explicitHeaderRows = 0;
        boolean sawBodyRow = false;
        boolean hasExplicitThead = !tableEl.select("thead tr").isEmpty();

        for (Element tr : trList) {
            // 位于 <thead> 内或整行均为 <th> 的顶部行视为显式表头（支持 2 级以上多级嵌套表头）
            boolean inThead = tr.parent() != null && "thead".equalsIgnoreCase(tr.parent().tagName());
            Elements cells = tr.select("> th, > td");
            boolean allTh = !cells.isEmpty() && cells.stream().allMatch(c -> "th".equalsIgnoreCase(c.tagName()));
            if (!sawBodyRow && (inThead || allTh)) {
                explicitHeaderRows++;
            } else {
                sawBodyRow = true;
            }

            List<String> row = new ArrayList<>();
            int col = 0;

            for (Element cell : cells) {
                // 若当前列被上方 rowspan 占据，先消耗延续值并右移列游标
                while (activeRowSpans.containsKey(col)) {
                    row.add(consumeCarry(activeRowSpans, col));
                    col++;
                }
                int rowSpan = parseSpan(cell.attr("rowspan"));
                int colSpan = parseSpan(cell.attr("colspan"));
                String val = cleanCell(cell.text());

                // 横向铺开 colspan，同时把跨行单元格登记到 activeRowSpans 供后续行自动填充
                for (int cs = 0; cs < colSpan; cs++) {
                    row.add(val);
                    if (rowSpan > 1) {
                        activeRowSpans.put(col, new SpanCarry(val, rowSpan - 1));
                    }
                    col++;
                }
            }

            // 行尾若仍有上方 rowspan 延续列，补齐
            int maxCarryCol = activeRowSpans.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1);
            while (col <= maxCarryCol) {
                if (activeRowSpans.containsKey(col)) {
                    row.add(consumeCarry(activeRowSpans, col));
                } else {
                    row.add("");
                }
                col++;
            }

            grid.add(row);
        }

        int headerCount = explicitHeaderRows > 0 ? explicitHeaderRows : 1;
        boolean hasExplicitHeader = hasExplicitThead || explicitHeaderRows > 0;
        return new ParsedTable(normalizeGrid(grid), headerCount, hasExplicitHeader);
    }

    /**
     * 将标准化二维表格矩阵展开为「表头字段：值」自然语言语义行（支持标题横幅行与多级合并表头）。
     */
    static List<String> gridToNaturalLanguageLines(List<List<String>> rawGrid, int hintHeaderRows) {
        List<List<String>> grid = normalizeGrid(rawGrid).stream()
                .filter(row -> row.stream().anyMatch(c -> !c.isEmpty()))
                .toList();
        if (grid.isEmpty()) {
            return List.of();
        }
        int maxCols = grid.getFirst().size();
        if (grid.size() == 1) {
            Set<String> unique = new LinkedHashSet<>();
            for (String cell : grid.getFirst()) {
                if (!cell.isEmpty()) {
                    unique.add(cell);
                }
            }
            return unique.isEmpty() ? List.of() : List.of("【表格内容】" + String.join(" | ", unique));
        }

        List<String> out = new ArrayList<>();
        int startIdx = 0;

        // 首行整行横向合并（所有列内容相同）且后面还有至少 2 行时，视为表题横幅
        if (maxCols >= 2 && grid.size() >= 3 && isBannerRow(grid.getFirst())) {
            out.add("【表格标题】" + grid.getFirst().getFirst());
            startIdx = 1;
        }

        int headerRowCount = Math.clamp(hintHeaderRows, 1, Math.max(1, grid.size() - startIdx - 1));
        List<String> headers = buildCompositeHeaders(grid, startIdx, headerRowCount, maxCols);

        for (int r = startIdx + headerRowCount; r < grid.size(); r++) {
            List<String> row = grid.get(r);
            List<String> pairs = new ArrayList<>();
            String lastPair = null;
            for (int c = 0; c < maxCols; c++) {
                String val = row.get(c);
                if (val.isEmpty()) {
                    continue;
                }
                String h = c < headers.size() ? headers.get(c) : "";
                String pair = h.isEmpty() ? val : (h + "：" + val);
                if (!pair.equals(lastPair)) {
                    pairs.add(pair);
                    lastPair = pair;
                }
            }
            if (!pairs.isEmpty()) {
                out.add("【表格记录】" + String.join(" | ", pairs));
            }
        }
        return out;
    }

    /**
     * 沿列方向自顶向下拼接多级合并表头（自动去除上下相邻重复的跨行父表头），生成如“处罚标准-拘留”的组合字段名。
     */
    private static List<String> buildCompositeHeaders(List<List<String>> grid, int startIdx, int headerRowCount, int maxCols) {
        List<String> headers = new ArrayList<>(maxCols);
        for (int c = 0; c < maxCols; c++) {
            List<String> parts = new ArrayList<>();
            for (int hr = 0; hr < headerRowCount && (startIdx + hr) < grid.size(); hr++) {
                String token = grid.get(startIdx + hr).get(c);
                if (!token.isEmpty() && (parts.isEmpty() || !parts.getLast().equals(token))) {
                    parts.add(token);
                }
            }
            headers.add(String.join("-", parts));
        }
        return headers;
    }

    /** 判断某行是否整行横向合并为同一非空文本（通常代表位于表头之上的表题横幅行） */
    private static boolean isBannerRow(List<String> row) {
        String first = row.getFirst();
        if (first.isEmpty()) {
            return false;
        }
        for (String cell : row) {
            if (!first.equals(cell)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 判定两张相邻表格是否满足跨页断表拼接条件：
     * 至少 2 列且列数严格一致，同时续表要么重复了主表首行表头，要么无独立 {@code <thead>}（属于无表头续行）。
     */
    private static boolean canMergeTables(TableBlock prev, TableBlock curr) {
        if (prev.grid().isEmpty() || curr.grid().isEmpty()) {
            return false;
        }
        int prevCols = prev.grid().getFirst().size();
        int currCols = curr.grid().getFirst().size();
        if (prevCols < 2 || prevCols != currCols) {
            return false;
        }
        // 要么续表首行与主表表头完全一致（跨页重复表头），要么续表没有独立 thead（直接续行）
        return rowsEqual(prev.grid().getFirst(), curr.grid().getFirst()) || !curr.hasExplicitThead();
    }

    /**
     * 将跨页续表 {@code curr} 合并到主表 {@code prev} 末尾：若续表顶部完整重复了主表的多级表头则自动跳过防重复输出。
     */
    private static void mergeInto(TableBlock prev, TableBlock curr) {
        int startRow = 0;
        int prevHeaderRows = Math.min(prev.headerRowCount(), prev.grid().size());
        if (prevHeaderRows > 0 && curr.grid().size() >= prevHeaderRows) {
            boolean repeatedHeader = true;
            for (int i = 0; i < prevHeaderRows; i++) {
                if (!rowsEqual(prev.grid().get(i), curr.grid().get(i))) {
                    repeatedHeader = false;
                    break;
                }
            }
            if (repeatedHeader) {
                startRow = prevHeaderRows;
            }
        }
        for (int r = startRow; r < curr.grid().size(); r++) {
            prev.grid().add(new ArrayList<>(curr.grid().get(r)));
        }
    }

    /** 逐列比对两行标准化单元格文本是否完全一致 */
    private static boolean rowsEqual(List<String> a, List<String> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).equals(b.get(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 按文档原始顺序递归遍历 Jsoup DOM 容器节点，提取交替排列的普通文本块（{@link TextBlock}）与表格块（{@link TableBlock}）。
     */
    private static void collectTopLevelBlocks(Element container, List<Block> blocks) {
        for (Node node : container.childNodes()) {
            switch (node) {
                case TextNode tn -> {
                    String text = tn.getWholeText();
                    if (!text.isBlank()) {
                        blocks.add(new TextBlock(text));
                    }
                }
                case Element el -> {
                    String tag = el.tagName().toLowerCase();
                    if ("table".equals(tag)) {
                        ParsedTable pt = parseHtmlTable(el);
                        if (!pt.grid().isEmpty()) {
                            blocks.add(new TableBlock(new ArrayList<>(pt.grid()), pt.headerRowCount(), pt.hasExplicitThead()));
                        }
                    } else if (!el.select("table").isEmpty()) {
                        collectTopLevelBlocks(el, blocks);
                    } else {
                        String text = el.wholeText();
                        if (!text.isBlank()) {
                            blocks.add(new TextBlock(text));
                        }
                    }
                }
                default -> {
                }
            }
        }
    }

    /** 判断夹在两表之间的文本是否仅为空白或孤立页码噪声（可安全忽略以维持跨页续表相邻性） */
    private static boolean isIgnorableBetweenTables(String text) {
        String trimmed = cleanCell(text);
        return trimmed.isEmpty() || PAGE_NUM_NOISE.matcher(trimmed).matches();
    }

    /** 消费指定逻辑列的纵向跨行延续值，并将剩余跨行数减一（归零时移除） */
    private static String consumeCarry(Map<Integer, SpanCarry> carries, int col) {
        SpanCarry carry = carries.get(col);
        if (carry.remaining() <= 1) {
            carries.remove(col);
        } else {
            carries.put(col, new SpanCarry(carry.value(), carry.remaining() - 1));
        }
        return carry.value();
    }

    /** 将不等宽的原始行列表按最大列数右侧补齐空串并清洗每个单元格，输出标准矩形二维网格 */
    private static List<List<String>> normalizeGrid(List<List<String>> grid) {
        int maxCols = grid.stream().mapToInt(List::size).max().orElse(0);
        List<List<String>> normalized = new ArrayList<>(grid.size());
        for (List<String> row : grid) {
            List<String> padded = new ArrayList<>(maxCols);
            for (int c = 0; c < maxCols; c++) {
                padded.add(c < row.size() ? cleanCell(row.get(c)) : "");
            }
            normalized.add(padded);
        }
        return normalized;
    }

    /** 提取单个 Word 表格单元格内全部非空段落，以中文分号拼接保留多段层级信息 */
    private static String extractDocxCellText(XWPFTableCell cell) {
        List<String> parts = new ArrayList<>();
        for (XWPFParagraph p : cell.getParagraphs()) {
            String s = cleanCell(p.getText());
            if (!s.isEmpty()) {
                parts.add(s);
            }
        }
        return String.join("；", parts);
    }

    /** 解析 HTML {@code rowspan} / {@code colspan} 属性值（缺失或非法时安全回退为 1） */
    private static int parseSpan(String attr) {
        if (attr == null || attr.isBlank()) {
            return 1;
        }
        try {
            return Math.max(1, Integer.parseInt(attr.trim()));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    /** 清洗单元格/文本行中的不间断空格、全角空格、零宽字符、BOM 及连续空白 */
    private static String cleanCell(String s) {
        if (s == null) {
            return "";
        }
        return s.replace('\u00A0', ' ')
                .replace("\u3000", " ")
                .replace("\u200B", "")
                .replace("\uFEFF", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /** HTML {@code rowspan} 向下延续状态（承载文本与剩余待填充行数） */
    private record SpanCarry(String value, int remaining) {
    }

    /** 单张 HTML 表格解析中间结果（矩形网格、表头行数及是否含显式 thead/th 表头） */
    record ParsedTable(List<List<String>> grid, int headerRowCount, boolean hasExplicitThead) {
    }

    /** 文档顶层顺序块密封接口（区分普通正文与结构化表格） */
    private sealed interface Block permits TextBlock, TableBlock {
    }

    /** 普通文本块 */
    private record TextBlock(String text) implements Block {
    }

    /** 可变网格表格块（支持与后续跨页续表原地缝合） */
    private record TableBlock(List<List<String>> grid, int headerRowCount, boolean hasExplicitThead) implements Block {
    }
}

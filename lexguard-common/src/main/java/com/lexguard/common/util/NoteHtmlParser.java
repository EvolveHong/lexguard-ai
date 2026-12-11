package com.lexguard.common.util;

import com.lexguard.common.model.NoteQaVo;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 笔录富文本段落唯一权威归一化解析器（Single Source of Truth）。
 * 规则：
 * 1) 优先提取 segment_id，缺失兜底 p_id，再兜底 SEG_{seqNo}；
 * 2) 剥离 <script>/<style>/HTML 注释，保留可见正文文本；
 * 3) <br> 转为换行符 \n，自动解码 &nbsp;/&amp;/&lt; 等 HTML 实体；
 * 4) 保留完整字符流（含“问：/答：”）并计算 plainHash，作为全链路 offset 高亮定位基准；
 * 5) 根据 class（question/answer）或文本前缀推断 qaRole（Q / A / U）。
 */
public final class NoteHtmlParser {

    private NoteHtmlParser() {
    }

    public static List<NoteQaVo> parseSegments(List<String> rawHtmlSegments) {
        List<NoteQaVo> result = new ArrayList<>();
        if (rawHtmlSegments == null || rawHtmlSegments.isEmpty()) {
            return result;
        }
        int seqNo = 0;
        for (String rawHtml : rawHtmlSegments) {
            if (rawHtml == null || rawHtml.isBlank()) {
                continue;
            }
            Document doc = Jsoup.parseBodyFragment(rawHtml);
            doc.select("script,style").remove();

            Element container = doc.body().children().first();
            String qaId = extractQaId(container, seqNo);
            String dataTime = container != null ? container.attr("data-time") : "";
            String cssClass = container != null ? container.attr("class") : "";

            String plainText = extractCleanText(container != null ? container : doc.body());
            if (plainText.isBlank()) {
                continue;
            }
            String qaRole = resolveRole(cssClass, plainText);
            result.add(NoteQaVo.builder()
                    .qaId(qaId)
                    .seqNo(seqNo)
                    .qaRole(qaRole)
                    .plainText(plainText)
                    .plainHash(PiiMaskUtil.md5Hex(plainText))
                    .dataTime(dataTime)
                    .build());
            seqNo++;
        }
        return result;
    }

    private static String extractQaId(Element el, int seqNo) {
        if (el != null) {
            String segId = el.attr("segment_id");
            if (!segId.isBlank()) {
                return segId.trim();
            }
            String pId = el.attr("p_id");
            if (!pId.isBlank()) {
                return pId.trim();
            }
            String id = el.attr("id");
            if (!id.isBlank()) {
                return id.trim();
            }
        }
        return "SEG_" + seqNo;
    }

    private static String extractCleanText(Element root) {
        StringBuilder sb = new StringBuilder();
        appendNodeText(root, sb);
        // 将 HTML 非断行空格 \u00A0 统一规整为普通半角空格，剔除零宽字符
        return sb.toString()
                .replace('\u00A0', ' ')
                .replace("\u200B", "")
                .replace("\uFEFF", "")
                .trim();
    }

    private static void appendNodeText(Node node, StringBuilder sb) {
        if (node instanceof TextNode textNode) {
            sb.append(textNode.getWholeText());
            return;
        }
        if (node instanceof Element el) {
            if ("br".equalsIgnoreCase(el.tagName())) {
                sb.append('\n');
                return;
            }
            for (Node child : el.childNodes()) {
                appendNodeText(child, sb);
            }
        }
    }

    private static String resolveRole(String cssClass, String plainText) {
        String lower = cssClass == null ? "" : cssClass.toLowerCase();
        if (lower.contains("question") || plainText.startsWith("问：") || plainText.startsWith("问:")) {
            return "Q";
        }
        if (lower.contains("answer") || plainText.startsWith("答：") || plainText.startsWith("答:")) {
            return "A";
        }
        return "U";
    }
}

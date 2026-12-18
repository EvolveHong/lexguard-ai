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
 * 笔录富文本 HTML 段落唯一权威归一化解析器（Single Source of Truth）。
 * <p>
 * 架构定位：置于 {@code lexguard-common} 供 {@code ai-server}（审讯质检与偏移重定位）及 {@code biz-server}（ES 投影）
 * 共享同一清洗算法，确保全链路产出的 {@link NoteQaVo#getPlainText()} 逐字符一致，杜绝前端问题高亮偏移错位。
 * <p>
 * 归一化规则：
 * <ol>
 *   <li>段落 ID 提取优先级：{@code segment_id} -> {@code p_id} -> {@code id} -> 兜底 {@code SEG_{seqNo}}；</li>
 *   <li>剥离 {@code <script>}/{@code <style>}/HTML 注释，仅保留用户可见正文文本，防范富文本注入干扰；</li>
 *   <li>{@code <br>} 显式转为换行符 {@code \n}，由 Jsoup 自动解码 {@code &nbsp;/&amp;/&lt;} 等 HTML 实体，并将不换行空格转为普通空格；</li>
 *   <li>完整保留字符流（含“问：/答：”前缀）并计算 {@code plainHash}，作为全链路 offset 高亮定位基准；</li>
 *   <li>综合 CSS {@code class}（question/answer）与文本前缀推断发言角色 {@code qaRole}（Q / A / U）。</li>
 * </ol>
 */
public final class NoteHtmlParser {

    private NoteHtmlParser() {
    }

    /**
     * 将笔录富文本 HTML 段落集合清洗并转换为有序问答行列表。
     *
     * @param rawHtmlSegments 原始 HTML 段落列表（每项通常对应一个 {@code <p>} 问答块）
     * @return 清洗后的有效问答行列表（纯空白段落会被跳过，{@code seqNo} 按有效行连续编号）
     */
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
            // 1. 按 HTML 片段模式解析并立即移除 <script>/<style> 节点，防止不可见脚本或样式内容污染正文
            Document doc = Jsoup.parseBodyFragment(rawHtml);
            doc.select("script,style").remove();

            // 2. 定位首层容器元素（通常为 <p>），提取段落 ID、录制时间与样式类名等元数据
            Element container = doc.body().children().first();
            String qaId = extractQaId(container, seqNo);
            String dataTime = container != null ? container.attr("data-time") : "";
            String cssClass = container != null ? container.attr("class") : "";

            // 3. 递归抽取可见纯文本并规整特殊空白；若剥离标签后无实质正文则跳过，不占用有效行号
            String plainText = extractCleanText(container != null ? container : doc.body());
            if (plainText.isBlank()) {
                continue;
            }
            // 4. 判定问/答/未知角色，计算 MD5 文本指纹，组装标准化问答行对象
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

    /**
     * 按兼容优先级提取段落唯一标识：{@code segment_id} > {@code p_id} > {@code id} > 兜底 {@code SEG_{seqNo}}。
     * 适配不同历史版本笔录编辑器的属性命名差异。
     */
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

    /**
     * 从指定根元素抽取清洗后的纯文本。
     * <p>
     * 为什么不直接调用 {@code root.text()}：Jsoup 的 {@code text()} 会把连续空白折叠并抹除 {@code <br>} 换行边界，
     * 而逐节点遍历配合 {@code TextNode#getWholeText()} 能精确保留文本结构与换行符，保证偏移量稳定可复现。
     */
    private static String extractCleanText(Element root) {
        StringBuilder sb = new StringBuilder();
        appendNodeText(root, sb);
        // 将 HTML 非断行空格 \u00A0（&nbsp; 解码结果）统一规整为普通半角空格，剔除复制粘贴常带入的零宽字符与 BOM
        return sb.toString()
                .replace('\u00A0', ' ')
                .replace("\u200B", "")
                .replace("\uFEFF", "")
                .trim();
    }

    /**
     * 深度优先遍历 DOM 子节点收集可见文本：
     * - {@link TextNode}：保留完整解码文本；
     * - {@link Element}：遇到 {@code <br>} 写入换行符 {@code \n}，其余内联标签（如 {@code <b>/<span>}）递归展平；
     * - 其他节点（如 HTML 注释节点 {@code Comment}）：直接忽略不输出。
     */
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

    /**
     * 推断笔录段落发言角色：优先识别编辑器标注的 CSS class，缺失时回退根据全/半角“问：/答：”前缀判定。
     *
     * @return {@code Q}=提问，{@code A}=回答，{@code U}=未识别/程序说明行
     */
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

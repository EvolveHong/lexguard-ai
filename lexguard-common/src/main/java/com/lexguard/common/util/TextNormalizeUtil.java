package com.lexguard.common.util;

import net.sourceforge.pinyin4j.PinyinHelper;
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType;
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat;
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType;
import org.apache.commons.text.similarity.JaroWinklerSimilarity;
import org.apache.commons.text.similarity.LevenshteinDistance;

/**
 * 文本归一化（附带精确原始字符下标映射）、无声调汉语拼音转换与字符串相似度计算工具。
 * <p>
 * 支撑全平台三大核心定位与对齐算法：
 * <ul>
 *   <li><b>L1.5 归一化精确重定位</b>（{@code ai-server}）：当大模型返回的引文与原文仅存在空格或全/半角标点差异时，
 *       在归一化串中定位后通过 {@link NormalizedText#origIndexMap()} 反推原 {@code plainText} 的精确起止下标；</li>
 *   <li><b>L2 滑窗编辑距离重定位</b>（{@code ai-server}）：在笔录窗口内利用 {@link #levenshteinSimilarity(String, String)} 容错找回偏移；</li>
 *   <li><b>Neo4j 实体 L3 疑似对齐</b>（{@code biz-server}）：利用 {@link #toPinyin(String)} 识别同音异形人名（如“李明”与“李铭”）
 *       并结合 {@link #jaroWinkler(String, String)} 计算疑似同一实体相似度。</li>
 * </ul>
 */
public final class TextNormalizeUtil {

    /** Jaro-Winkler 相似度计算器（对前缀一致的短人名/地名更敏感，线程安全可复用） */
    private static final JaroWinklerSimilarity JW = new JaroWinklerSimilarity();
    /** Levenshtein 编辑距离计算器（线程安全可复用） */
    private static final LevenshteinDistance LEVENSHTEIN = LevenshteinDistance.getDefaultInstance();
    /** 汉语拼音输出格式：全小写、不带声调（用于同音实体模糊对齐） */
    private static final HanyuPinyinOutputFormat PINYIN_FORMAT = new HanyuPinyinOutputFormat();

    static {
        PINYIN_FORMAT.setCaseType(HanyuPinyinCaseType.LOWERCASE);
        PINYIN_FORMAT.setToneType(HanyuPinyinToneType.WITHOUT_TONE);
    }

    private TextNormalizeUtil() {
    }

    /**
     * 归一化文本及其原始下标映射结果。
     * <p>
     * 映射不变式：{@code origIndexMap.length == normalized.length()}，且 {@code origIndexMap[k]} 表示
     * {@code normalized.charAt(k)} 在原始字符串中的字符下标。若在归一化串中命中半开区间 {@code [normStart, normEnd)}，
     * 对应原字符串的精确切片为 {@code raw.substring(origIndexMap[normStart], origIndexMap[normEnd - 1] + 1)}。
     *
     * @param normalized   剔除空白并完成全角转半角后的紧凑文本
     * @param origIndexMap 归一化字符下标到原始字符串下标的映射数组
     */
    public record NormalizedText(String normalized, int[] origIndexMap) {
    }

    /**
     * 去除所有可忽略空白符（含半角空格、全角空格、{@code &nbsp;} 及零宽字符）并将全角 ASCII 转为半角，
     * 同时记录每个保留字符对应的原始字符串下标，以支持匹配结果无损回映至原笔录高亮区间。
     *
     * @param raw 原始笔录文本
     * @return 归一化紧凑文本及对应原下标映射数组
     */
    public static NormalizedText normalizeWithMapping(String raw) {
        if (raw == null || raw.isEmpty()) {
            return new NormalizedText("", new int[0]);
        }
        // 1. 预分配最大容量（归一化后长度必然 <= raw.length()），避免动态扩容开销
        StringBuilder sb = new StringBuilder(raw.length());
        int[] indexMap = new int[raw.length()];
        int pos = 0;
        // 2. 单趟扫描：跳过所有空白/零宽字符，全角 ASCII 转半角，并同步记录当前字符在 raw 中的原始下标 i
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (isIgnorableSpace(c)) {
                continue;
            }
            char norm = toHalfWidth(c);
            sb.append(norm);
            indexMap[pos++] = i;
        }
        // 3. 按实际保留字符数 pos 裁剪映射数组，确保 origIndexMap.length 与 normalized.length() 严格一致
        int[] trimmedMap = new int[pos];
        System.arraycopy(indexMap, 0, trimmedMap, 0, pos);
        return new NormalizedText(sb.toString(), trimmedMap);
    }

    /**
     * 仅返回归一化后的紧凑字符串（无需回映原下标的纯文本比对场景快捷方法）。
     *
     * @param raw 原始文本
     * @return 剔除空白并完成全角转半角后的字符串
     */
    public static String normalizeCompact(String raw) {
        return normalizeWithMapping(raw).normalized();
    }

    /**
     * 将中文文本转换为连续无声调小写拼音（供实体同音消歧与模糊检索，如“李明”与“李铭”均转为 {@code liming}）。
     * <p>
     * 处理规则：跳过空白符；汉字多音字默认取最常用首读音 {@code arr[0]}；非汉字字符（数字、英文字母等）保留小写原字符。
     *
     * @param text 原始人名或实体名称
     * @return 无空格、无声调的小写拼音串
     */
    public static String toPinyin(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (char c : text.trim().toCharArray()) {
            if (Character.isWhitespace(c)) {
                continue;
            }
            try {
                String[] arr = PinyinHelper.toHanyuPinyinStringArray(c, PINYIN_FORMAT);
                if (arr != null && arr.length > 0) {
                    // 多音字取首位常见读音，保证同一实体的拼音归并结果确定且稳定
                    sb.append(arr[0]);
                } else {
                    sb.append(Character.toLowerCase(c));
                }
            } catch (Exception e) {
                // 个别生僻字或特殊符号转换失败时降级保留小写原字符，避免中断主流程
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    /**
     * 计算两个字符串的 Jaro-Winkler 相似度（取值范围 {@code [0.0, 1.0]}，越大越相似）。
     * 适用于涉案人姓名、绰号等短字符串的前缀敏感相似度判定。
     */
    public static double jaroWinkler(String a, String b) {
        if (a == null || b == null) {
            return 0.0;
        }
        return JW.apply(a, b);
    }

    /**
     * 计算基于 Levenshtein 编辑距离的归一化相似度：{@code 1.0 - editDistance / max(len(a), len(b))}。
     * <ul>
     *   <li>任一入参为 {@code null} 时返回 {@code 0.0}；</li>
     *   <li>两者均为空串时视为完全一致，返回 {@code 1.0}（避免 0/0 除零）。</li>
     * </ul>
     */
    public static double levenshteinSimilarity(String a, String b) {
        if (a == null || b == null) {
            return 0.0;
        }
        int maxLen = Math.max(a.length(), b.length());
        if (maxLen == 0) {
            return 1.0;
        }
        int dist = LEVENSHTEIN.apply(a, b);
        return 1.0 - ((double) dist / maxLen);
    }

    /**
     * 判定字符是否属于归一化时应忽略的空白或不可见控制符：
     * 包含常规空白符、HTML 不换行空格({@code \u00A0})、中文全角空格({@code \u3000})、零宽空格({@code \u200B})与 UTF-8 BOM({@code \uFEFF})。
     */
    private static boolean isIgnorableSpace(char c) {
        return Character.isWhitespace(c)
                || c == '\u00A0'
                || c == '\u3000'
                || c == '\u200B'
                || c == '\uFEFF';
    }

    /**
     * 将全角 ASCII 字符区间（{@code '！' 0xFF01} ~ {@code '～' 0xFF5E}）转换为对应半角字符（Unicode 码点固定偏移 65248），
     * 例如全角冒号 {@code '：'} 转为半角 {@code ':'}，其余中文字符与标点保持原样。
     */
    private static char toHalfWidth(char c) {
        if (c >= '！' && c <= '～') {
            return (char) (c - 65248);
        }
        return c;
    }
}

package com.lexguard.common.util;

import net.sourceforge.pinyin4j.PinyinHelper;
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType;
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat;
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType;
import org.apache.commons.text.similarity.JaroWinklerSimilarity;
import org.apache.commons.text.similarity.LevenshteinDistance;

/**
 * 文本归一化（带精确原下标映射）、拼音转换与相似度计算工具。
 * 支撑 L1.5 归一化重定位、L2 滑窗编辑距离重定位、以及 Neo4j 实体 L3 拼音/JW 疑似对齐。
 */
public final class TextNormalizeUtil {

    private static final JaroWinklerSimilarity JW = new JaroWinklerSimilarity();
    private static final LevenshteinDistance LEVENSHTEIN = LevenshteinDistance.getDefaultInstance();
    private static final HanyuPinyinOutputFormat PINYIN_FORMAT = new HanyuPinyinOutputFormat();

    static {
        PINYIN_FORMAT.setCaseType(HanyuPinyinCaseType.LOWERCASE);
        PINYIN_FORMAT.setToneType(HanyuPinyinToneType.WITHOUT_TONE);
    }

    private TextNormalizeUtil() {
    }

    public record NormalizedText(String normalized, int[] origIndexMap) {
    }

    /**
     * 去除所有空白符（含全角空格/零宽字符）并将全角 ASCII 转为半角，同时保留每个归一化字符对应的原始字符串下标。
     */
    public static NormalizedText normalizeWithMapping(String raw) {
        if (raw == null || raw.isEmpty()) {
            return new NormalizedText("", new int[0]);
        }
        StringBuilder sb = new StringBuilder(raw.length());
        int[] indexMap = new int[raw.length()];
        int pos = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (isIgnorableSpace(c)) {
                continue;
            }
            char norm = toHalfWidth(c);
            sb.append(norm);
            indexMap[pos++] = i;
        }
        int[] trimmedMap = new int[pos];
        System.arraycopy(indexMap, 0, trimmedMap, 0, pos);
        return new NormalizedText(sb.toString(), trimmedMap);
    }

    public static String normalizeCompact(String raw) {
        return normalizeWithMapping(raw).normalized();
    }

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
                    sb.append(arr[0]);
                } else {
                    sb.append(Character.toLowerCase(c));
                }
            } catch (Exception e) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    public static double jaroWinkler(String a, String b) {
        if (a == null || b == null) {
            return 0.0;
        }
        return JW.apply(a, b);
    }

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

    private static boolean isIgnorableSpace(char c) {
        return Character.isWhitespace(c)
                || c == '\u00A0'
                || c == '\u3000'
                || c == '\u200B'
                || c == '\uFEFF';
    }

    private static char toHalfWidth(char c) {
        if (c >= '！' && c <= '～') {
            return (char) (c - 65248);
        }
        return c;
    }
}

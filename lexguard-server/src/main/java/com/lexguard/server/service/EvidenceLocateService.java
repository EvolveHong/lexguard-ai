package com.lexguard.server.service;

import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.util.TextNormalizeUtil;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 服务端三级原文证据重定位引擎（绝不采信大模型输出的字符 offset）：
 * - L1（EXACT）：在模型指定 qaId 行内精确 indexOf(quote)；
 * - L1.5（NORMALIZED）：去空白 + 全角转半角归一化匹配，按 origIndexMap 精确还原回原文 [startOffset, endOffset]；
 * - L2（SLIDING_EDIT_DIST）：跨全篇所有行按 [0.8*len, 1.2*len] 滑窗 Levenshtein 相似度 >= 0.85 兜底，可自动纠错被模型标错的 qaId；
 * - L3（FALLBACK_LINE）：兜底定位到行首 [0, 0] 并标记 locateFlg = 0。
 */
@Component
public class EvidenceLocateService {

    private static final double L2_SIMILARITY_THRESHOLD = 0.85;

    public record LocateResult(String qaId, int startOffset, int endOffset, int locateFlg, String level) {
    }

    public LocateResult locate(String hintQaId, String quote, List<NoteQaVo> allLines) {
        if (allLines == null || allLines.isEmpty()) {
            return new LocateResult(hintQaId == null ? "" : hintQaId, 0, 0, 0, "L3_EMPTY");
        }
        Map<String, NoteQaVo> byId = allLines.stream()
                .collect(Collectors.toMap(NoteQaVo::getQaId, Function.identity(), (a, b) -> a));

        if (quote == null || quote.isBlank()) {
            String safeId = byId.containsKey(hintQaId) ? hintQaId : allLines.getFirst().getQaId();
            return new LocateResult(safeId, 0, 0, 0, "L3_NO_QUOTE");
        }

        // L1: 指定行精确匹配
        NoteQaVo hintLine = hintQaId == null ? null : byId.get(hintQaId);
        if (hintLine != null) {
            int idx = hintLine.getPlainText().indexOf(quote);
            if (idx >= 0) {
                return new LocateResult(hintLine.getQaId(), idx, idx + quote.length(), 1, "L1_EXACT");
            }
            // L1.5: 指定行归一化匹配 + 索引映射还原
            LocateResult normRes = locateNormalized(hintLine, quote);
            if (normRes != null) {
                return normRes;
            }
        }

        // 跨行精确 + 归一化快速扫描（模型常把 qaId 标错一行）
        for (NoteQaVo line : allLines) {
            if (hintLine != null && line.getQaId().equals(hintLine.getQaId())) {
                continue;
            }
            int idx = line.getPlainText().indexOf(quote);
            if (idx >= 0) {
                return new LocateResult(line.getQaId(), idx, idx + quote.length(), 1, "L1_CROSS_LINE");
            }
            LocateResult normRes = locateNormalized(line, quote);
            if (normRes != null) {
                return new LocateResult(normRes.qaId(), normRes.startOffset(), normRes.endOffset(), 1, "L1_5_CROSS_LINE");
            }
        }

        // L2: 全篇滑窗编辑距离（相似度 >= 0.85 取最高分）
        String normQuote = TextNormalizeUtil.normalizeCompact(quote);
        if (normQuote.length() >= 3) {
            double bestSim = 0.0;
            LocateResult best = null;
            int minWin = Math.max(2, (int) Math.floor(normQuote.length() * 0.8));
            int maxWin = (int) Math.ceil(normQuote.length() * 1.2);

            for (NoteQaVo line : allLines) {
                TextNormalizeUtil.NormalizedText nt = TextNormalizeUtil.normalizeWithMapping(line.getPlainText());
                String normText = nt.normalized();
                int[] map = nt.origIndexMap();
                if (normText.length() < minWin) {
                    continue;
                }
                for (int win : new int[]{normQuote.length(), minWin, maxWin}) {
                    if (win <= 0 || win > normText.length()) {
                        continue;
                    }
                    for (int s = 0; s <= normText.length() - win; s++) {
                        String candidate = normText.substring(s, s + win);
                        double sim = TextNormalizeUtil.levenshteinSimilarity(normQuote, candidate);
                        if (sim >= L2_SIMILARITY_THRESHOLD && sim > bestSim) {
                            bestSim = sim;
                            int origStart = map[s];
                            int origEnd = map[s + win - 1] + 1;
                            best = new LocateResult(line.getQaId(), origStart, origEnd, 1, "L2_SLIDING_EDIT");
                        }
                    }
                }
            }
            if (best != null) {
                return best;
            }
        }

        // L3: 兜底行首定位
        String fallbackQaId = hintLine != null ? hintLine.getQaId() : allLines.getFirst().getQaId();
        return new LocateResult(fallbackQaId, 0, 0, 0, "L3_FALLBACK_LINE");
    }

    private LocateResult locateNormalized(NoteQaVo line, String quote) {
        String normQuote = TextNormalizeUtil.normalizeCompact(quote);
        if (normQuote.isEmpty()) {
            return null;
        }
        TextNormalizeUtil.NormalizedText nt = TextNormalizeUtil.normalizeWithMapping(line.getPlainText());
        int idx = nt.normalized().indexOf(normQuote);
        if (idx < 0) {
            return null;
        }
        int origStart = nt.origIndexMap()[idx];
        int origEnd = nt.origIndexMap()[idx + normQuote.length() - 1] + 1;
        return new LocateResult(line.getQaId(), origStart, origEnd, 1, "L1_5_NORMALIZED");
    }
}

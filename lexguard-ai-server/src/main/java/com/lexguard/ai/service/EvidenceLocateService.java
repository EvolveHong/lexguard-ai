package com.lexguard.ai.service;

import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.util.TextNormalizeUtil;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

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

        NoteQaVo hintLine = hintQaId == null ? null : byId.get(hintQaId);
        if (hintLine != null) {
            int idx = hintLine.getPlainText().indexOf(quote);
            if (idx >= 0) {
                return new LocateResult(hintLine.getQaId(), idx, idx + quote.length(), 1, "L1_EXACT");
            }
            LocateResult normRes = locateNormalized(hintLine, quote);
            if (normRes != null) {
                return normRes;
            }
        }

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

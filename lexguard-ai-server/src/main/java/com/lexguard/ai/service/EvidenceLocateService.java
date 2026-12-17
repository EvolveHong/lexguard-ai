package com.lexguard.ai.service;

import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.util.TextNormalizeUtil;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 证据原文三级（含 L1.5 归一化细分）重定位服务。
 *
 * <p>解决大模型返回引文坐标不可靠的典型痛点：模型常出现 {@code qaId} 标错行、引文漏标点/多空格/全半角差异或轻微改写 1~2 字，
 * 导致前端高亮偏移甚至完全定位失败。本服务按精度由高到低、开销由小到大依次降级检索：
 * <ol>
 *   <li><b>L1 指定行精确匹配（{@code L1_EXACT}）</b>：直接在模型提示的 {@code hintQaId} 行做 {@code indexOf}；</li>
 *   <li><b>L1.5 指定行归一化 + 下标反查（{@code L1_5_NORMALIZED}）</b>：去除标点空格并统一格式后匹配，再通过 {@code origIndexMap} 反查还原原文精确起止下标；</li>
 *   <li><b>跨行 L1 / L1.5 自动纠偏（{@code L1_CROSS_LINE} / {@code L1_5_CROSS_LINE}）</b>：遍历全篇其余行，修正模型张冠李戴的 {@code qaId}；</li>
 *   <li><b>L2 跨全篇滑窗编辑距离（{@code L2_SLIDING_EDIT}）</b>：用 0.8x / 1.0x / 1.2x 三档窗口在全篇归一化文本上滑动，
 *       取 Levenshtein 相似度 &gt;= 0.85 的全局最高分位置，自动纠偏 {@code qaId} 并反查原文下标；</li>
 *   <li><b>L3 兜底降级（{@code L3_FALLBACK_LINE}）</b>：全部未命中时降级定位到有效行行首 {@code (0, 0)} 并置 {@code locateFlg=0}，
 *       告知前端退化为“整行跳转”而不强行划错红线。</li>
 * </ol>
 */
@Component
public class EvidenceLocateService {

    /** L2 滑窗模糊匹配的最小编辑距离相似度阈值 */
    private static final double L2_SIMILARITY_THRESHOLD = 0.85;

    /**
     * 证据定位结果。
     *
     * @param qaId        最终校准后的问答行 ID（跨行命中时可能与入参 {@code hintQaId} 不同）
     * @param startOffset 原文高亮起始下标（闭区间）
     * @param endOffset   原文高亮结束下标（开区间，与 Java substring 一致）
     * @param locateFlg   定位状态标记：1=精准/纠偏字符级命中，0=降级仅能行级定位
     * @param level       命中的重定位层级标识（便于观测日志与质量统计）
     */
    public record LocateResult(String qaId, int startOffset, int endOffset, int locateFlg, String level) {
    }

    /**
     * 在全篇笔录问答行中重定位大模型给出的证据引文，返回可直接驱动前端划词高亮的精确坐标。
     *
     * @param hintQaId 大模型猜测的问答行 ID（允许为空或错误，算法会自动跨行纠偏）
     * @param quote    大模型摘录的原文引文或错误片段
     * @param allLines 整篇笔录解析后的问答行列表
     * @return 校准后的定位结果（绝不返回 {@code null}）
     */
    public LocateResult locate(String hintQaId, String quote, List<NoteQaVo> allLines) {
        // 前置兜底 1：笔录行为空
        if (allLines == null || allLines.isEmpty()) {
            return new LocateResult(hintQaId == null ? "" : hintQaId, 0, 0, 0, "L3_EMPTY");
        }
        Map<String, NoteQaVo> byId = allLines.stream()
                .collect(Collectors.toMap(NoteQaVo::getQaId, Function.identity(), (a, b) -> a));

        // 前置兜底 2：引文为空，直接降级至有效行首并置 locateFlg=0
        if (quote == null || quote.isBlank()) {
            String safeId = byId.containsKey(hintQaId) ? hintQaId : allLines.getFirst().getQaId();
            return new LocateResult(safeId, 0, 0, 0, "L3_NO_QUOTE");
        }

        // ==================== L1 & L1.5：优先在模型指定的 hintQaId 行内定位 ====================
        NoteQaVo hintLine = hintQaId == null ? null : byId.get(hintQaId);
        if (hintLine != null) {
            // L1：指定行原文精确子串匹配（最快路径）
            int idx = hintLine.getPlainText().indexOf(quote);
            if (idx >= 0) {
                return new LocateResult(hintLine.getQaId(), idx, idx + quote.length(), 1, "L1_EXACT");
            }
            // L1.5：指定行归一化去噪匹配 + 原文下标反查（容忍标点/空格/全半角差异）
            LocateResult normRes = locateNormalized(hintLine, quote);
            if (normRes != null) {
                return normRes;
            }
        }

        // ==================== 跨行 L1 & L1.5：全篇遍历自动纠偏错误的 qaId ====================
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

        // ==================== L2：跨全篇三档滑窗编辑距离模糊匹配（相似度 >= 0.85，自动纠偏 qaId） ====================
        String normQuote = TextNormalizeUtil.normalizeCompact(quote);
        // 过短引文（<3 字）做模糊匹配极易误命中高频字，仅对长度 >= 3 启用滑窗
        if (normQuote.length() >= 3) {
            double bestSim = 0.0;
            LocateResult best = null;
            // 三档窗口覆盖模型改写时可能出现的少字(0.8x)、等长(1.0x)、多字(1.2x) 三种情形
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
                        // 全篇取相似度最高且达到 0.85 阈值的最佳窗口
                        if (sim >= L2_SIMILARITY_THRESHOLD && sim > bestSim) {
                            bestSim = sim;
                            // 通过映射数组反查窗口首尾字符在未归一化原文中的真实起止坐标（右边界 +1 转为开区间）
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

        // ==================== L3：全部层级未命中，降级行首 (0, 0) 并置 locateFlg=0 ====================
        String fallbackQaId = hintLine != null ? hintLine.getQaId() : allLines.getFirst().getQaId();
        return new LocateResult(fallbackQaId, 0, 0, 0, "L3_FALLBACK_LINE");
    }

    /**
     * L1.5 单行归一化匹配与原文下标反查：
     * 对引文与行原文同步执行去空白/去标点紧凑归一化，保留归一化字符到原文下标的 {@code origIndexMap} 映射表；
     * 命中后通过首尾下标反查还原原文准确高亮区间 {@code [origStart, origEnd)}。
     */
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

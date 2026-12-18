package com.lexguard.common.util;

import java.util.List;

/**
 * 轻量级稠密向量余弦相似度计算工具（位于 {@code lexguard-common}，零 AI SDK 与第三方矩阵库依赖）。
 * <p>
 * 供 {@code ai-server}（语义去重/审讯要素向量比对）与 {@code rag-server}（法条向量召回辅助打分）等微服务直接复用。
 */
public final class VectorMathUtil {

    private VectorMathUtil() {
    }

    /**
     * 计算两个等长浮点向量的余弦相似度：{@code dot(a, b) / (||a|| * ||b||)}，理论值域为 {@code [-1.0, 1.0]}。
     * <p>
     * 边界防御：
     * <ul>
     *   <li>任一向量为 {@code null}、空列表或维度不一致时安全返回 {@code 0.0}；</li>
     *   <li>任一向量为零向量（模长为 0）时返回 {@code 0.0}，避免产生 {@code NaN} 污染下游排序；</li>
     *   <li>内部累加统一提升为 {@code double} 精度，减少高维（如 1024/1536 维）向量点积的浮点舍入误差。</li>
     * </ul>
     *
     * @param a 向量 A
     * @param b 向量 B
     * @return 余弦相似度得分
     */
    public static double cosineSimilarity(List<Float> a, List<Float> b) {
        // 1. 维度与空值防御检查
        if (a == null || b == null || a.isEmpty() || a.size() != b.size()) {
            return 0.0;
        }
        // 2. 单趟累积点积与各自平方和（L2 范数平方）
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.size(); i++) {
            double va = a.get(i);
            double vb = b.get(i);
            dot += va * vb;
            normA += va * va;
            normB += vb * vb;
        }
        // 3. 零向量防除零保护
        if (normA == 0.0 || normB == 0.0) {
            return 0.0;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }
}

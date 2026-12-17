package com.lexguard.rag.client;

import com.lexguard.rag.config.LexGuardLlmProperties;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 基于 Spring AI 1.1 {@link EmbeddingModel} 的向量化客户端（text-embedding-v4，MRL 1024 维）：
 * 外层保留百炼单次最多 10 条输入的分批保护。
 */
@Component
public class BailianEmbeddingClient {

    /** 阿里云百炼 text-embedding-v4 单次请求文本条数硬上限，超限时必须在客户端分片 */
    private static final int MAX_BATCH_SIZE = 10;

    private final EmbeddingModel embeddingModel;
    private final LexGuardLlmProperties props;

    public BailianEmbeddingClient(EmbeddingModel embeddingModel, LexGuardLlmProperties props) {
        this.embeddingModel = embeddingModel;
        this.props = props;
    }

    /**
     * 对单条文本生成 1024 维稠密语义向量（常用于在线检索查询语句向量化）。
     *
     * @param text 待向量化文本
     * @return 向量浮点列表；异常空返回时返回空集合
     */
    public List<Float> embed(String text) {
        List<List<Float>> res = embedBatch(List.of(text));
        return res.isEmpty() ? List.of() : res.getFirst();
    }

    /**
     * 批量生成文本语义向量，与输入列表保持严格一对一顺序：
     * 自动按每批最多 10 条切分请求百炼接口，且每批结果按 {@link Embedding#getIndex()} 重新排序，
     * 防止服务端乱序返回导致子块与向量错位。
     *
     * @param texts 待向量化文本列表
     * @return 与 {@code texts} 等长、顺序严格对齐的 1024 维向量列表
     */
    public List<List<Float>> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        // 指定模型名与 MRL 目标维度（1024 维），与 ES dense_vector Mapping 保持一致
        OpenAiEmbeddingOptions options = OpenAiEmbeddingOptions.builder()
                .model(props.getEmbeddingModel())
                .dimensions(props.getEmbeddingDimensions())
                .build();

        List<List<Float>> allVectors = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size(); start += MAX_BATCH_SIZE) {
            int end = Math.min(start + MAX_BATCH_SIZE, texts.size());
            List<String> batch = new ArrayList<>(texts.subList(start, end));
            EmbeddingResponse resp = embeddingModel.call(new EmbeddingRequest(batch, options));

            // 显式按响应 index 升序重排，确保与批内输入下标严格一一对应
            List<Embedding> sorted = new ArrayList<>(resp.getResults());
            sorted.sort(Comparator.comparingInt(Embedding::getIndex));

            for (Embedding emb : sorted) {
                float[] raw = emb.getOutput();
                List<Float> vec = new ArrayList<>(raw.length);
                for (float v : raw) {
                    vec.add(v);
                }
                allVectors.add(vec);
            }
        }
        return allVectors;
    }
}

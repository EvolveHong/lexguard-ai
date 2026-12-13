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

    private static final int MAX_BATCH_SIZE = 10;

    private final EmbeddingModel embeddingModel;
    private final LexGuardLlmProperties props;

    public BailianEmbeddingClient(EmbeddingModel embeddingModel, LexGuardLlmProperties props) {
        this.embeddingModel = embeddingModel;
        this.props = props;
    }

    public List<Float> embed(String text) {
        List<List<Float>> res = embedBatch(List.of(text));
        return res.isEmpty() ? List.of() : res.getFirst();
    }

    public List<List<Float>> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        OpenAiEmbeddingOptions options = OpenAiEmbeddingOptions.builder()
                .model(props.getEmbeddingModel())
                .dimensions(props.getEmbeddingDimensions())
                .build();

        List<List<Float>> allVectors = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size(); start += MAX_BATCH_SIZE) {
            int end = Math.min(start + MAX_BATCH_SIZE, texts.size());
            List<String> batch = new ArrayList<>(texts.subList(start, end));
            EmbeddingResponse resp = embeddingModel.call(new EmbeddingRequest(batch, options));

            List<Embedding> sorted = new ArrayList<>(resp.getResults());
            sorted.sort(Comparator.comparingInt(e -> e.getIndex() == null ? 0 : e.getIndex()));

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

    public static double cosineSimilarity(List<Float> a, List<Float> b) {
        if (a == null || b == null || a.isEmpty() || a.size() != b.size()) {
            return 0.0;
        }
        double dot = 0.0, normA = 0.0, normB = 0.0;
        for (int i = 0; i < a.size(); i++) {
            double va = a.get(i);
            double vb = b.get(i);
            dot += va * vb;
            normA += va * va;
            normB += vb * vb;
        }
        double denom = Math.sqrt(normA) * Math.sqrt(normB);
        return denom == 0.0 ? 0.0 : dot / denom;
    }
}

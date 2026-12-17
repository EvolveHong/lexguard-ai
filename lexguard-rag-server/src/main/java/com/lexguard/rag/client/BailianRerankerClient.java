package com.lexguard.rag.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.lexguard.rag.config.LexGuardLlmProperties;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 阿里云百炼 qwen3-rerank 精排客户端（DashScope 原生 Rerank 接口）。
 * 超时或异常时由调用方优雅降级为 RRF 排序，不阻断主链路。
 */
@Component
public class BailianRerankerClient {

    private final LexGuardLlmProperties props;
    private final RestClient restClient;

    /**
     * 初始化带短超时保护的独立 {@link RestClient}（连接 4s / 读取 12s），避免 Rerank 偶发抖动拖垮检索主链路。
     */
    public BailianRerankerClient(LexGuardLlmProperties props) {
        this.props = props;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(4));
        factory.setReadTimeout(Duration.ofSeconds(12));
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /**
     * Rerank 单条重排结果项。
     *
     * @param index          对应输入 {@code documents} 列表中的原始下标
     * @param relevanceScore 模型给出的语义相关性得分（越高越相关）
     */
    public record RerankItem(int index, double relevanceScore) {
    }

    /**
     * 调用百炼 qwen3-rerank 对 RRF 候选父条文集合做交叉编码精排。
     * <p>支持注入场景化 {@code instruct}（区分定向查条号与案情检索的相关性判别标准），
     * 并关闭 {@code return_documents} 以节省响应体带宽，仅回传原始下标与得分。
     *
     * @param query     原始检索问句
     * @param documents 候选父条文文本列表
     * @param topN      期望返回的前 N 条
     * @param instruct  可选的场景相关性判定指令（如定向查法条严禁异法充数）
     * @return 按相关性从高到低排列的重排结果项列表
     */
    public List<RerankItem> rerank(String query, List<String> documents, int topN, String instruct) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        // 关闭原文回传减少网络传输，按需注入 qwen3-rerank 场景 instruct 提升法典/条号判别精度
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("return_documents", false);
        parameters.put("top_n", Math.min(topN, documents.size()));
        if (instruct != null && !instruct.isBlank()) {
            parameters.put("instruct", instruct.trim());
        }
        Map<String, Object> body = Map.of(
                "model", props.getRerankModel(),
                "input", Map.of(
                        "query", query,
                        "documents", documents
                ),
                "parameters", parameters
        );

        JsonNode root = restClient.post()
                .uri(props.rerankEndpoint())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + props.getApiKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode.class);

        // 解析 DashScope output.results 数组中的原始下标与相关性分值
        List<RerankItem> results = new ArrayList<>();
        if (root != null && root.has("output") && root.get("output").has("results")) {
            for (JsonNode item : root.get("output").get("results")) {
                results.add(new RerankItem(
                        item.path("index").asInt(),
                        item.path("relevance_score").asDouble()
                ));
            }
        }
        return results;
    }
}

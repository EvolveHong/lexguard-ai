package com.lexguard.rag.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.prompt.PromptTemplateProvider;
import com.lexguard.rag.config.LexGuardLlmProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.content.Media;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 三级漏斗 L2/L3 混合视觉版面解析器：
 * - visual-parser-mode=vlm（默认）：通过 Spring AI ChatClient + Media 直接调用百炼视觉模型（qwen-vl-plus），
 *   零额外服务部署，将扫描页/表格/流程图还原为正文 + 标准 HTML table + 【图表说明】；
 * - visual-parser-mode=sidecar（政企内网生产）：先调用内网 MinerU / PP-StructureV3 Sidecar 高吞吐还原常规扫描件与框线表，
 *   若返回低置信度（confidence &lt; 0.80）或包含需语义理解的图表（hasUnparsedFigure=true），自动升级走 L3 VLM 兜底；
 * - visual-parser-mode=off：彻底关闭视觉解析，纯本地 PDFBox/POI 模式运行。
 */
@Slf4j
@Component
public class HybridVisualLayoutParser implements VisualLayoutParser {

    private static final String PROMPT_KEY = "RAG_VISUAL_LAYOUT_PARSE";
    private static final long VLM_TIMEOUT_MS = 25_000L;
    private static final double SIDECAR_CONFIDENCE_THRESHOLD = 0.80;

    private final ChatClient chatClient;
    private final PromptTemplateProvider promptProvider;
    private final LexGuardLlmProperties props;
    private final ObjectMapper objectMapper;
    private final RestClient sidecarRestClient;

    public HybridVisualLayoutParser(ChatClient.Builder chatClientBuilder,
                                    PromptTemplateProvider promptProvider,
                                    LexGuardLlmProperties props,
                                    ObjectMapper objectMapper) {
        this.chatClient = chatClientBuilder.build();
        this.promptProvider = promptProvider;
        this.props = props;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(15));
        this.sidecarRestClient = RestClient.builder().requestFactory(factory).build();
    }

    @Override
    public boolean isAvailable() {
        String mode = normalizedMode();
        if ("off".equals(mode)) {
            return false;
        }
        if ("sidecar".equals(mode)) {
            return hasSidecarUrl() || hasVlmKey();
        }
        return hasVlmKey();
    }

    @Override
    public String parseImage(byte[] imageBytes, String mimeType, String sceneHint) {
        if (imageBytes == null || imageBytes.length == 0 || !isAvailable()) {
            return "";
        }
        String safeMime = (mimeType == null || mimeType.isBlank()) ? MimeTypeUtils.IMAGE_PNG_VALUE : mimeType;
        String safeHint = (sceneHint == null || sceneHint.isBlank()) ? "法律文档页面" : sceneHint;

        // 政企内网生产模式：先走高吞吐 L2 Sidecar（MinerU / PP-StructureV3）吃掉常规扫描与框线表
        if ("sidecar".equals(normalizedMode()) && hasSidecarUrl()) {
            SidecarOutcome sidecar = callSidecar(imageBytes, safeMime, safeHint);
            if (sidecar != null && !sidecar.content().isBlank()) {
                // 当置信度不足或命中流程图/统计图表等需语义理解区域时，自动升级到 L3 VLM 视觉模型兜底
                boolean needL3Vlm = sidecar.confidence() < SIDECAR_CONFIDENCE_THRESHOLD || sidecar.hasUnparsedFigure();
                if (!needL3Vlm) {
                    return sidecar.content();
                }
                if (hasVlmKey()) {
                    log.info("Sidecar result for {} triggered L3 VLM escalation (confidence={}, hasUnparsedFigure={})",
                            safeHint, sidecar.confidence(), sidecar.hasUnparsedFigure());
                    String vlmResult = callVlm(imageBytes, safeMime, safeHint);
                    if (!vlmResult.isBlank()) {
                        return vlmResult;
                    }
                }
                return sidecar.content();
            }
            log.warn("Sidecar parse returned empty for {}, attempting L3 VLM fallback.", safeHint);
        }

        // 默认模式（visual-parser-mode=vlm）或 Sidecar 异常兜底：直连多模态视觉大模型
        if (!hasVlmKey()) {
            return "";
        }
        return callVlm(imageBytes, safeMime, safeHint);
    }

    private String callVlm(byte[] imageBytes, String mimeType, String sceneHint) {
        String prompt = promptProvider.render(PROMPT_KEY, Map.of("sceneHint", sceneHint));
        if (prompt == null || prompt.isBlank()) {
            prompt = "请忠实识别这张" + sceneHint + "中的全部正文、表格与图表："
                    + "正文逐字保留不编造；表格必须严格输出标准 HTML <table>（含 rowspan/colspan）；"
                    + "流程图或统计图表以【图表说明】开头客观概括其节点、数据与流转关系。不要输出多余解释或 Markdown 代码围栏。";
        }

        MimeType parsedMime = MimeTypeUtils.parseMimeType(mimeType);
        Media media = new Media(parsedMime, new ByteArrayResource(imageBytes));
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(props.getVisionModel())
                .temperature(0.1)
                .maxTokens(2048)
                .build();

        final String finalPrompt = prompt;
        CompletableFuture<String> future = CompletableFuture.supplyAsync(() ->
                chatClient.prompt()
                        .options(options)
                        .user(u -> u.text(finalPrompt).media(media))
                        .call()
                        .content()
        );

        try {
            String raw = future.get(VLM_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            return stripCodeFence(raw);
        } catch (Exception e) {
            future.cancel(true);
            log.warn("VLM layout parse failed/timeout for {}: {}", sceneHint, e.getMessage());
            return "";
        }
    }

    private record SidecarOutcome(String content, double confidence, boolean hasUnparsedFigure) {
    }

    private SidecarOutcome callSidecar(byte[] imageBytes, String mimeType, String sceneHint) {
        try {
            Map<String, Object> payload = Map.of(
                    "sceneHint", sceneHint,
                    "mimeType", mimeType,
                    "imageBase64", Base64.getEncoder().encodeToString(imageBytes)
            );
            String respBody = sidecarRestClient.post()
                    .uri(props.getSidecarParseUrl())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(String.class);
            if (respBody == null || respBody.isBlank()) {
                return null;
            }
            JsonNode root = objectMapper.readTree(respBody);
            String content = root.path("content").asText(root.path("html").asText("")).trim();
            double confidence = root.path("confidence").asDouble(1.0);
            boolean hasUnparsedFigure = root.path("hasUnparsedFigure").asBoolean(false);
            return new SidecarOutcome(content, confidence, hasUnparsedFigure);
        } catch (Exception e) {
            log.warn("Sidecar layout parse call failed for {}: {}", sceneHint, e.getMessage());
            return null;
        }
    }

    private String normalizedMode() {
        String mode = props.getVisualParserMode();
        return mode == null ? "vlm" : mode.trim().toLowerCase(Locale.ROOT);
    }

    private boolean hasVlmKey() {
        return props.getApiKey() != null && !props.getApiKey().isBlank()
                && props.getVisionModel() != null && !props.getVisionModel().isBlank();
    }

    private boolean hasSidecarUrl() {
        return props.getSidecarParseUrl() != null && !props.getSidecarParseUrl().isBlank();
    }

    private static String stripCodeFence(String s) {
        if (s == null) {
            return "";
        }
        String trimmed = s.trim();
        if (trimmed.startsWith("```")) {
            int nl = trimmed.indexOf('\n');
            if (nl > 0) {
                trimmed = trimmed.substring(nl + 1);
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3);
            }
        }
        return trimmed.trim();
    }
}

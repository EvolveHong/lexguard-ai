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

    /** Nacos 托管的视觉版面解析 Prompt 模板键 */
    private static final String PROMPT_KEY = "RAG_VISUAL_LAYOUT_PARSE";
    /** 单页 L3 VLM 调用硬超时阈值（25 秒），避免单页卡死拖垮整份文档并发池 */
    private static final long VLM_TIMEOUT_MS = 25_000L;
    /** L2 内网 Sidecar 置信度门限：低于 0.80 时触发 L3 VLM 级联升级复核 */
    private static final double SIDECAR_CONFIDENCE_THRESHOLD = 0.80;

    private final ChatClient chatClient;
    private final PromptTemplateProvider promptProvider;
    private final LexGuardLlmProperties props;
    private final ObjectMapper objectMapper;
    private final RestClient sidecarRestClient;

    /**
     * 构造混合视觉版面解析器，为内网 Sidecar HTTP 调用配置 3s 连接 / 15s 读取超时保护。
     */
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

    /**
     * 判断当前配置的视觉解析模式是否具备实际执行能力（off 恒为 false；sidecar 任一端可用即可；vlm 需配置 Key 与模型名）。
     */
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

    /**
     * 按配置模式执行单页/单图视觉版面解析：
     * {@code sidecar} 模式下先调用 L2 Sidecar，若低置信度（&lt;0.80）、含未解析图表或返回为空，则自动级联升级至 L3 VLM；
     * {@code vlm} 模式下直连多模态视觉大模型。
     */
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
                // L3 升级失败或未配置 VLM Key 时仍保留 Sidecar 已识别内容，避免丢失已有文本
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

    /**
     * 调用 L3 多模态视觉模型（qwen-vl-plus）解析图片，优先渲染 Nacos Prompt 模板（缺失时启用内建兜底指令），
     * 并施加 25s 硬超时保护，异常时返回空串交由上层执行重试或显式审计记录。
     */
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

    /**
     * L2 内网 Sidecar 单页解析返回载体。
     *
     * @param content           还原后的正文/HTML 表格文本
     * @param confidence        版面/OCR 综合置信度（默认 1.0，低于 0.80 触发 L3 升级）
     * @param hasUnparsedFigure 是否检测到流程图/统计图等需多模态语义理解的未解析图表区域
     */
    private record SidecarOutcome(String content, double confidence, boolean hasUnparsedFigure) {
    }

    /**
     * 调用政企内网 Python 版面解析 Sidecar（以 Base64 JSON 传输图像，兼容 {@code content} 或 {@code html} 响应字段）。
     */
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

    /** 标准化视觉解析模式配置（缺省为 {@code vlm}） */
    private String normalizedMode() {
        String mode = props.getVisualParserMode();
        return mode == null ? "vlm" : mode.trim().toLowerCase(Locale.ROOT);
    }

    /** 校验 L3 VLM 所需的 API Key 与视觉模型名是否均已配置 */
    private boolean hasVlmKey() {
        return props.getApiKey() != null && !props.getApiKey().isBlank()
                && props.getVisionModel() != null && !props.getVisionModel().isBlank();
    }

    /** 校验 L2 内网 Sidecar 接口地址是否已配置 */
    private boolean hasSidecarUrl() {
        return props.getSidecarParseUrl() != null && !props.getSidecarParseUrl().isBlank();
    }

    /** 剥离视觉模型输出外层可能附带的 Markdown 代码围栏（如 ```html ... ```） */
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

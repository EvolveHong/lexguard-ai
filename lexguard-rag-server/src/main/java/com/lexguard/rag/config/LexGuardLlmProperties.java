package com.lexguard.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Data
@Configuration
@ConfigurationProperties(prefix = "lexguard.llm")
public class LexGuardLlmProperties {
    private String apiBase = "https://dashscope.aliyuncs.com/api/v1";
    private String apiKey;
    private String lightModel = "qwen-flash";
    private String embeddingModel = "text-embedding-v4";
    private int embeddingDimensions = 1024;
    private String rerankModel = "qwen3-rerank";
    /**
     * 多模态视觉模型（用于 PDF 扫描页/表格/图表页与 DOCX 内嵌图解析，默认 qwen-vl-plus）。
     */
    private String visionModel = "qwen-vl-plus";
    /**
     * 视觉版面解析模式：vlm（默认，直连百炼 VLM 免部署额外服务）| sidecar（政企内网 OCR Sidecar + L3 VLM 兜底）| off（关闭）。
     */
    private String visualParserMode = "vlm";
    /**
     * 政企内网 Python 版面解析 Sidecar 接口地址（MinerU / PP-StructureV3），仅 visualParserMode=sidecar 时启用。
     */
    private String sidecarParseUrl = "";
    /**
     * 单文档视觉解析并发度（运行在独立 visualPageExecutor 线程池，默认 4 路并发全量解析，绝不静默丢页）。
     */
    private int visualConcurrency = 4;
    /**
     * 单页视觉解析超时/异常时的自动重试次数（默认重试 1 次；仍失败则显式写入审计告警）。
     */
    private int visualPageMaxRetries = 1;
    /**
     * PDFBox 页面转 PNG 渲染分辨率（DPI），默认 150 兼顾表格/印章文字清晰度与推理耗时。
     */
    private int visualRenderDpi = 150;

    public String rerankEndpoint() {
        String base = apiBase != null && apiBase.endsWith("/")
                ? apiBase.substring(0, apiBase.length() - 1)
                : apiBase;
        return base + "/services/rerank/text-rerank/text-rerank";
    }
}

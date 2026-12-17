package com.lexguard.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 法律 RAG 微服务大模型与视觉版面解析配置属性（绑定前缀 {@code lexguard.llm}）。
 * <p>集中管理百炼（DashScope）API 网关、轻量路由/改写模型、Embedding 向量模型与维度、
 * Rerank 精排模型以及多模态视觉版面解析（VLM / 内网 OCR Sidecar）相关运行参数。
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "lexguard.llm")
public class LexGuardLlmProperties {
    /** 阿里云百炼 DashScope 原生接口基础 URL（主要用于 Rerank 等原生端点拼接） */
    private String apiBase = "https://dashscope.aliyuncs.com/api/v1";
    /** 阿里云百炼 API Key（未配置时检索改写、AI 路由、VLM 等会自动触发确定性规则降级） */
    private String apiKey;
    /** 轻量快速推理模型（用于查询意图分流改写与文档类型自动路由，默认 qwen-flash 关思考） */
    private String lightModel = "qwen-flash";
    /** 文本向量化模型（默认 text-embedding-v4，支持 MRL 可变维度） */
    private String embeddingModel = "text-embedding-v4";
    /** 向量维度（需与 ES lg_law_child 中 dense_vector 的 dims 保持严格一致，默认 1024） */
    private int embeddingDimensions = 1024;
    /** 检索精排模型（默认 qwen3-rerank，支持场景化 instruct 指令） */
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

    /**
     * 拼接 DashScope 原生文本重排（Text Rerank）完整 HTTP 接口地址，自动规避末尾重复斜杠。
     */
    public String rerankEndpoint() {
        String base = apiBase != null && apiBase.endsWith("/")
                ? apiBase.substring(0, apiBase.length() - 1)
                : apiBase;
        return base + "/services/rerank/text-rerank/text-rerank";
    }
}

package com.lexguard.rag.client;

/**
 * 视觉版面解析可插拔 SPI（用于 PDF 扫描页/表格/图表页及 DOCX 内嵌图表图片）：
 * - 演示与中小规模默认模式（visual-parser-mode=vlm）：直连多模态视觉大模型（qwen-vl-plus），无需额外部署 Python/GPU 服务；
 * - 政企/公安内网生产模式（visual-parser-mode=sidecar）：优先调用内网高吞吐版面引擎（MinerU / PP-StructureV3）还原常规扫描件与框线表，
 *   仅对 Figure 流程图/统计图表或低置信度（&lt;0.80）复杂表自动升级路由至内网私有化 VLM 兜底。
 */
public interface VisualLayoutParser {

    /**
     * 解析单页 PDF 渲染图或文档内嵌图表图片，返回包含正文段落、标准 HTML {@code <table>}（保留 rowspan/colspan）与【图表说明】的结构化文本。
     *
     * @param imageBytes PNG/JPEG 图片字节
     * @param mimeType   图片 MIME 类型（如 image/png、image/jpeg）
     * @param sceneHint  场景上下文提示（如 "PDF第3页（疑似含表格/图表）"、"DOCX内嵌图#1"）
     * @return 解析后的结构化文本；未启用、超时或降级时返回空字符串
     */
    String parseImage(byte[] imageBytes, String mimeType, String sceneHint);

    /**
     * 当前视觉解析器是否已就绪（配置未关闭且具备可用 VLM Key 或 Sidecar 地址）。
     */
    boolean isAvailable();
}

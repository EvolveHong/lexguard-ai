package com.lexguard.ai.infrastructure.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * AI 服务全局业务与基础设施配置属性（绑定 {@code application.yml} 中的 {@code lexguard.*} 命名空间）。
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "lexguard")
public class AiServerProperties {

    /** JWT 对称签名配置 */
    private JwtProps jwt = new JwtProps();
    /** Elasticsearch 集群与自动建索引配置 */
    private EsProps es = new EsProps();
    /** 阿里云百炼大模型接入与分级路由模型配置 */
    private LlmProps llm = new LlmProps();
    /** GPU/大模型并发配额与分布式租约配置 */
    private QuotaProps quota = new QuotaProps();
    /** 平面一内部微服务 RPC 下游地址配置 */
    private DownstreamProps downstream = new DownstreamProps();
    /** 前端跨域白名单配置 */
    private CorsProps cors = new CorsProps();

    /** JWT 鉴权参数（需与 biz-server / mcp-server 保持完全一致以确保跨服务验签通过） */
    @Data
    public static class JwtProps {
        /** HMAC-SHA 对称签名密钥（至少 32 字节） */
        private String secret = "LexGuard-AI-2026-Dev-Jwt-Secret-Key-At-Least-32-Bytes!!";
    }

    /** Elasticsearch 连接与初始化参数 */
    @Data
    public static class EsProps {
        /** ES 节点 HTTP 访问地址 */
        private String uri = "http://127.0.0.1:9200";
        /** 启动时是否由 {@link AiEsIndexInitializer} 自动检查并创建分析结果与事实卡索引 */
        private boolean autoInit = true;
    }

    /** 百炼（DashScope OpenAI 兼容模式）模型与分级路由参数 */
    @Data
    public static class LlmProps {
        /** OpenAI 兼容协议 Base URL */
        private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";
        /** 百炼 API Key；未配置时平面一管线可降级使用离线确定性 Mock 结果 */
        private String apiKey;
        /** 主推理模型（用于平面一 L3/L4 深度研判以及平面二智能问答 Agent） */
        private String reasoningModel = "qwen4-35b-a3b";
        /** 轻量高速模型（用于平面一 L1/L2 错别字、口语与要件覆盖度等低延迟抽取） */
        private String lightModel = "qwen-flash";
    }

    /** GPU/大模型分级并发配额与租约保活参数（由 {@code GpuQuotaDebounceService} 消费） */
    @Data
    public static class QuotaProps {
        /** 全服总并发上限（自动触发 + 手动触发 + 智能问答共享的总池上限） */
        private int global = 15;
        /** 手动触发/审讯结束高优通道预留配额，防止自动保存任务占满池导致民警手动点检被饿死 */
        private int manual = 5;
        /** 智能问答（平面二）独立并发配额，保障实时流式对话低延迟 */
        private int qa = 5;
        /** 单次配额租约初始 TTL（秒），防止异常宕机导致配额永久泄漏 */
        private int leaseSeconds = 90;
        /** 长耗时任务执行期间的租约自动续期间隔（秒） */
        private int renewIntervalSeconds = 30;
        /** 单个任务允许累计续期的最大总租约时长（秒），兜底回收僵死任务 */
        private int maxLeaseSeconds = 300;
    }

    /** 平面一下游微服务内部接口根地址（由配置中心/application.yml 注入下游地址，支持 Nacos 服务发现或直连地址） */
    @Data
    public static class DownstreamProps {
        /** 业务中台 {@code biz-server} 内部接口地址（由配置中心/application.yml 注入下游地址，支持 Nacos 服务发现或直连地址；供审讯上下文、字典、笔录投影、图谱、打印审计调用） */
        private String bizUrl;
        /** 法律检索服务 {@code rag-server} 内部接口地址（由配置中心/application.yml 注入下游地址，支持 Nacos 服务发现或直连地址；供混合法条检索、引用反查、向量化调用） */
        private String ragUrl;
    }

    /** 浏览器跨域访问控制参数 */
    @Data
    public static class CorsProps {
        /** 允许跨域调用 {@code /api/} 前缀接口的前端源列表（英文逗号分隔） */
        private String allowedOrigins = "http://127.0.0.1:5173,http://localhost:5173";
    }
}

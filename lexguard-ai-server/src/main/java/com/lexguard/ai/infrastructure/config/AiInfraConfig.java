package com.lexguard.ai.infrastructure.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.security.JwtTokenProvider;
import com.lexguard.common.security.PoliceContextHolder;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.redisson.spring.starter.RedissonAutoConfigurationCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * AI 服务基础设施总装配配置类。
 * <p>
 * 集中装配以下五类核心基础组件（Prompt 模板管理器则通过启动类扫描 {@code com.lexguard.common.prompt} 自动装配）：
 * <ol>
 *     <li>中间件客户端：低内存配额的 Redisson（分布式配额锁 + 集群停止广播）与 Elasticsearch 客户端；</li>
 *     <li>安全鉴权：统一 JWT 编解码器与 MCP HTTP 跨线程 JWT 自动透传定制器；</li>
 *     <li>平面一下游客户端：面向 {@code biz-server (8083)} 与 {@code rag-server (8084)} 的隔离超时 {@code RestClient}；</li>
 *     <li>并发线程隔离池：{@code pipelineExecutor}、{@code dagWorkerExecutor} 与 {@code sseScheduler} 物理隔离，杜绝阻塞死锁；</li>
 *     <li>网关级 CORS 过滤器：最高优先级放行前端跨域及 {@code OPTIONS} 预检请求。</li>
 * </ol>
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class AiInfraConfig {

    private final AiServerProperties props;

    /**
     * 限制 Redisson 默认业务线程池与 Netty I/O 线程数（各 4 线程），
     * 避免在多核开发机或轻量容器下默认按 CPU 核数倍增创建大量线程浪费堆外内存。
     */
    @Bean
    public RedissonAutoConfigurationCustomizer aiRedissonLowMemCustomizer() {
        return config -> {
            config.setThreads(4);
            config.setNettyThreads(4);
        };
    }

    /**
     * JWT 签发与验签核心组件（使用与业务服务一致的对称密钥，默认令牌有效期 86400 秒 = 24 小时）。
     */
    @Bean
    public JwtTokenProvider jwtTokenProvider() {
        return new JwtTokenProvider(props.getJwt().getSecret(), 86400L);
    }

    /**
     * 底层 Elasticsearch 低阶 HTTP 客户端，根据 URI scheme 自动推断默认端口（HTTPS 443 / HTTP 9200），
     * 并在容器关闭时优雅释放连接池。
     */
    @Bean(destroyMethod = "close")
    public RestClient aiEsRestClient() {
        URI uri = URI.create(props.getEs().getUri());
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 9200);
        return RestClient.builder(new HttpHost(uri.getHost(), port, uri.getScheme())).build();
    }

    /**
     * 官方强类型 Elasticsearch Java 客户端，复用全局 Spring {@link ObjectMapper} 保持 JSON 序列化规则一致。
     */
    @Bean
    public ElasticsearchClient aiElasticsearchClient(RestClient aiEsRestClient, ObjectMapper objectMapper) {
        return new ElasticsearchClient(new RestClientTransport(aiEsRestClient, new JacksonJsonpMapper(objectMapper)));
    }

    /**
     * 平面一调用 {@code biz-server (8083)} 内部接口的专用 HTTP 客户端（建连 3s / 读取 15s）。
     */
    @Bean(name = "bizRestClient")
    public org.springframework.web.client.RestClient bizRestClient() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(15));
        return org.springframework.web.client.RestClient.builder()
                .baseUrl(props.getDownstream().getBizUrl())
                .requestFactory(factory)
                .build();
    }

    /**
     * 平面一调用 {@code rag-server (8084)} 内部接口的专用 HTTP 客户端（建连 3s / 读取 25s，
     * 读取超时放宽以覆盖 Query 改写、向量化与 Rerank 重排耗时）。
     */
    @Bean(name = "ragRestClient")
    public org.springframework.web.client.RestClient ragRestClient() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(25));
        return org.springframework.web.client.RestClient.builder()
                .baseUrl(props.getDownstream().getRagUrl())
                .requestFactory(factory)
                .build();
    }

    /**
     * 【平面二 MCP 跨线程 JWT 透传关键桥接器】
     * <p>
     * Spring AI MCP Client 向 {@code mcp-server (8082)} 发起每次工具调用 HTTP 请求前都会回调本定制器：
     * <ol>
     *     <li>优先读取当前工作线程（{@code dagWorkerExecutor}）的 {@link PoliceContextHolder#getRawJwt()}
     *         ——该值由 {@code JwtScopedToolCallback} 在执行工具前临时写入并在 {@code finally} 中清除；</li>
     *     <li>若 ThreadLocal 为空，则降级回退读取 MCP 请求上下文中的 {@code jwt} 属性；</li>
     *     <li>最终统一组装 {@code Authorization: Bearer <jwt>} 请求头，保证下游 8082/8083 始终能以发起提问的民警身份执行 ABAC 鉴权。</li>
     * </ol>
     */
    @Bean
    public McpSyncHttpClientRequestCustomizer mcpJwtRequestCustomizer() {
        return (builder, method, endpoint, body, context) -> {
            String jwt = PoliceContextHolder.getRawJwt();
            if ((jwt == null || jwt.isBlank()) && context != null) {
                Object ctxJwt = context.get("jwt");
                if (ctxJwt != null) {
                    jwt = ctxJwt.toString();
                }
            }
            if (jwt != null && !jwt.isBlank()) {
                String headerVal = jwt.startsWith("Bearer ") ? jwt : "Bearer " + jwt;
                builder.header(HttpHeaders.AUTHORIZATION, headerVal);
            }
        };
    }

    /**
     * 平面一四层分析管线外层编排线程池（核心 4 / 最大 12，无缓冲 {@link SynchronousQueue} + {@link ThreadPoolExecutor.AbortPolicy}）。
     * <p>
     * 专用于承载整条笔录分析任务的顶层调度；采用直传队列快速失败，配合上层 GPU 配额与防抖机制防止请求堆积。
     */
    @Bean(name = "pipelineExecutor", destroyMethod = "shutdown")
    public ExecutorService pipelineExecutor() {
        return new ThreadPoolExecutor(
                4, 12, 60L, TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, "lg-pipeline-" + System.nanoTime());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
    }

    /**
     * 阻塞型并行工作线程池（核心 8 / 最大 20，有界队列 100 + {@link ThreadPoolExecutor.CallerRunsPolicy}）。
     * <p>
     * <b>与 {@code pipelineExecutor} / {@code sseScheduler} 严格物理隔离的原因</b>：
     * <ul>
     *     <li>平面一：外层编排线程在 {@code pipelineExecutor} 等待内层多个并发 LLM/RPC DAG 节点完成，若共用同一线程池在满载时会发生父等子死锁；</li>
     *     <li>平面二：{@code SmartQaService} 将同步阻塞的 MCP 工具 HTTP 调用派发至此池并发执行，绝不占用 {@code sseScheduler} 或 Netty EventLoop，
     *         避免慢工具卡死全服 SSE 推流。</li>
     * </ul>
     */
    @Bean(name = "dagWorkerExecutor", destroyMethod = "shutdown")
    public ExecutorService dagWorkerExecutor() {
        return new ThreadPoolExecutor(
                8, 20, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(100),
                r -> {
                    Thread t = new Thread(r, "lg-dag-worker-" + System.nanoTime());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.CallerRunsPolicy()
        );
    }

    /**
     * SSE 响应式推流专用 Reactor 调度器（最多 8 线程 / 64 任务上限）。
     * <p>
     * 仅承载轻量级的流式增量转发（{@code .publishOn(sseScheduler)}）、Agent 状态机步进与 {@code SseEmitter.send} 写出，
     * 与重 I/O 的 {@code dagWorkerExecutor} 隔离，保障问答首字响应延迟稳定。
     */
    @Bean(name = "sseScheduler", destroyMethod = "dispose")
    public Scheduler sseScheduler() {
        return Schedulers.newBoundedElastic(8, 64, "lg-sse-io");
    }

    /**
     * 最高优先级（{@link Ordered#HIGHEST_PRECEDENCE}）跨域过滤器，确保在 {@code AiJwtAuthFilter} 之前拦截并放行浏览器预检请求。
     * 仅对 {@code /api/} 前缀接口生效，允许来源动态读取 {@code lexguard.cors.allowed-origins} 并开启 {@code allowCredentials}。
     */
    @Bean
    public FilterRegistrationBean<CorsFilter> aiCorsFilter(Environment environment) {
        CorsConfigurationSource source = request -> {
            String uri = request.getRequestURI();
            if (uri == null || !uri.startsWith("/api/")) {
                return null;
            }
            String origins = environment.getProperty(
                    "lexguard.cors.allowed-origins",
                    props.getCors().getAllowedOrigins()
            );
            CorsConfiguration config = new CorsConfiguration();
            Arrays.stream(origins.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .forEach(config::addAllowedOrigin);
            config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
            config.addAllowedHeader("*");
            config.setAllowCredentials(true);
            config.setMaxAge(3600L);
            return config;
        };
        FilterRegistrationBean<CorsFilter> bean = new FilterRegistrationBean<>(new CorsFilter(source));
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return bean;
    }

    /** 启动完成时输出关键路由与配额参数摘要，便于排查环境配置偏差 */
    @PostConstruct
    void logConfig() {
        log.info("LexGuard AI Server initialized: biz={}, rag={}, quota(global={}, manual={}, qa={})",
                props.getDownstream().getBizUrl(), props.getDownstream().getRagUrl(),
                props.getQuota().getGlobal(), props.getQuota().getManual(), props.getQuota().getQa());
    }
}

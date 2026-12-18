package com.lexguard.biz.infrastructure.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.security.JwtTokenProvider;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.redisson.spring.starter.RedissonAutoConfigurationCustomizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.net.URI;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 业务中台基础设施核心配置类（集中装配 Redis、JWT、ES、Neo4j、异步构图线程池与 CORS 过滤器）。
 *
 * <p>职责边界：本配置类承载 {@code lexguard-biz-server} 独占的外部存储连接（Elasticsearch 笔录索引、
 * Neo4j 案件关系图谱）及跨请求安全基础设施（JWT 与跨域过滤），保持零 AI 客户端依赖。
 */
@Slf4j
@Configuration
public class BizInfraConfig {

    /** Elasticsearch 接入地址（默认本地 9200） */
    @Value("${lexguard.es.uri:http://127.0.0.1:9200}")
    private String esUri;

    /** Neo4j Bolt 协议连接地址（默认本地 7687） */
    @Value("${lexguard.neo4j.uri:bolt://127.0.0.1:7687}")
    private String neo4jUri;

    /** Neo4j 认证用户名 */
    @Value("${lexguard.neo4j.username:neo4j}")
    private String neo4jUsername;

    /** Neo4j 认证密码 */
    @Value("${lexguard.neo4j.password:lexguard1234}")
    private String neo4jPassword;

    /** 跨服务共享的 JWT HMAC 签名密钥（须与 ai-server / mcp-server 保持一致以支持令牌透传验签） */
    @Value("${lexguard.jwt.secret}")
    private String jwtSecret;

    /**
     * 定制 Redisson 轻量线程配置（2 业务线程 + 2 Netty 线程），压低本地/单机部署内存占用；
     * Redisson 在业务中台主要用于案件级图谱重建分布式锁（RLock）及错别字词典热更新版本号/广播通知。
     */
    @Bean
    public RedissonAutoConfigurationCustomizer bizRedissonLowMemCustomizer() {
        return config -> {
            config.setThreads(2);
            config.setNettyThreads(2);
        };
    }

    /**
     * 注册 JWT 令牌签发与验签组件（令牌有效期 24 小时 = 86400 秒），
     * 供 {@code AuthController} 模拟登录签发及 {@code BizJwtAuthFilter} 请求验签使用。
     */
    @Bean
    public JwtTokenProvider jwtTokenProvider() {
        return new JwtTokenProvider(jwtSecret, 86400L);
    }

    /**
     * 创建底层 Elasticsearch Low-Level {@link RestClient}，容器销毁时自动关闭释放连接池。
     */
    @Bean(destroyMethod = "close")
    public RestClient bizEsRestClient() {
        URI uri = URI.create(esUri);
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 9200);
        return RestClient.builder(new HttpHost(uri.getHost(), port, uri.getScheme())).build();
    }

    /**
     * 基于底层 RestClient 与 Spring 统一 {@link ObjectMapper} 装配 ES 8 强类型 {@link ElasticsearchClient}，
     * 专供 {@code BizEsIndexInitializer} 与 {@code NoteEsService} 独占操作 {@code lg_note_qa} 索引。
     */
    @Bean
    public ElasticsearchClient bizElasticsearchClient(RestClient bizEsRestClient, ObjectMapper objectMapper) {
        return new ElasticsearchClient(new RestClientTransport(bizEsRestClient, new JacksonJsonpMapper(objectMapper)));
    }

    /**
     * 创建 Neo4j 官方 Java {@link Driver}（最大连接池限制为 10），并在创建完成后幂等初始化图谱唯一约束与索引；
     * 容器关闭时自动释放驱动连接。
     */
    @Bean(destroyMethod = "close")
    public Driver neo4jDriver() {
        Config config = Config.builder()
                .withMaxConnectionPoolSize(10)
                .build();
        Driver driver = GraphDatabase.driver(neo4jUri, AuthTokens.basic(neo4jUsername, neo4jPassword), config);
        initNeo4jSchema(driver);
        return driver;
    }

    /**
     * 幂等初始化 Neo4j 图谱 Schema 约束与索引：
     * <ul>
     *   <li>{@code entity_key_unique}：保证 {@code :Entity(entity_key)} 全局唯一，是并发 {@code MERGE} 幂等与 L1/L2 对齐的底层基石；</li>
     *   <li>{@code entity_name_idx}：加速按人名/实体名模糊查询图谱；</li>
     *   <li>{@code rel_case_id_idx}：加速单案删旧边重写与全案图谱查询。</li>
     * </ul>
     */
    private void initNeo4jSchema(Driver driver) {
        try (Session session = driver.session()) {
            session.run("CREATE CONSTRAINT entity_key_unique IF NOT EXISTS FOR (e:Entity) REQUIRE e.entity_key IS UNIQUE").consume();
            session.run("CREATE INDEX entity_name_idx IF NOT EXISTS FOR (e:Entity) ON (e.name)").consume();
            session.run("CREATE INDEX rel_case_id_idx IF NOT EXISTS FOR ()-[r:REL]-() ON (r.case_id)").consume();
            log.info("BizServer Neo4j constraints and indexes verified.");
        } catch (Exception e) {
            log.warn("Failed to initialize Neo4j constraints: {}", e.getMessage());
        }
    }

    /**
     * 案件关系图谱异步重建专用守护线程池（核心 2 / 最大 4 / 队列 32）：
     * 采用 {@link ThreadPoolExecutor.DiscardOldestPolicy} 拒绝策略——当同一时间高频涌入图谱全量重建请求时，
     * 丢弃队列中最旧的陈旧快照、优先保留最新笔录提取结果，同时不阻塞 ai-server 主分析链路。
     */
    @Bean(name = "graphExecutor", destroyMethod = "shutdown")
    public ExecutorService graphExecutor() {
        return new ThreadPoolExecutor(
                2, 4, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(32),
                r -> {
                    Thread t = new Thread(r, "lg-biz-graph-" + System.nanoTime());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.DiscardOldestPolicy()
        );
    }

    /**
     * 注册最高优先级（{@link Ordered#HIGHEST_PRECEDENCE}）CORS 过滤器，确保在 {@code BizJwtAuthFilter} 之前处理预检请求；
     * 仅对面向前端的 {@code /api/**} 路径生效，内部微服务通信路径 {@code /internal/biz/**} 不开放浏览器跨域访问。
     */
    @Bean
    public FilterRegistrationBean<CorsFilter> bizCorsFilter(Environment environment) {
        CorsConfigurationSource source = request -> {
            String uri = request.getRequestURI();
            if (uri == null || !uri.startsWith("/api/")) {
                return null;
            }
            String origins = environment.getProperty(
                    "lexguard.cors.allowed-origins",
                    "http://127.0.0.1:5173,http://localhost:5173"
            );
            CorsConfiguration config = new CorsConfiguration();
            Arrays.stream(origins.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .forEach(config::addAllowedOrigin);
            config.setAllowedMethods(java.util.List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
            config.addAllowedHeader("*");
            config.setAllowCredentials(true);
            config.setMaxAge(3600L);
            return config;
        };
        FilterRegistrationBean<CorsFilter> bean = new FilterRegistrationBean<>(new CorsFilter(source));
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return bean;
    }
}

package com.lexguard.server.config;

import com.lexguard.common.security.JwtTokenProvider;
import com.lexguard.common.security.PoliceContextHolder;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 主服务核心基础组件：JWT、Neo4j（启动幂等建约束）、MCP JWT 动态透传拦截器与舱壁隔离线程池。
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class ServerInfraConfig {

    private final LexGuardServerProperties props;

    @Bean
    public JwtTokenProvider jwtTokenProvider() {
        return new JwtTokenProvider(props.getJwt().getSecret(), 86400L);
    }

    @Bean(destroyMethod = "close")
    public Driver neo4jDriver() {
        Driver driver = GraphDatabase.driver(
                props.getNeo4j().getUri(),
                AuthTokens.basic(props.getNeo4j().getUsername(), props.getNeo4j().getPassword())
        );
        initNeo4jSchema(driver);
        return driver;
    }

    private void initNeo4jSchema(Driver driver) {
        try (Session session = driver.session()) {
            session.run("CREATE CONSTRAINT entity_key_unique IF NOT EXISTS FOR (e:Entity) REQUIRE e.entity_key IS UNIQUE").consume();
            session.run("CREATE INDEX entity_name_idx IF NOT EXISTS FOR (e:Entity) ON (e.name)").consume();
            session.run("CREATE INDEX rel_case_id_idx IF NOT EXISTS FOR ()-[r:REL]-() ON (r.case_id)").consume();
            log.info("Neo4j constraints and indexes verified.");
        } catch (Exception e) {
            log.warn("Failed to initialize Neo4j constraints: {}", e.getMessage());
        }
    }

    /**
     * 全局单例 MCP Client 动态透传当前请求 JWT（与 JwtScopedToolCallback 配合，彻底杜绝 Reactor 跨线程丢失/串号）。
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
     * 审讯流水线外层编排池（SynchronousQueue 零排队 + AbortPolicy 快速失败，防请求积压拖垮容器）。
     */
    @Bean(name = "pipelineExecutor", destroyMethod = "shutdown")
    public ExecutorService pipelineExecutor() {
        return new ThreadPoolExecutor(
                8, 24, 60L, TimeUnit.SECONDS,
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
     * 流水线内层 DAG 并行子任务池（与外层物理隔离，杜绝 CompletableFuture 父子同池饥饿死锁）。
     */
    @Bean(name = "dagWorkerExecutor", destroyMethod = "shutdown")
    public ExecutorService dagWorkerExecutor() {
        return new ThreadPoolExecutor(
                16, 48, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(200),
                r -> {
                    Thread t = new Thread(r, "lg-dag-worker-" + System.nanoTime());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.CallerRunsPolicy()
        );
    }

    /**
     * Neo4j 图谱旁路异步构建池（绝不阻塞主分析流程）。
     */
    @Bean(name = "graphExecutor", destroyMethod = "shutdown")
    public ExecutorService graphExecutor() {
        return new ThreadPoolExecutor(
                2, 6, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "lg-graph-" + System.nanoTime());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.DiscardOldestPolicy()
        );
    }

    /**
     * SSE 阻塞写出隔离调度器（彻底将阻塞的 SseEmitter.send 切离 Netty EventLoop）。
     */
    @Bean(name = "sseScheduler", destroyMethod = "dispose")
    public Scheduler sseScheduler() {
        return Schedulers.newBoundedElastic(16, 256, "lg-sse-io");
    }

    @PostConstruct
    void logConfig() {
        log.info("LexGuard Server infra initialized: neo4j={}, quota(global={}, manual={}, qa={})",
                props.getNeo4j().getUri(), props.getQuota().getGlobal(), props.getQuota().getManual(), props.getQuota().getQa());
    }
}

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

@Slf4j
@Configuration
@RequiredArgsConstructor
public class AiInfraConfig {

    private final AiServerProperties props;

    @Bean
    public RedissonAutoConfigurationCustomizer aiRedissonLowMemCustomizer() {
        return config -> {
            config.setThreads(4);
            config.setNettyThreads(4);
        };
    }

    @Bean
    public JwtTokenProvider jwtTokenProvider() {
        return new JwtTokenProvider(props.getJwt().getSecret(), 86400L);
    }

    @Bean(destroyMethod = "close")
    public RestClient aiEsRestClient() {
        URI uri = URI.create(props.getEs().getUri());
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 9200);
        return RestClient.builder(new HttpHost(uri.getHost(), port, uri.getScheme())).build();
    }

    @Bean
    public ElasticsearchClient aiElasticsearchClient(RestClient aiEsRestClient, ObjectMapper objectMapper) {
        return new ElasticsearchClient(new RestClientTransport(aiEsRestClient, new JacksonJsonpMapper(objectMapper)));
    }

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

    @Bean(name = "sseScheduler", destroyMethod = "dispose")
    public Scheduler sseScheduler() {
        return Schedulers.newBoundedElastic(8, 64, "lg-sse-io");
    }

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

    @PostConstruct
    void logConfig() {
        log.info("LexGuard AI Server initialized: biz={}, rag={}, quota(global={}, manual={}, qa={})",
                props.getDownstream().getBizUrl(), props.getDownstream().getRagUrl(),
                props.getQuota().getGlobal(), props.getQuota().getManual(), props.getQuota().getQa());
    }
}

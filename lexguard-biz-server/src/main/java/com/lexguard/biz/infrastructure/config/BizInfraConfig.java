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

@Slf4j
@Configuration
public class BizInfraConfig {

    @Value("${lexguard.es.uri:http://127.0.0.1:9200}")
    private String esUri;

    @Value("${lexguard.neo4j.uri:bolt://127.0.0.1:7687}")
    private String neo4jUri;

    @Value("${lexguard.neo4j.username:neo4j}")
    private String neo4jUsername;

    @Value("${lexguard.neo4j.password:lexguard1234}")
    private String neo4jPassword;

    @Value("${lexguard.jwt.secret}")
    private String jwtSecret;

    @Bean
    public RedissonAutoConfigurationCustomizer bizRedissonLowMemCustomizer() {
        return config -> {
            config.setThreads(2);
            config.setNettyThreads(2);
        };
    }

    @Bean
    public JwtTokenProvider jwtTokenProvider() {
        return new JwtTokenProvider(jwtSecret, 86400L);
    }

    @Bean(destroyMethod = "close")
    public RestClient bizEsRestClient() {
        URI uri = URI.create(esUri);
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 9200);
        return RestClient.builder(new HttpHost(uri.getHost(), port, uri.getScheme())).build();
    }

    @Bean
    public ElasticsearchClient bizElasticsearchClient(RestClient bizEsRestClient, ObjectMapper objectMapper) {
        return new ElasticsearchClient(new RestClientTransport(bizEsRestClient, new JacksonJsonpMapper(objectMapper)));
    }

    @Bean(destroyMethod = "close")
    public Driver neo4jDriver() {
        Config config = Config.builder()
                .withMaxConnectionPoolSize(10)
                .build();
        Driver driver = GraphDatabase.driver(neo4jUri, AuthTokens.basic(neo4jUsername, neo4jPassword), config);
        initNeo4jSchema(driver);
        return driver;
    }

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

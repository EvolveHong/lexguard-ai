package com.lexguard.rag.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;

/**
 * Elasticsearch 8.x Java API Client 配置类。
 * <p>负责构建底层 Apache HTTP {@link RestClient} 以及复用 Spring Boot {@link ObjectMapper} 的
 * {@link ElasticsearchClient}，供法规父子索引初始化、增量发布写入及混合检索使用。
 */
@Configuration
public class ElasticsearchClientConfig {

    /** ES 集群连接地址，默认指向本机 9200 端口 */
    @Value("${lexguard.es.uri:http://127.0.0.1:9200}")
    private String esUri;

    /**
     * 创建底层 ES RestClient Bean，并在 Spring 容器销毁时自动调用 {@code close} 释放连接池。
     * 若配置 URI 未显式指定端口，按协议自动回退（https 默认 443，http 默认 9200）。
     */
    @Bean(destroyMethod = "close")
    public RestClient lexGuardEsRestClient() {
        URI uri = URI.create(esUri);
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 9200);
        return RestClient.builder(new HttpHost(uri.getHost(), port, uri.getScheme())).build();
    }

    /**
     * 基于底层 RestClient 与共享 Jackson ObjectMapper 创建强类型 ElasticsearchClient。
     */
    @Bean
    public ElasticsearchClient elasticsearchClient(RestClient lexGuardEsRestClient, ObjectMapper objectMapper) {
        RestClientTransport transport = new RestClientTransport(
                lexGuardEsRestClient,
                new JacksonJsonpMapper(objectMapper)
        );
        return new ElasticsearchClient(transport);
    }
}
